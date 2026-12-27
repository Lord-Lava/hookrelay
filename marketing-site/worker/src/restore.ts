// The restore procedure of ADR-042 decision 10 (plan 11.9, PRIV-9), run by the maintainer's
// tools/waitlist-restore.ts under maintenance mode around a D1 Time Travel restore:
//   1. export the ledger, the epochs, the design-partner choices and answers that stand, and the global send
//      counters (exportForRestore), outside the work tree;
//   2. restore D1 to the point (the maintainer, with wrangler), then replace the restored ledger with
//      the exported one, raise each global send counter to its exported count and delete the send
//      counters of every exported erasure;
//   3. raise each exported entry that still exists to the larger of its restored and exported epoch;
//   4. re-apply the ledger (erased rows delete, suppressed rows suppress, unsubscribed rows unsubscribe)
//      and end every other pending re-join the restore brought back, cancelling their mail; then take back
//      every design-partner choice and delete every answer that no longer stood at the export;
//   5. run the retention cleanup;
//   6. cancel every outbox row created before the restore point that is still pending or sending.
// It never undoes a withdrawal, never resends mail, never revives a retired link or a superseded
// token and never keeps an entry past its retention. Steps 2 to 6 are applyAfterRestore.
import { choiceStands, hasAnswers, withdrawalEventSql } from './choices.ts';
import type { Config } from './config.ts';
import { fromBase64Url, toBase64Url } from './crypto.ts';
import type { D1Database } from './platform.ts';
import { retentionCleanup, type CleanupCounts } from './retention.ts';
import { bytes, int, q } from './sql.ts';
import { emailSendBucket } from './subjects.ts';

export interface ExportedLedgerRow {
  emailHash: string;
  emailHashVersion: number;
  kind: 'erased' | 'unsubscribed' | 'suppressed';
  recordedAt: number;
  expiresAt: number;
}

export interface ExportedEpoch {
  id: string;
  manageEpoch: number;
  pendingRejoin: boolean;
}

/**
 * An entry whose design-partner choice stands or that has optional answers. The choice needs no ledger row,
 * because it ends with its entry; the export names what stands, not what was withdrawn, so a restored choice
 * or answer that is missing here goes, however it was lost (a withdrawal, or a re-join without it).
 */
export interface ExportedChoice {
  id: string;
  designPartner: boolean;
  answers: boolean;
}

/** A global send counter: Time Travel would rewind the sends made after the restore point. */
export interface ExportedSendCounter {
  scope: 'global_send_hour' | 'global_send_day';
  bucket: string;
  windowStart: number;
  count: number;
  expiresAt: number;
}

/** Version 2 added the choices; an export of version 1 is refused, because it cannot say which ones stand. */
const FORMAT = 'waitlist-restore-export/2';

/** What step 1 writes outside the work tree: hashes, ids, epochs, yes-or-no choices, counts and times only, never an address or an answer. */
export interface RestoreExport {
  format: typeof FORMAT;
  exportedAt: number;
  ledger: ExportedLedgerRow[];
  epochs: ExportedEpoch[];
  choices: ExportedChoice[];
  sendCounters: ExportedSendCounter[];
}

export class RestoreRefused extends Error {}

/**
 * The restore tool refuses a restore point earlier than the latest change of the address-hash
 * version: entries hashed under the older version could not be matched with the ledger.
 */
export function checkRestorePoint(restorePoint: number, hashVersionSince: number, now: number, timeTravelMs: number): void {
  if (!Number.isSafeInteger(restorePoint) || restorePoint >= now) throw new RestoreRefused('the restore point must lie in the past');
  if (restorePoint < hashVersionSince) throw new RestoreRefused('the restore point is earlier than the latest change of the address-hash version');
  if (restorePoint < now - timeTravelMs) throw new RestoreRefused('the restore point is outside the Time Travel window');
}

/** Step 1. */
export async function exportForRestore(db: D1Database, now: number): Promise<RestoreExport> {
  const ledger = await q(db, 'SELECT email_hash, email_hash_version, kind, recorded_at, expires_at FROM withdrawal_ledger ORDER BY email_hash, kind').all();
  const epochs = await q(db, `SELECT id, manage_epoch, (status = 'pending' AND unsubscribed_at IS NOT NULL) AS rejoin FROM waitlist_entry
    WHERE manage_epoch > 1 OR (status = 'pending' AND unsubscribed_at IS NOT NULL) ORDER BY id`).all();
  const choices = await q(db, `SELECT e.id, ${choiceStands('e')} AS partner, ${hasAnswers('e')} AS answers FROM waitlist_entry e
    WHERE ${choiceStands('e')} OR ${hasAnswers('e')} ORDER BY e.id`).all();
  const counters = await q(db, `SELECT scope, bucket, window_start, count, expires_at FROM rate_counter
    WHERE scope IN ('global_send_hour', 'global_send_day') ORDER BY scope, window_start`).all();
  return {
    format: FORMAT,
    exportedAt: now,
    ledger: ledger.results.map((row) => ({
      emailHash: toBase64Url(bytes(row.email_hash)!), emailHashVersion: int(row.email_hash_version)!,
      kind: row.kind as ExportedLedgerRow['kind'], recordedAt: int(row.recorded_at)!, expiresAt: int(row.expires_at)!,
    })),
    epochs: epochs.results.map((row) => ({ id: String(row.id), manageEpoch: int(row.manage_epoch)!, pendingRejoin: Number(row.rejoin) === 1 })),
    choices: choices.results.map((row) => ({ id: String(row.id), designPartner: Number(row.partner) === 1, answers: Number(row.answers) === 1 })),
    sendCounters: counters.results.map((row) => ({
      scope: row.scope as ExportedSendCounter['scope'], bucket: toBase64Url(bytes(row.bucket)!),
      windowStart: int(row.window_start)!, count: int(row.count)!, expiresAt: int(row.expires_at)!,
    })),
  };
}

/** Checks an export read back from a file: its shape and value types (no address, no free text). */
export function parseExport(value: unknown): RestoreExport {
  const fail = (): never => {
    throw new RestoreRefused('not a restore export');
  };
  if (typeof value !== 'object' || value === null) return fail();
  const data = value as Record<string, unknown>;
  if (data.format !== FORMAT || !Number.isSafeInteger(data.exportedAt) || !Array.isArray(data.ledger) || !Array.isArray(data.epochs)
    || !Array.isArray(data.choices) || !Array.isArray(data.sendCounters)) return fail();
  for (const row of data.ledger as Record<string, unknown>[]) {
    const hash = typeof row.emailHash === 'string' ? fromBase64Url(row.emailHash) : null;
    if (hash === null || hash.length !== 32 || !Number.isSafeInteger(row.emailHashVersion) || !['erased', 'unsubscribed', 'suppressed'].includes(String(row.kind))
      || !Number.isSafeInteger(row.recordedAt) || !Number.isSafeInteger(row.expiresAt)) return fail();
  }
  for (const row of data.epochs as Record<string, unknown>[]) {
    if (typeof row.id !== 'string' || !/^[0-9a-f-]{36}$/.test(row.id) || !Number.isSafeInteger(row.manageEpoch) || typeof row.pendingRejoin !== 'boolean') return fail();
  }
  for (const row of data.choices as Record<string, unknown>[]) {
    if (typeof row.id !== 'string' || !/^[0-9a-f-]{36}$/.test(row.id) || typeof row.designPartner !== 'boolean' || typeof row.answers !== 'boolean') return fail();
  }
  for (const row of data.sendCounters as Record<string, unknown>[]) {
    const bucket = typeof row.bucket === 'string' ? fromBase64Url(row.bucket) : null;
    if (bucket === null || bucket.length !== 32 || (row.scope !== 'global_send_hour' && row.scope !== 'global_send_day')
      || !Number.isSafeInteger(row.windowStart) || !Number.isSafeInteger(row.count) || Number(row.count) < 0 || !Number.isSafeInteger(row.expiresAt)) return fail();
  }
  return data as unknown as RestoreExport;
}

export interface RestoreCounts {
  ledgerRows: number;
  sendCounters: number;
  sendCountersErased: number;
  epochsRaised: number;
  erased: number;
  suppressed: number;
  unsubscribed: number;
  rejoinsEnded: number;
  choicesWithdrawn: number;
  answersDeleted: number;
  ledgerRowsWritten: number;
  outboxCancelled: number;
  cleanup: CleanupCounts;
}

/** The ledger rows of an export applying to an entry: same hash and version; erased and unsubscribed rows only to entries created before them. */
const APPLIES = (kind: string) => `EXISTS (SELECT 1 FROM restore_ledger l WHERE l.email_hash = waitlist_entry.email_hash
  AND l.email_hash_version = waitlist_entry.email_hash_version AND l.kind = '${kind}'${kind === 'suppressed' ? '' : ' AND waitlist_entry.created_at < l.recorded_at'})`;

/**
 * Steps 2 to 6, after D1 has been restored to `restorePoint`. `restoreTime` is D1's current time,
 * read once by the tool before step 2 (maintenance mode keeps every other writer out).
 */
export async function applyAfterRestore(db: D1Database, config: Config, exported: RestoreExport, restorePoint: number, restoreTime: number): Promise<RestoreCounts> {
  const { retention } = config;
  // A scratch copy of the export in a temporary table keeps every step one set-based statement.
  const scratch = [
    // The restore lock (migration 0002), before any change: until the last step below deletes it, the
    // Worker stays closed whatever MAINTENANCE_MODE says, so a reconciliation that fails half way never
    // re-opens a half-reconciled database. Running apply again (it is safe to repeat) clears it.
    q(db, 'INSERT INTO restore_lock (id, started_at) VALUES (1, :now) ON CONFLICT (id) DO NOTHING', { now: restoreTime }),
    q(db, 'DROP TABLE IF EXISTS restore_ledger'),
    q(db, 'DROP TABLE IF EXISTS restore_epoch'),
    q(db, `CREATE TABLE restore_ledger (email_hash BLOB NOT NULL, email_hash_version INTEGER NOT NULL, kind TEXT NOT NULL,
      recorded_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, PRIMARY KEY (email_hash, email_hash_version, kind)) STRICT, WITHOUT ROWID`),
    q(db, 'DROP TABLE IF EXISTS restore_choice'),
    q(db, 'CREATE TABLE restore_choice (id TEXT PRIMARY KEY, partner INTEGER NOT NULL, answers INTEGER NOT NULL) STRICT'),
    q(db, 'CREATE TABLE restore_epoch (id TEXT PRIMARY KEY, manage_epoch INTEGER NOT NULL, rejoin INTEGER NOT NULL) STRICT'),
  ];
  await db.batch(scratch);
  for (let start = 0; start < exported.ledger.length; start += 50) {
    await db.batch(exported.ledger.slice(start, start + 50).map((row) => q(db, `INSERT INTO restore_ledger VALUES (:h, :v, :k, :r, :e)`,
      { h: fromBase64Url(row.emailHash)!, v: row.emailHashVersion, k: row.kind, r: row.recordedAt, e: row.expiresAt })));
  }
  for (let start = 0; start < exported.epochs.length; start += 50) {
    await db.batch(exported.epochs.slice(start, start + 50).map((row) => q(db, 'INSERT INTO restore_epoch VALUES (:id, :ep, :rj)',
      { id: row.id, ep: row.manageEpoch, rj: row.pendingRejoin ? 1 : 0 })));
  }
  for (let start = 0; start < exported.choices.length; start += 50) {
    await db.batch(exported.choices.slice(start, start + 50).map((row) => q(db, 'INSERT INTO restore_choice VALUES (:id, :dp, :an)',
      { id: row.id, dp: row.designPartner, an: row.answers })));
  }
  // The global send counters: a restore never lowers a count, so the sends made after the restore
  // point still count against the rolling budgets (correctness review).
  let sendCounters = 0;
  for (let start = 0; start < exported.sendCounters.length; start += 50) {
    const results = await db.batch(exported.sendCounters.slice(start, start + 50).map((row) => q(db, `INSERT INTO rate_counter (scope, bucket, window_start, count, last_request, expires_at)
      VALUES (:s, :b, :w, :c, NULL, :e) ON CONFLICT (scope, bucket, window_start) DO UPDATE SET count = excluded.count, expires_at = max(expires_at, excluded.expires_at)
      WHERE excluded.count > count`, { s: row.scope, b: fromBase64Url(row.bucket)!, w: row.windowStart, c: row.count, e: row.expiresAt })));
    sendCounters += results.reduce((sum, result) => sum + result.meta.changes, 0);
  }
  // The address-derived send counters of every erasure after the restore point go, as the erasure
  // removed them (plan 11.9); an older erasure's address may have a new entry whose counters stay.
  let sendCountersErased = 0;
  const erased = exported.ledger.filter((row) => row.kind === 'erased' && row.recordedAt >= restorePoint);
  for (let start = 0; start < erased.length; start += 50) {
    const results = await db.batch(await Promise.all(erased.slice(start, start + 50).map(async (row) => q(db,
      "DELETE FROM rate_counter WHERE scope = 'email_send_day' AND bucket = :mb", { mb: await emailSendBucket(config, fromBase64Url(row.emailHash)!) }))));
    sendCountersErased += results.reduce((sum, result) => sum + result.meta.changes, 0);
  }

  const p = { now: restoreTime, point: restorePoint, upurge: retention.unsubscribedMs, lperiod: retention.ledgerWithdrawalMs, channel: 'system' };
  /** An entry step 4 ends: a restored pending re-join without an applying `unsubscribed` row. */
  const ENDED_REJOIN = `status = 'pending' AND unsubscribed_at IS NOT NULL AND NOT ${APPLIES('unsubscribed')}`;
  /** An entry step 4 unsubscribes because an exported `unsubscribed` row applies to it. */
  const LEDGER_UNSUB = `status <> 'unsubscribed' AND ${APPLIES('unsubscribed')}`;
  const ROW_TIME = `(SELECT l.recorded_at FROM restore_ledger l WHERE l.email_hash = waitlist_entry.email_hash
    AND l.email_hash_version = waitlist_entry.email_hash_version AND l.kind = 'unsubscribed')`;
  const EXPORTED_REJOIN = 'EXISTS (SELECT 1 FROM restore_epoch r WHERE r.id = waitlist_entry.id AND r.rejoin = 1)';
  /** One past the exported epoch: the epoch of an exported re-join's latest mail. A maximum, so a second apply changes nothing. */
  const EXPORTED_NEXT = '(SELECT r.manage_epoch + 1 FROM restore_epoch r WHERE r.id = waitlist_entry.id)';
  /** The entries whose choice, or whose answers, stood at the export. */
  const STOOD = (what: 'partner' | 'answers') => `(SELECT c.id FROM restore_choice c WHERE c.${what} = 1)`;
  const CHOICE_LOST = `(${choiceStands('e')} AND e.id NOT IN ${STOOD('partner')})`;
  const cancel = (where: string, code: string) => `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = '${code}',
      params_ciphertext = NULL, params_key_version = NULL, lease_until = NULL, lease_token = NULL
    WHERE status IN ('pending', 'sending') AND entry_id IN (SELECT id FROM waitlist_entry WHERE ${where})`;

  const steps = [
    // 2. The restored ledger is replaced by the exported one.
    /* 0 */ 'DELETE FROM withdrawal_ledger',
    /* 1 */ 'INSERT INTO withdrawal_ledger SELECT email_hash, email_hash_version, kind, recorded_at, expires_at FROM restore_ledger',
    // 3. The raised epoch: never lower than the exported one.
    /* 2 */ `UPDATE waitlist_entry SET manage_epoch = (SELECT r.manage_epoch FROM restore_epoch r WHERE r.id = waitlist_entry.id)
       WHERE id IN (SELECT r.id FROM restore_epoch r WHERE r.manage_epoch > waitlist_entry.manage_epoch)`,
    // 4. Erased rows delete their entries (and every child by cascade).
    /* 3 */ `DELETE FROM waitlist_entry WHERE ${APPLIES('erased')}`,
    // Suppressed rows suppress, and their mail is cancelled.
    /* 4 */ cancel(APPLIES('suppressed'), 'suppressed'),
    /* 5 */ `UPDATE waitlist_entry SET suppressed = 1 WHERE suppressed = 0 AND ${APPLIES('suppressed')}`,
    // Unsubscribed rows unsubscribe; every other restored pending re-join is ended as an unsubscribe ends one.
    /* 6 */ cancel(`(${LEDGER_UNSUB}) OR (${ENDED_REJOIN})`, 'restore_cancelled'),
    /* 7 */ `UPDATE confirmation_token SET superseded_at = :now WHERE used_at IS NULL AND superseded_at IS NULL
       AND entry_id IN (SELECT id FROM waitlist_entry WHERE status = 'pending' AND ((${LEDGER_UNSUB}) OR (${ENDED_REJOIN})))`,
    // A re-join ended without a row gets one at the restore's time (written before the entry changes).
    /* 8 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
       SELECT email_hash, email_hash_version, 'unsubscribed', :now, :now + :lperiod FROM waitlist_entry WHERE ${ENDED_REJOIN}
       ON CONFLICT (email_hash, email_hash_version, kind) DO NOTHING`,
    // Entries the restore brought back UNSUBSCRIBED that the export knew as pending re-joins move to one
    // past their exported epoch, the epoch of the links in their latest mail (before step 4 changes any
    // status). As in step 10 it is a maximum, so running the steps again changes nothing.
    /* 9 */ `UPDATE waitlist_entry SET manage_epoch = max(manage_epoch, ${EXPORTED_NEXT}) WHERE status = 'unsubscribed' AND ${EXPORTED_REJOIN}`,
    // The unsubscribes of step 4: from the exported row's time (the start of the UNSUBSCRIBED period),
    // or from the restore for a re-join ended without a row; retention is never extended.
    /* 10 */ `UPDATE waitlist_entry SET status = 'unsubscribed', unsubscribed_at = coalesce(${ROW_TIME}, :now), updated_at = max(:now, updated_at),
       purge_after = min(purge_after, coalesce(${ROW_TIME}, :now) + :upurge),
       manage_epoch = CASE WHEN ${EXPORTED_REJOIN} THEN max(manage_epoch, ${EXPORTED_NEXT}) ELSE manage_epoch END
     WHERE (${LEDGER_UNSUB}) OR (${ENDED_REJOIN})`,
    // Every UNSUBSCRIBED entry without a row gets one at its unsubscribed_at, expiring from that time.
    /* 11 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
       SELECT email_hash, email_hash_version, 'unsubscribed', unsubscribed_at, unsubscribed_at + :lperiod FROM waitlist_entry
       WHERE status = 'unsubscribed' ON CONFLICT (email_hash, email_hash_version, kind) DO NOTHING`,
    // 6. Mail queued before the restore point may already have been sent: never resend it.
    /* 12 */ `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = 'restore_cancelled',
       params_ciphertext = NULL, params_key_version = NULL, lease_until = NULL, lease_token = NULL
     WHERE status IN ('pending', 'sending') AND created_at < :point`,
    // Every choice and answer that no longer stood goes, with an event of its own, so an export after this
    // restore knows it too and a later confirmation of a restored PENDING entry reads it.
    /* 13 */ withdrawalEventSql(`CASE WHEN ${choiceStands('e')} AND NOT ${CHOICE_LOST} THEN 'waitlist+design_partner' ELSE 'waitlist' END`,
      `${CHOICE_LOST} OR (${hasAnswers('e')} AND e.id NOT IN ${STOOD('answers')})`),
    /* 14 */ `DELETE FROM follow_up_answer WHERE entry_id NOT IN ${STOOD('answers')}`,
    /* 15 */ `UPDATE waitlist_entry SET design_partner_contact = 0, updated_at = max(:now, updated_at) WHERE design_partner_contact = 1 AND id NOT IN ${STOOD('partner')}`,
    /* 16 */ 'DROP TABLE restore_ledger',
    /* 17 */ 'DROP TABLE restore_epoch',
    /* 18 */ 'DROP TABLE restore_choice',
  ];
  const results = await db.batch(steps.map((statement) => q(db, statement, p)));
  // 5. The retention cleanup, before the maintainer re-opens.
  const cleanup = await retentionCleanup(db, config, restoreTime);
  // Every step succeeded: the lock goes. The maintainer re-opens by clearing MAINTENANCE_MODE.
  await q(db, 'DELETE FROM restore_lock WHERE id = 1').run();
  const unsubscribedTotal = results[10]!.meta.changes;
  return {
    ledgerRows: results[1]!.meta.changes,
    sendCounters,
    sendCountersErased,
    epochsRaised: results[2]!.meta.changes,
    erased: results[3]!.meta.changes,
    suppressed: results[5]!.meta.changes,
    unsubscribed: unsubscribedTotal,
    rejoinsEnded: results[8]!.meta.changes,
    choicesWithdrawn: results[13]!.meta.changes,
    answersDeleted: results[14]!.meta.changes,
    ledgerRowsWritten: results[8]!.meta.changes + results[11]!.meta.changes,
    outboxCancelled: results[4]!.meta.changes + results[6]!.meta.changes + results[12]!.meta.changes,
    cleanup,
  };
}
