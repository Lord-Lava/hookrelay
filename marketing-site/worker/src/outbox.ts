// The fenced mail outbox (ADR-042 decision 9, plan 11.5 steps 7 to 9). A dispatcher leases a row with
// a random lease token, re-checks the entry and the withdrawal ledger, takes the send budget, renders
// the mail with links minted at the entry's current epoch and calls the MailTransport with no
// transaction open (AGENTS.md rule 9), the outbox id with the rendered epoch as the provider's
// idempotency key, and a timeout shorter than the lease. The outcome write is fenced on the lease
// token, so a dispatcher whose lease expired records nothing. Delivery is at least once.
//
// When the provider refuses every mail (its rate, its quota, our credentials), the refused row waits
// for the provider's Retry-After, and no other row is sent while it waits (the hold below). The next row
// after that time is the probe. A refusal therefore costs one call, not one call per queued mail; when the
// waiting row is withdrawn or reaches its own end first, the next row makes one more call and waits.
//
// A queued mail waits up to MAIL_LIFE for its first call. The provider keeps an idempotency key for 24
// hours, so the lease of the first attempt shortens the time left to 23 hours, before the call is made; a
// deferral by our budget and a refusal of every mail, after which the mail has certainly not left, give the
// full time back. Every other end of a first attempt, a crash or a database error before the call included,
// keeps the 23 hours: a mail may then be given up early, but never sent twice.
//
// After the waitlist's end (src/end.ts) no mail of any kind leaves: what still waits is cancelled.
import type { RequestContext } from './app.ts';
import type { Config } from './config.ts';
import { HOUR, MAIL_LIFE, MINUTE } from './config.ts';
import { decrypt, fromBase64Url, randomBytes, sha256 } from './crypto.ts';
import { reached } from './end.ts';
import { render, sender, type HoldReason, type MailTransport, type SendResult } from './mail.ts';
import type { D1Database, D1PreparedStatement } from './platform.ts';
import { bytes, int, q, type Params } from './sql.ts';
import { budgetParams, dayOf, dayStart, hourStart, sentSql } from './time.ts';
import { mintLink } from './tokens.ts';

/**
 * The lease, and the provider call's timeout, which must end before the lease does and, with the
 * database calls around it, inside the 30 seconds that Cloudflare gives waitUntil after a response.
 */
export const LEASE_MS = 60_000;
export const SEND_TIMEOUT_MS = 10_000;
/**
 * The rows of one cron pass, far more in an hour than the send budget allows in a day. The Workers free
 * plan gives an invocation 10 ms of CPU, 50 requests to other services and 1,000 D1 queries; a row costs
 * one request, about ten queries and under 1 ms of CPU (measured in Node.js). A pass that Cloudflare stops
 * half way loses nothing: its leased row is tried again with the same idempotency key.
 */
export const PASS_LIMIT = 5;
/** Backoff after attempt n (1-based): 30 s, 2 min, 10 min, 30 min, then hourly; each ±50 % jitter. */
const BACKOFF = [30_000, 2 * MINUTE, 10 * MINUTE, 30 * MINUTE, HOUR];

export function backoff(attempt: number, random: () => number = Math.random): number {
  const base = BACKOFF[Math.min(Math.max(attempt, 1), BACKOFF.length) - 1]!;
  return Math.round(base * (0.5 + random()));
}

export type DispatchOutcome = 'sent' | 'cancelled' | 'deferred' | 'retry' | 'failed' | 'skipped' | `held_${HoldReason}`;

/** The provider refused a mail for the whole account, and the time it asked us to wait has not passed. */
const HOLD = `EXISTS (SELECT 1 FROM email_outbox h WHERE h.status = 'pending' AND h.last_error_code = 'rate_limited' AND h.next_attempt_at > :now)`;

/** From the first call that may have reached the provider to the last one: inside its 24-hour key window. */
const GIVE_UP_MS = 23 * HOUR;

export interface DispatchDeps {
  db: D1Database;
  config: Config;
  transport: MailTransport;
  now: () => number;
  random?: () => number;
  /** The provider call's timeout (SEND_TIMEOUT_MS unless a test shortens it). */
  sendTimeoutMs?: number;
}

const TERMINAL_WIPE = 'params_ciphertext = NULL, params_key_version = NULL, lease_until = NULL, lease_token = NULL';
const FENCE = "id = :id AND status = 'sending' AND lease_token = :lt";
const FENCE_O = "o.id = :id AND o.status = 'sending' AND o.lease_token = :lt";

function finishing(d: DispatchDeps, id: string, lease: Uint8Array, status: 'cancelled' | 'failed', code: string): D1PreparedStatement {
  return q(d.db, `UPDATE email_outbox SET status = :status, completed_at = :now, last_error_code = :code, ${TERMINAL_WIPE} WHERE ${FENCE}`,
    { status, code, now: d.now(), id, lt: lease });
}

async function finish(d: DispatchDeps, id: string, lease: Uint8Array, status: 'cancelled' | 'failed', code: string): Promise<void> {
  await finishing(d, id, lease, status, code).run();
}

/**
 * A confirmation mail whose earlier attempt the provider may have delivered without an answer (a
 * timeout, or a crash after acceptance) and whose entry has since been confirmed, so that mail was
 * delivered and used: the row is cancelled and, unless the entry's latest submission already has one,
 * a `confirmation_sent` event is recorded without a provider id (PRIV-4 at least once).
 */
async function cancelDeliveredConfirmation(d: DispatchDeps, id: string, lease: Uint8Array, templateVersion: string): Promise<void> {
  const params: Params = { id, lt: lease, now: d.now(), tv: templateVersion };
  await d.db.batch([
    q(d.db, `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, template_version, provider_message_id, occurred_at)
      SELECT s.entry_id, 'confirmation_sent', s.notice_version, s.notice_sha256, s.form_version, s.purposes, 'system', :tv, NULL, :now
      FROM consent_event s JOIN email_outbox o ON o.entry_id = s.entry_id
      WHERE ${FENCE_O} AND o.kind = 'confirm'
        AND s.id = (SELECT l.id FROM consent_event l WHERE l.entry_id = o.entry_id AND l.kind = 'submitted' ORDER BY l.occurred_at DESC, l.id DESC LIMIT 1)
        AND NOT EXISTS (SELECT 1 FROM consent_event c WHERE c.entry_id = s.entry_id AND c.kind = 'confirmation_sent' AND c.occurred_at >= s.occurred_at)`, params),
    q(d.db, `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = 'withdrawn', ${TERMINAL_WIPE} WHERE ${FENCE}`, params),
  ]);
}

interface Leased {
  kind: 'confirm' | 'beta_update';
  template_version: string;
  params_ciphertext: unknown;
  params_key_version: unknown;
  give_up_at: unknown;
  created_at: unknown;
  attempts: unknown;
  last_error_code: unknown;
  entry_id: string;
  status: string;
  suppressed: unknown;
  manage_epoch: unknown;
  unsubscribed_at: unknown;
  email_ciphertext: unknown;
  email_key_version: unknown;
  ledger_suppressed: unknown;
  ledger_erased: unknown;
  ledger_unsubscribed: unknown;
}

/** A row whose stored data cannot be sent (its ciphertext, parameters or template): never retried. */
class Unsendable extends Error {}

/**
 * Dispatches one outbox row, if it is due and this dispatcher wins its lease. Once leased, the row
 * always ends in a recorded state: a row that cannot be sent fails permanently, and any other error
 * (a transient database failure) puts it back with backoff, so one bad row cannot block the queue
 * or spend the send budget on every pass (AGENTS.md 8.2).
 */
export async function dispatchRow(d: DispatchDeps, id: string): Promise<DispatchOutcome> {
  const lease = randomBytes(16);
  const started = d.now();
  const leased = await q(d.db, `UPDATE email_outbox SET status = 'sending', lease_until = :lu, lease_token = :lt, attempts = attempts + 1,
      give_up_at = CASE WHEN attempts = 0 THEN min(give_up_at, :window) ELSE give_up_at END
    WHERE id = :id AND attempts < 40 AND give_up_at > :now
      AND ((status = 'pending' AND next_attempt_at <= :now) OR (status = 'sending' AND lease_until <= :now)) AND NOT ${HOLD}`,
  { id, lt: lease, now: started, window: started + GIVE_UP_MS, lu: started + LEASE_MS }).run();
  if (leased.meta.changes !== 1) return 'skipped';
  try {
    return await dispatchLeased(d, id, lease);
  } catch (error) {
    if (error instanceof Unsendable) {
      await finish(d, id, lease, 'failed', 'internal_error');
      return 'failed';
    }
    const attempts = await q(d.db, `SELECT attempts, give_up_at FROM email_outbox WHERE ${FENCE}`, { id, lt: lease }).first<{ attempts: unknown; give_up_at: unknown }>();
    if (attempts === null) return 'failed';
    const next = d.now() + backoff(Number(attempts.attempts), d.random);
    if (next >= Number(attempts.give_up_at)) {
      await finish(d, id, lease, 'failed', 'internal_error');
      return 'failed';
    }
    await q(d.db, `UPDATE email_outbox SET status = 'pending', lease_until = NULL, lease_token = NULL, next_attempt_at = :next, last_error_code = 'internal_error'
      WHERE ${FENCE}`, { id, lt: lease, next }).run();
    return 'retry';
  }
}

/** Decrypts, or reports the row as unsendable. */
async function open(key: CryptoKey | undefined, ciphertext: Uint8Array | null, aad: string): Promise<string> {
  if (key === undefined || ciphertext === null) throw new Unsendable('no key or ciphertext');
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(await decrypt(key, ciphertext, aad));
  } catch {
    throw new Unsendable('not decryptable');
  }
}

async function dispatchLeased(d: DispatchDeps, id: string, lease: Uint8Array): Promise<DispatchOutcome> {
  // The pre-send re-check: the entry, its state, its live token and the withdrawal ledger.
  const ledger = (kind: string, applies: string) => `(SELECT count(*) FROM withdrawal_ledger l WHERE l.email_hash = e.email_hash
    AND l.email_hash_version = e.email_hash_version AND l.kind = '${kind}'${applies})`;
  if (reached(d.config, 'signUpsEnd', d.now())) {
    await finish(d, id, lease, 'cancelled', 'withdrawn');
    return 'cancelled';
  }
  const row = await q(d.db, `SELECT o.kind, o.template_version, o.params_ciphertext, o.params_key_version, o.give_up_at, o.created_at, o.attempts, o.last_error_code, o.entry_id,
      e.status, e.suppressed, e.manage_epoch, e.unsubscribed_at, e.email_ciphertext, e.email_key_version,
      ${ledger('suppressed', '')} AS ledger_suppressed,
      ${ledger('erased', ' AND l.recorded_at > e.created_at')} AS ledger_erased,
      ${ledger('unsubscribed', ' AND l.recorded_at > e.created_at')} AS ledger_unsubscribed
    FROM email_outbox o JOIN waitlist_entry e ON e.id = o.entry_id WHERE ${FENCE_O}`, { id, lt: lease }).first<Leased>();
  if (row === null) return 'cancelled'; // the entry and, by cascade, the row are gone (an erasure)
  if (Number(row.suppressed) === 1 || Number(row.ledger_suppressed) > 0) {
    await finish(d, id, lease, 'cancelled', 'suppressed');
    return 'cancelled';
  }
  const pendingRejoin = row.status === 'pending' && row.unsubscribed_at !== null;
  let confirmToken: string | null = null;
  if (row.kind === 'confirm') {
    const params = bytes(row.params_ciphertext);
    const encKey = d.config.emailEncKeys.keys.get(int(row.params_key_version) ?? -1);
    if (row.status === 'confirmed' && Number(row.attempts) > 1) {
      await cancelDeliveredConfirmation(d, id, lease, row.template_version);
      return 'cancelled';
    }
    if (row.status !== 'pending' || params === null || encKey === undefined) {
      await finish(d, id, lease, 'cancelled', 'withdrawn');
      return 'cancelled';
    }
    const opened = await open(encKey, params, `email_outbox.params|${id}`);
    let parsed: unknown;
    try {
      parsed = JSON.parse(opened);
    } catch {
      throw new Unsendable('parameters are not JSON');
    }
    const token = (parsed as { token?: unknown } | null)?.token;
    if (typeof token !== 'string') throw new Unsendable('no token in the parameters');
    confirmToken = token;
    const raw = fromBase64Url(confirmToken);
    const live = raw === null ? null : await q(d.db, `SELECT 1 AS live FROM confirmation_token WHERE token_hash = :th AND entry_id = :eid
      AND used_at IS NULL AND superseded_at IS NULL AND expires_at > :now`, { th: await sha256(raw), eid: row.entry_id, now: d.now() }).first();
    if (live === null) {
      await finish(d, id, lease, 'cancelled', 'withdrawn');
      return 'cancelled';
    }
  } else if (row.status !== 'confirmed') {
    await finish(d, id, lease, 'cancelled', 'withdrawn');
    return 'cancelled';
  }
  // A ledger row that applies cancels every mail, except that an `unsubscribed` row lets through the
  // confirmation mail of a pending re-join, which the re-join needs while the row is held.
  if (Number(row.ledger_erased) > 0 || (Number(row.ledger_unsubscribed) > 0 && !(row.kind === 'confirm' && pendingRejoin))) {
    await finish(d, id, lease, 'cancelled', 'withdrawn');
    return 'cancelled';
  }

  // Render with links at the entry's current epoch (decision 6): a pending re-join's mail carries
  // manage_epoch + 1, the epoch its confirmation will set; every other entry's carries manage_epoch.
  // Decrypting and rendering come before the send budget, so an unsendable row spends none of it.
  const to = await open(d.config.emailEncKeys.keys.get(int(row.email_key_version) ?? -1), bytes(row.email_ciphertext), `waitlist_entry.email|${row.entry_id}`);
  const epoch = Number(row.manage_epoch) + (pendingRejoin ? 1 : 0);
  const origin = d.config.siteOrigin;
  let rendered: ReturnType<typeof render>;
  try {
    rendered = render(row.template_version, {
      confirmUrl: confirmToken === null ? null : `${origin}/confirm/#token=${confirmToken}`,
      manageUrl: `${origin}/manage/#token=${await mintLink(d.config, 'manage', row.entry_id, epoch)}`,
      oneClickUrl: `${origin}/api/v1/waitlist/unsubscribe/${await mintLink(d.config, 'unsubscribe', row.entry_id, epoch)}`,
    }, d.config.senderIdentity);
  } catch {
    throw new Unsendable('template not renderable');
  }

  // The send budget, counted at send time; a share is reserved for confirmation mail. It counts mails that
  // may have left, not calls: an attempt after an unknown outcome repeats the same idempotency key, so the
  // provider sends at most one mail for both and the first attempt's count stands (a revocation, which
  // changes the key, clears the marker: src/ops.ts). Counting each call would let an outage of the provider
  // use up the day's budget without a single mail. The price: a mail that left on a late retry is counted at
  // its first attempt, so in the day after an outage up to twice the budget can leave (SEND_CEILING).
  const now = d.now();
  const counted = Number(row.attempts) > 1 && (row.last_error_code === 'timeout' || row.last_error_code === 'provider_unavailable');
  const share = row.kind === 'confirm' ? 1 : 1 - d.config.budgets.confirmReservedShare;
  const budget: Params = {
    ...(await budgetParams(d.config, now)),
    lim24: Math.floor(d.config.budgets.send24h * share), lim31: Math.floor(d.config.budgets.send31d * share),
    hw: hourStart(now), dw: dayStart(now), lt: lease, sexp: dayStart(now) + d.config.retention.sendCounterMs,
  };
  const taken = counted ? null : await d.db.batch([
    q(d.db, `INSERT INTO rate_counter (scope, bucket, window_start, count, last_request, expires_at)
      SELECT 'global_send_hour', :sendb, :hw, 1, :lt, :sexp
      WHERE ${sentSql('global_send_hour', ':sendb', ':g24')} < :lim24 AND ${sentSql('global_send_day', ':sendb', ':g31')} < :lim31
      ON CONFLICT (scope, bucket, window_start) DO UPDATE SET count = count + 1, last_request = excluded.last_request`, budget),
    q(d.db, `INSERT INTO rate_counter (scope, bucket, window_start, count, last_request, expires_at)
      SELECT 'global_send_day', :sendb, :dw, 1, :lt, :sexp
      WHERE EXISTS (SELECT 1 FROM rate_counter WHERE scope = 'global_send_hour' AND bucket = :sendb AND window_start = :hw AND last_request = :lt)
      ON CONFLICT (scope, bucket, window_start) DO UPDATE SET count = count + 1, last_request = excluded.last_request`, budget),
  ]);
  // The end of a mail that this attempt did not send: its full time again, unless an earlier call may have
  // delivered it.
  const giveup = Number(row.attempts) > 1 ? Number(row.give_up_at) : Number(row.created_at) + MAIL_LIFE[row.kind];
  if (taken !== null && taken[0]!.meta.changes !== 1) {
    // Exhausted: the row waits for the next hour bucket (the earliest the window can free); the
    // attempt is not counted. A count leaves the window 24 hours after it was taken, so with 23 hours only
    // every mail queued in the hour that used the budget up would fail just before its turn.
    await q(d.db, `UPDATE email_outbox SET status = 'pending', lease_until = NULL, lease_token = NULL, attempts = attempts - 1,
        next_attempt_at = :next, give_up_at = :giveup, last_error_code = 'budget_exhausted' WHERE ${FENCE}`,
    { id, lt: lease, giveup, next: hourStart(now) + HOUR + Math.floor((d.random ?? Math.random)() * MINUTE) }).run();
    return 'deferred';
  }

  const controller = new AbortController();
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<SendResult>((resolve) => {
    timer = setTimeout(() => {
      controller.abort();
      resolve({ ok: false, code: 'timeout' });
    }, d.sendTimeoutMs ?? SEND_TIMEOUT_MS);
  });
  let result: SendResult;
  try {
    result = await Promise.race([
      d.transport.send({ outboxId: id, kind: row.kind, to, from: sender(), replyTo: d.config.senderIdentity.replyTo, ...rendered, idempotencyKey: `${id}.${epoch}` }, controller.signal),
      timeout,
    ]);
  } catch {
    result = { ok: false, code: 'provider_unavailable' };
  } finally {
    clearTimeout(timer);
  }

  const done = d.now();
  if (result.ok) {
    const params: Params = { id, lt: lease, now: done, mid: result.messageId?.slice(0, 128) ?? null, tv: row.template_version, day: dayOf(done) };
    await d.db.batch([
      q(d.db, `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, template_version, provider_message_id, occurred_at)
        SELECT s.entry_id, 'confirmation_sent', s.notice_version, s.notice_sha256, s.form_version, s.purposes, 'system', :tv, :mid, :now
        FROM consent_event s JOIN email_outbox o ON o.entry_id = s.entry_id
        WHERE ${FENCE_O} AND o.kind = 'confirm' AND s.kind = 'submitted' ORDER BY s.occurred_at DESC, s.id DESC LIMIT 1`, params),
      q(d.db, `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'confirmation_sent', 1
        WHERE EXISTS (SELECT 1 FROM email_outbox o WHERE ${FENCE_O} AND o.kind = 'confirm')
        ON CONFLICT (day, step) DO UPDATE SET count = count + 1`, params),
      q(d.db, `UPDATE email_outbox SET status = 'sent', completed_at = :now, provider_message_id = :mid, last_error_code = NULL, ${TERMINAL_WIPE}
        WHERE ${FENCE}`, params),
    ]);
    return 'sent';
  }
  // The provider said that it did not send this mail: the count of this attempt goes back, in the same
  // transaction as the outcome and fenced on the same lease.
  const refund = taken === null ? [] : (['global_send_hour', 'global_send_day'] as const).map((scope) => q(d.db, `UPDATE rate_counter SET count = count - 1
    WHERE scope = '${scope}' AND bucket = :sendb AND window_start = :w AND count > 0 AND EXISTS (SELECT 1 FROM email_outbox WHERE ${FENCE})`,
  { sendb: budget.sendb!, w: scope === 'global_send_hour' ? hourStart(now) : dayStart(now), id, lt: lease }));
  if (result.code === 'rejected_permanent') {
    await d.db.batch([...refund, finishing(d, id, lease, 'failed', 'rejected_permanent')]);
    return 'failed';
  }
  const jitter = Math.floor((d.random ?? Math.random)() * 5000);
  if (result.code === 'rate_limited') {
    // As in a budget deferral the attempt is not counted, because nothing was sent. The row stays pending
    // also when it cannot outlive the wait: failing it here would end the hold and burn the next mail.
    const until = Math.min(done + Math.max(result.retryAfterMs, 1000) + jitter, giveup);
    await d.db.batch([...refund, q(d.db, `UPDATE email_outbox SET status = 'pending', lease_until = NULL, lease_token = NULL, attempts = attempts - 1,
      next_attempt_at = :until, give_up_at = :giveup, last_error_code = 'rate_limited' WHERE ${FENCE}`, { id, lt: lease, until, giveup })]);
    return `held_${result.reason}`;
  }
  const next = Math.max(done + backoff(Number(row.attempts), d.random), result.retryAfterMs === undefined ? 0 : done + result.retryAfterMs + jitter);
  if (next >= Number(row.give_up_at)) {
    await finish(d, id, lease, 'failed', result.code);
    return 'failed';
  }
  await q(d.db, `UPDATE email_outbox SET status = 'pending', lease_until = NULL, lease_token = NULL, next_attempt_at = :next, last_error_code = :code
    WHERE ${FENCE}`, { id, lt: lease, next, code: result.code }).run();
  return 'retry';
}

/** After a 202: dispatch the new row in waitUntil, after the response. */
export function dispatchSoon(rc: RequestContext, id: string): void {
  if (rc.deps.dispatchAfterResponse === false) return;
  rc.ctx.waitUntil(dispatchRow({ db: rc.env.DB, config: rc.config, transport: rc.transport, now: rc.deps.now }, id).catch(() => 'failed'));
}

/**
 * The cron's pass: finish rows past their give-up, then dispatch due rows and expired leases,
 * confirmation mail first. A refusal that holds every mail ends the pass.
 */
export async function dispatchDue(d: DispatchDeps, limit = PASS_LIMIT): Promise<Record<string, number>> {
  const now = d.now();
  if (reached(d.config, 'signUpsEnd', now)) {
    const ended = await q(d.db, `UPDATE email_outbox SET status = 'cancelled', completed_at = :now, last_error_code = 'withdrawn', ${TERMINAL_WIPE}
      WHERE status = 'pending' OR (status = 'sending' AND lease_until <= :now)`, { now }).run();
    return { ended: ended.meta.changes };
  }
  const givenUp = await q(d.db, `UPDATE email_outbox SET status = 'failed', completed_at = :now, last_error_code = coalesce(last_error_code, 'timeout'), ${TERMINAL_WIPE}
    WHERE give_up_at <= :now AND (status = 'pending' OR (status = 'sending' AND lease_until <= :now))`, { now }).run();
  const due = await q(d.db, `SELECT id FROM email_outbox
    WHERE give_up_at > :now AND ((status = 'pending' AND next_attempt_at <= :now) OR (status = 'sending' AND lease_until <= :now))
    ORDER BY CASE kind WHEN 'confirm' THEN 0 ELSE 1 END, next_attempt_at LIMIT :limit`, { now, limit }).all<{ id: string }>();
  const counts: Record<string, number> = { given_up: givenUp.meta.changes };
  for (const { id } of due.results) {
    // One row's failure (even of its lease write) never stops the pass for the rows behind it.
    const outcome = await dispatchRow(d, id).catch((): 'error' => 'error');
    counts[outcome] = (counts[outcome] ?? 0) + 1;
    if (outcome.startsWith('held_')) break;
  }
  return counts;
}
