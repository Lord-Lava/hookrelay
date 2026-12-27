// Withdrawal operations shared by the API handlers and the maintainer's tools: unsubscribe, the
// design-partner choice alone, erasure and link revocation (ADR-042 decisions 6, 7 and 10 and its
// amendment of step MW.8; plan 11.9). Each is one atomic batch whose
// first statement stamps the entry with the request's id only when the presented epoch is accepted;
// every later statement is guarded on that stamp, and the pre-state decides the branch in SQL.
import { choiceStands, hasAnswers, withdrawalEventSql } from './choices.ts';
import { DAY, MAIL_LIFE, type Config } from './config.ts';
import type { D1Database, D1PreparedStatement, D1Result } from './platform.ts';
import { q, type Params } from './sql.ts';
import { emailHashes } from './subjects.ts';
import { addMonths, budgetParams, dayOf, sentSql } from './time.ts';

/**
 * The epochs an entry accepts: its `manage_epoch`, and, only while it is a pending re-join (PENDING
 * with `unsubscribed_at` set), also `manage_epoch + 1`, the epoch its confirmation mail carries.
 */
export const ACCEPTS_EPOCH = `id = :id AND (manage_epoch = :ep OR (status = 'pending' AND unsubscribed_at IS NOT NULL AND manage_epoch + 1 = :ep))`;
const STAMPED = 'EXISTS (SELECT 1 FROM waitlist_entry WHERE id = :id AND last_request = :req)';
const LATEST_SUBMITTED_FOR = (entry: string) => `FROM consent_event s JOIN waitlist_entry e ON e.id = s.entry_id
  WHERE s.entry_id = ${entry} AND s.kind = 'submitted' AND e.last_request = :req`;

export type UnsubscribeChannel = 'email_link' | 'one_click_header' | 'system';

/**
 * Unsubscribe, by a manage link, a one-click POST or the restore procedure:
 * - a CONFIRMED entry, or a PENDING one that is not a re-join: UNSUBSCRIBED, epoch unchanged;
 * - a pending re-join: UNSUBSCRIBED and one epoch on (its queued mail cancelled, its token superseded);
 * - an UNSUBSCRIBED entry again: only the ledger row's expiry moves (never its time, never purge_after).
 * Every unsubscribe that starts an UNSUBSCRIBED period writes the address's ledger row afresh.
 */
export const UNSUBSCRIBE_BATCH = [
  /* 0 */ `UPDATE waitlist_entry SET last_request = :req WHERE ${ACCEPTS_EPOCH}`,
  /* 1 */ `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = 'withdrawn',
       params_ciphertext = NULL, params_key_version = NULL, lease_until = NULL, lease_token = NULL
     WHERE entry_id = :id AND status IN ('pending', 'sending') AND ${STAMPED}`,
  /* 2 */ `UPDATE confirmation_token SET superseded_at = :now WHERE entry_id = :id AND used_at IS NULL AND superseded_at IS NULL AND ${STAMPED}`,
  /* 3 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
     SELECT email_hash, email_hash_version, 'unsubscribed', :now, :lexp FROM waitlist_entry
     WHERE id = :id AND last_request = :req AND status <> 'unsubscribed'
     ON CONFLICT (email_hash, email_hash_version, kind) DO UPDATE SET recorded_at = excluded.recorded_at, expires_at = excluded.expires_at`,
  /* 4 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
     SELECT email_hash, email_hash_version, 'unsubscribed', unsubscribed_at, :lexp FROM waitlist_entry
     WHERE id = :id AND last_request = :req AND status = 'unsubscribed'
     ON CONFLICT (email_hash, email_hash_version, kind) DO UPDATE SET expires_at = max(withdrawal_ledger.expires_at, excluded.expires_at)`,
  /* 5 */ `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, occurred_at)
     SELECT s.entry_id, 'unsubscribed', s.notice_version, s.notice_sha256, s.form_version,
       CASE WHEN ${choiceStands('e')} THEN 'waitlist+design_partner' ELSE 'waitlist' END, :channel, :now
     ${LATEST_SUBMITTED_FOR(':id')} AND e.status <> 'unsubscribed' ORDER BY s.occurred_at DESC, s.id DESC LIMIT 1`,
  /* 6 */ `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'unsubscribed', 1
     WHERE EXISTS (SELECT 1 FROM waitlist_entry WHERE id = :id AND last_request = :req AND status <> 'unsubscribed')
     ON CONFLICT (day, step) DO UPDATE SET count = count + 1`,
  /* 7 */ `UPDATE waitlist_entry SET status = 'unsubscribed', unsubscribed_at = :now, updated_at = max(:now, updated_at),
       purge_after = min(purge_after, :upurge),
       manage_epoch = CASE WHEN status = 'pending' AND unsubscribed_at IS NOT NULL THEN manage_epoch + 1 ELSE manage_epoch END
     WHERE id = :id AND last_request = :req AND status <> 'unsubscribed'`,
  /* 8 read back */ 'SELECT status FROM waitlist_entry WHERE id = :id AND last_request = :req',
];

/**
 * What became of a withdrawal: done, refused (the entry does not accept the link's epoch), or gone. An
 * UNSUBSCRIBED entry is deleted after a day, but its links stay in the mails: a link that proves itself and
 * whose entry no longer exists has nothing left to end. The entry's id is all it holds, so nobody can tell
 * whether its person has joined again since, under another id.
 */
export type Withdrawal = 'done' | 'refused' | 'gone';

async function refusedOrGone(db: D1Database, id: string): Promise<Withdrawal> {
  return (await q(db, 'SELECT 1 AS found FROM waitlist_entry WHERE id = :id', { id }).first()) === null ? 'gone' : 'refused';
}

export async function unsubscribeEntry(db: D1Database, config: Config, input: { id: string; epoch: number; req: Uint8Array; now: number; channel: UnsubscribeChannel }): Promise<Withdrawal> {
  const params: Params = {
    id: input.id, ep: input.epoch, req: input.req, now: input.now, channel: input.channel, day: dayOf(input.now),
    lexp: input.now + config.retention.ledgerWithdrawalMs, upurge: input.now + config.retention.unsubscribedMs,
  };
  const results = await db.batch(UNSUBSCRIBE_BATCH.map((statement) => q(db, statement, params)));
  return results[8]!.results.length === 1 ? 'done' : refusedOrGone(db, input.id);
}

/**
 * Takes back only the design-partner choice and the optional answers, in any state of the entry. Repeated,
 * or without a choice and answers, it changes nothing and writes no event. The entry's status, epoch and
 * retention stay: a withdrawal never keeps an entry longer.
 */
export const WITHDRAW_CHOICE_BATCH = [
  /* 0 */ `UPDATE waitlist_entry SET last_request = :req WHERE ${ACCEPTS_EPOCH}`,
  /* 1 */ withdrawalEventSql("'waitlist'", `e.id = :id AND e.last_request = :req AND (${choiceStands('e')} OR ${hasAnswers('e')})`),
  /* 2 */ `DELETE FROM follow_up_answer WHERE entry_id = :id AND ${STAMPED}`,
  /* 3 */ `UPDATE waitlist_entry SET design_partner_contact = 0, updated_at = max(:now, updated_at) WHERE id = :id AND last_request = :req AND design_partner_contact = 1`,
  /* 4 read back */ 'SELECT 1 AS done FROM waitlist_entry WHERE id = :id AND last_request = :req',
];

export async function withdrawChoice(db: D1Database, input: { id: string; epoch: number; req: Uint8Array; now: number }): Promise<Withdrawal> {
  const params: Params = { id: input.id, ep: input.epoch, req: input.req, now: input.now, channel: 'email_link' };
  const results = await db.batch(WITHDRAW_CHOICE_BATCH.map((statement) => q(db, statement, params)));
  return results[4]!.results.length === 1 ? 'done' : refusedOrGone(db, input.id);
}

/**
 * Erasure from any state (plan 11.9): the entry and every child by cascade, the address's
 * email_send_day counters, and a hash-only `erased` ledger row; a suppressed address keeps its
 * `suppressed` row. Returns false only when the entry exists and refuses the epoch.
 */
export const ERASURE_BATCH = [
  /* 0 */ `UPDATE waitlist_entry SET last_request = :req WHERE ${ACCEPTS_EPOCH}`,
  /* 1 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
     SELECT email_hash, email_hash_version, 'erased', :now, :lexp FROM waitlist_entry WHERE id = :id AND last_request = :req
     ON CONFLICT (email_hash, email_hash_version, kind) DO UPDATE SET recorded_at = excluded.recorded_at, expires_at = excluded.expires_at`,
  /* 2 */ `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at)
     SELECT email_hash, email_hash_version, 'suppressed', :now, :sexp FROM waitlist_entry WHERE id = :id AND last_request = :req AND suppressed = 1
     ON CONFLICT (email_hash, email_hash_version, kind) DO NOTHING`,
  /* 3 */ `DELETE FROM rate_counter WHERE scope = 'email_send_day' AND bucket = :mb AND ${STAMPED}`,
  /* 4 */ `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'erased', 1 WHERE ${STAMPED}
     ON CONFLICT (day, step) DO UPDATE SET count = count + 1`,
  /* 5 */ 'DELETE FROM waitlist_entry WHERE id = :id AND last_request = :req',
  /* 6 read back */ 'SELECT count(*) AS remaining FROM waitlist_entry WHERE id = :id',
];

/**
 * On local and preview databases, the capture sink's copies of the entry's mail go too (MW-D23). Known
 * gap: copies whose outbox rows a re-join already replaced are found by no outbox row; they go with the
 * one-day captured-mail retention and the preview's daily purge, and hold test-domain addresses only.
 */
const ERASE_CAPTURED = `DELETE FROM captured_mail WHERE outbox_id IN (SELECT id FROM email_outbox WHERE entry_id = :id) AND ${STAMPED}`;

export async function eraseEntry(db: D1Database, config: Config, input: { id: string; epoch: number; req: Uint8Array; now: number; sendBucket: Uint8Array }): Promise<boolean> {
  const params: Params = {
    id: input.id, ep: input.epoch, req: input.req, now: input.now, mb: input.sendBucket, day: dayOf(input.now),
    lexp: input.now + config.retention.ledgerWithdrawalMs, sexp: addMonths(input.now, config.retention.suppressedMonths),
  };
  const statements = config.environment === 'production' ? ERASURE_BATCH : [...ERASURE_BATCH.slice(0, 5), ERASE_CAPTURED, ...ERASURE_BATCH.slice(5)];
  const results: D1Result[] = await db.batch(statements.map((statement) => q(db, statement, params)));
  return Number((results.at(-1)!.results[0] as { remaining: number }).remaining) === 0;
}

/**
 * Suppression after a hard bounce or a complaint (plan 11.8), in any state of the address, also without
 * an entry: its hash-only `suppressed` ledger row, its queued mail cancelled and its entry marked, in one
 * batch. The latest notice counts for the row's end (12 months, MW-Q15); a repeated one changes nothing
 * else. It covers every version of the hash key ring,
 * because an entry may be hashed under an older one, while a submission looks under the current one.
 */
export async function suppressAddress(db: D1Database, config: Config, normalised: string, now: number): Promise<void> {
  const statements: D1PreparedStatement[] = [];
  for (const { hash, version } of await emailHashes(config, normalised)) {
    const params: Params = { h: hash, v: version, now, sexp: addMonths(now, config.retention.suppressedMonths) };
    statements.push(
      q(db, `INSERT INTO withdrawal_ledger (email_hash, email_hash_version, kind, recorded_at, expires_at) VALUES (:h, :v, 'suppressed', :now, :sexp)
        ON CONFLICT (email_hash, email_hash_version, kind) DO UPDATE SET expires_at = max(expires_at, excluded.expires_at)`, params),
      q(db, `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = 'suppressed',
          params_ciphertext = NULL, params_key_version = NULL, lease_until = NULL, lease_token = NULL
        WHERE status IN ('pending', 'sending') AND entry_id IN (SELECT id FROM waitlist_entry WHERE email_hash = :h AND email_hash_version = :v)`, params),
      q(db, `UPDATE waitlist_entry SET suppressed = 1, updated_at = max(:now, updated_at)
        WHERE email_hash = :h AND email_hash_version = :v AND suppressed = 0`, params),
    );
  }
  await db.batch(statements);
}

/**
 * The maintainer's revocation of an entry's links, on the recipient's request (decision 6): the epoch
 * moves past every epoch its links have carried, by 2 for a pending re-join (whose mail carries
 * manage_epoch + 1) and otherwise by 1. A pending confirmation token stays valid. A queued mail whose
 * earlier attempt may have been delivered gets a new idempotency key with the new epoch, so its next
 * attempt can be a second mail and counts against the send budget again: the marker of the first one goes.
 */
export async function revokeLinks(db: D1Database, _config: Config, entryId: string, now: number): Promise<boolean> {
  const [result] = await db.batch([
    q(db, `UPDATE waitlist_entry SET
        manage_epoch = manage_epoch + CASE WHEN status = 'pending' AND unsubscribed_at IS NOT NULL THEN 2 ELSE 1 END,
        updated_at = max(:now, updated_at)
      WHERE id = :id`, { id: entryId, now }),
    q(db, `UPDATE email_outbox SET last_error_code = NULL
      WHERE entry_id = :id AND status = 'pending' AND last_error_code IN ('timeout', 'provider_unavailable')`, { id: entryId }),
  ]);
  return result!.meta.changes === 1;
}

/** The days one mailing may take: each update waits for its share of the send budget. */
export const UPDATE_DAYS = MAIL_LIFE.beta_update / DAY;

/** The days that a mailing of `now` really has: no mail leaves after the waitlist's end. */
export function updateDays(config: Config, now: number): number {
  if (config.end === null || config.testEndHeader) return UPDATE_DAYS;
  return Math.max(0, Math.min(UPDATE_DAYS, Math.floor((config.end.signUpsEnd - now) / DAY)));
}

/**
 * The most updates that the send budget has room for in these days: without the updates that already wait
 * and without what the last 31 days used. Confirmation mail of new sign-ups in those days uses the same
 * budget first, so it is an upper bound: a mailing near it can end with updates given up.
 */
export async function updateCapacity(db: D1Database, config: Config, now: number): Promise<number> {
  const share = 1 - config.budgets.confirmReservedShare;
  const row = await q(db, `SELECT ${sentSql('global_send_day', ':sendb', ':g31')} AS used,
    (SELECT count(*) FROM email_outbox WHERE kind = 'beta_update' AND status IN ('pending', 'sending')) AS waiting`, await budgetParams(config, now)).first<{ used: number; waiting: number }>();
  const days = Math.floor(config.budgets.send24h * share) * updateDays(config, now);
  const month = Math.floor(config.budgets.send31d * share) - Number(row?.used);
  return Math.max(0, Math.min(days, month) - Number(row?.waiting));
}

/** A person who gets the update `:tv`: CONFIRMED, not suppressed, and without a mail of this version, whatever became of it. */
const WITHOUT_UPDATE = `status = 'confirmed' AND suppressed = 0
  AND NOT EXISTS (SELECT 1 FROM email_outbox o WHERE o.entry_id = waitlist_entry.id AND o.template_version = :tv)`;

/** How far a mailing of `templateVersion` is: the people still without it, its mails on record and when the first was queued. */
export async function updateRecipients(db: D1Database, templateVersion: string): Promise<{ missing: number; queued: number; firstQueuedAt: number | null }> {
  const row = await q(db, `SELECT (SELECT count(*) FROM waitlist_entry WHERE ${WITHOUT_UPDATE}) AS missing, count(*) AS queued, min(created_at) AS first
    FROM email_outbox WHERE template_version = :tv`, { tv: templateVersion }).first<{ missing: number; queued: number; first: number | null }>();
  return { missing: Number(row?.missing), queued: Number(row?.queued), firstQueuedAt: row?.first ?? null };
}

/**
 * Queues one `beta_update` mail of `templateVersion` for every entry that has none yet, so a mailing that
 * stopped half way can be run again (the maintainer's tools/waitlist-send.ts; never automated, plan MW-D31).
 * Somebody who left and joined again is a new recipient: the record went with the old entry or at the re-join.
 * The dispatcher's pre-send re-check still applies to each row. Returns the number of rows queued.
 */
export async function queueBetaUpdate(db: D1Database, templateVersion: string, now: number): Promise<number> {
  const entries = await q(db, `SELECT id FROM waitlist_entry WHERE ${WITHOUT_UPDATE} ORDER BY id`, { tv: templateVersion }).all<{ id: string }>();
  let queued = 0;
  for (let start = 0; start < entries.results.length; start += 50) {
    const statements = entries.results.slice(start, start + 50).map(({ id }) => q(db, `INSERT INTO email_outbox
        (id, entry_id, kind, template_version, status, attempts, next_attempt_at, give_up_at, created_at)
      SELECT :oid, id, 'beta_update', :tv, 'pending', 0, :now, :giveup, :now FROM waitlist_entry
      WHERE id = :eid AND ${WITHOUT_UPDATE}`, { oid: crypto.randomUUID(), eid: id, tv: templateVersion, now, giveup: now + MAIL_LIFE.beta_update }));
    for (const result of await db.batch(statements)) queued += result.meta.changes;
  }
  return queued;
}
