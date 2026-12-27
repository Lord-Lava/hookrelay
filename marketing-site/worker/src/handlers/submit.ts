// POST /api/v1/waitlist (plan 11.4 and 11.5, ADR-042 decisions 7 and 8, MW-D29). After the guards:
// strict fields, the honeypot, the address checks, the idempotency fast path, the challenge (fail
// closed), then ONE D1 batch that takes the submission caps, claims the Idempotency-Key, applies the
// mail caps and writes the entry, the token, the outbox row, the consent event and the funnel count,
// every statement after the claim guarded on this request's own stamps, so the writes are all or
// nothing and the branch is decided in SQL. Reading the claim back decides 202, the stored 202, 409,
// 429 or 503. The 202 is byte-identical whatever the address's state (SEC-9); it differs only with
// the global send budget of the complete hours before the current one (`mailDelayed`, src/time.ts),
// which is the same for every address and which no submission of the current hour can change.
import { CONFIRMATION_LINK_MS } from '../../../src/config/waitlist-end.ts';
import type { RequestContext } from '../app.ts';
import { DAY, HOUR, MAIL_LIFE, PREVIEW_DOMAIN, TEST_DOMAINS } from '../config.ts';
import { encrypt, equalBytes, utf8 } from '../crypto.ts';
import { decodeUtf8, fields, HttpError, json, parseStrictJson, problem } from '../http.ts';
import { CURRENT_FORM, CURRENT_TEMPLATES, NOTICES } from '../legal.generated.ts';
import { budgetParams, dayOf, dayStart, hourStart, sendBudgetSql } from '../time.ts';
import { bytes, q, type Params } from '../sql.ts';
import {
  challengeIdempotencyKey, emailHash, emailSendBucket, fingerprint, globalBucket, idempotencyKeyHash, ipBucket, prefixBucket,
} from '../subjects.ts';
import { newRandomToken } from '../tokens.ts';
import { IDEMPOTENCY_KEY, isTestDomain, normaliseEmail } from '../validate.ts';

/** The preview's rule: the normalised address's domain is exactly example.com. */
function isPreviewDomain(address: string): boolean {
  return address.slice(address.lastIndexOf('@') + 1) === PREVIEW_DOMAIN;
}
import { dispatchSoon } from '../outbox.ts';

const SPEC = {
  email: { type: 'string', required: true },
  challengeToken: { type: 'string', required: true },
  noticeVersion: { type: 'string', required: true },
  formVersion: { type: 'string', required: true },
  ageAndCountryConfirmed: { type: 'boolean', required: true },
  designPartnerContact: { type: 'boolean', required: false },
  company: { type: 'string', required: false },
} as const;

/** The token's lifetime; the waitlist's end counts on it (src/config/waitlist-end.ts). */
const TOKEN_MS = CONFIRMATION_LINK_MS;

function accepted(mailDelayed: boolean): Response {
  return json(202, { status: 'check-your-inbox', mailDelayed });
}

// SQL fragments of the batch. :req is this request's 16 random bytes; a row "stamped" with it was
// written by this request and no other (not a timestamp, which two isolates can share).
const CLAIM = 'EXISTS (SELECT 1 FROM idempotency_record WHERE key_hash = :k AND request_id = :req)';
const stamp = (scope: string, bucket: string, window: string) =>
  `EXISTS (SELECT 1 FROM rate_counter WHERE scope = '${scope}' AND bucket = ${bucket} AND window_start = ${window} AND last_request = :req)`;
const IP_STAMP = stamp('ip_submit_hour', ':ipb', ':hw');
const GLOBAL_STAMP = stamp('global_submit_hour', ':gb', ':hw');
const EMAIL_STAMP = stamp('email_send_day', ':mb', ':dw');
const MAIL_STAMP = `${EMAIL_STAMP} AND ${stamp('prefix_submit_day', ':pb', ':dw')}`;
const SUPPRESSED = `(EXISTS (SELECT 1 FROM waitlist_entry WHERE email_hash = :eh AND suppressed = 1)
  OR EXISTS (SELECT 1 FROM withdrawal_ledger WHERE email_hash = :eh AND email_hash_version = :ehv AND kind = 'suppressed'))`;
/** A confirmation mail is due: no entry, an UNSUBSCRIBED one (a re-join) or a PENDING one past the cooldown; never to a suppressed address. */
const MAIL_DUE = `(${CLAIM} AND NOT ${SUPPRESSED} AND (NOT EXISTS (SELECT 1 FROM waitlist_entry WHERE email_hash = :eh)
  OR EXISTS (SELECT 1 FROM waitlist_entry WHERE email_hash = :eh AND (status = 'unsubscribed'
    OR (status = 'pending' AND (last_confirmation_sent_at IS NULL OR last_confirmation_sent_at <= :cooldown_before))))))`;
/** The entry this request wrote with a confirmation mail queued. */
const OWN_MAILED = `FROM waitlist_entry WHERE email_hash = :eh AND last_request = :req AND last_confirmation_sent_at = :now AND ${MAIL_STAMP}`;
const REJOINING = "SELECT id FROM waitlist_entry WHERE email_hash = :eh AND status = 'unsubscribed'";
const counter = (scope: string, bucket: string, window: string, expires: string, guard: string, cap: string) =>
  `INSERT INTO rate_counter (scope, bucket, window_start, count, last_request, expires_at)
   SELECT '${scope}', ${bucket}, ${window}, 1, :req, ${expires} WHERE ${guard}
   ON CONFLICT (scope, bucket, window_start) DO UPDATE SET count = count + 1, last_request = excluded.last_request
   WHERE rate_counter.count < ${cap}`;

export const SUBMISSION_BATCH = [
  /* 0 */ 'DELETE FROM idempotency_record WHERE key_hash = :k AND expires_at <= :now',
  /* 1 submission caps */ counter('ip_submit_hour', ':ipb', ':hw', ':hexp', '1', ':ipcap'),
  /* 2 */ counter('global_submit_hour', ':gb', ':hw', ':hexp', IP_STAMP, ':gcap'),
  /* 3 the claim */ `INSERT INTO idempotency_record (key_hash, fingerprint, request_id, created_at, expires_at)
     SELECT :k, :fp, :req, :now, :iexp WHERE ${IP_STAMP} AND ${GLOBAL_STAMP} ON CONFLICT (key_hash) DO NOTHING`,
  /* 4 mail caps */ counter('email_send_day', ':mb', ':dw', ':dexp', MAIL_DUE, ':addrcap'),
  /* 5 */ counter('prefix_submit_day', ':pb', ':dw', ':dexp', `${MAIL_DUE} AND ${EMAIL_STAMP}`, ':prefixcap'),
  // 6 to 10: a re-join holds only what a new submission would (ADR-042 decision 7).
  /* 6 */ `DELETE FROM consent_event WHERE entry_id IN (${REJOINING}) AND ${CLAIM}`,
  /* 7 */ `DELETE FROM follow_up_answer WHERE entry_id IN (${REJOINING}) AND ${CLAIM}`,
  /* 8 */ `DELETE FROM follow_up_token WHERE entry_id IN (${REJOINING}) AND ${CLAIM}`,
  /* 9 */ `DELETE FROM confirmation_token WHERE entry_id IN (${REJOINING}) AND ${CLAIM}`,
  /* 10 */ `DELETE FROM email_outbox WHERE entry_id IN (${REJOINING}) AND status IN ('sent', 'failed', 'cancelled') AND ${CLAIM}`,
  /* 11 the entry */ `INSERT INTO waitlist_entry (id, email_hash, email_hash_version, email_ciphertext, email_key_version, status, created_at,
       updated_at, last_confirmation_sent_at, last_request, purge_after)
     SELECT :newid, :eh, :ehv, :ct, :ekv, 'pending', :now, :now, CASE WHEN ${MAIL_STAMP} THEN :now END, :req, :ppurge WHERE ${CLAIM}
     ON CONFLICT (email_hash) DO UPDATE SET
       status = 'pending',
       updated_at = max(:now, coalesce(unsubscribed_at, 0) + 1, updated_at),
       confirmed_at = CASE WHEN status = 'unsubscribed' THEN NULL ELSE confirmed_at END,
       design_partner_contact = CASE WHEN status = 'unsubscribed' THEN 0 ELSE design_partner_contact END,
       last_confirmation_sent_at = CASE WHEN ${MAIL_STAMP} THEN :now ELSE last_confirmation_sent_at END,
       last_request = :req,
       purge_after = :ppurge
     WHERE status = 'unsubscribed' OR (status = 'pending' AND ${MAIL_STAMP})`,
  /* 12 */ `UPDATE confirmation_token SET superseded_at = :now
     WHERE entry_id IN (SELECT id ${OWN_MAILED}) AND used_at IS NULL AND superseded_at IS NULL`,
  /* 13 */ `INSERT INTO confirmation_token (token_hash, entry_id, created_at, expires_at) SELECT :th, id, :now, :texp ${OWN_MAILED}`,
  /* 14 */ `INSERT INTO email_outbox (id, entry_id, kind, template_version, status, attempts, next_attempt_at, give_up_at,
       params_ciphertext, params_key_version, created_at)
     SELECT :oid, id, 'confirm', :tv, 'pending', 0, :now, :giveup, :pct, :pkv, :now ${OWN_MAILED}`,
  /* 15 */ `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, occurred_at)
     SELECT id, 'submitted', :nv, :nsha, :fv, :purposes, 'web_form', :now FROM waitlist_entry WHERE email_hash = :eh AND last_request = :req`,
  /* 16 */ `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'submitted', 1 WHERE ${CLAIM}
     ON CONFLICT (day, step) DO UPDATE SET count = count + 1`,
  /* 17 read back */ `SELECT r.request_id, r.fingerprint, ${sendBudgetSql(':sendb')} AS delayed
     FROM (SELECT 1) LEFT JOIN idempotency_record r ON r.key_hash = :k`,
];

export const OUTBOX_INSERT = 14;

function hexToBytes(hex: string): Uint8Array {
  return Uint8Array.from(hex.match(/../g)!, (pair) => Number.parseInt(pair, 16));
}

async function isMailDelayed(rc: RequestContext): Promise<boolean> {
  const row = await q(rc.env.DB, `SELECT ${sendBudgetSql(':sendb')} AS delayed`, await budgetParams(rc.config, rc.now)).first<{ delayed: number }>();
  return Number(row?.delayed ?? 0) === 1;
}

async function funnel(rc: RequestContext, step: string): Promise<void> {
  await q(rc.env.DB, `INSERT INTO funnel_daily (day, step, count) VALUES (:day, :step, 1)
    ON CONFLICT (day, step) DO UPDATE SET count = count + 1`, { day: dayOf(rc.now), step }).run();
}

export async function submit(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const { config, env, now } = rc;
  const key = rc.request.headers.get('Idempotency-Key');
  if (key === null || !IDEMPOTENCY_KEY.test(key)) throw new HttpError(400, 'invalid-request');
  const input = fields(parseStrictJson(decodeUtf8(body)), SPEC);
  const email = input.email as string;
  const challengeToken = input.challengeToken as string;
  const noticeVersion = input.noticeVersion as string;
  const formVersion = input.formVersion as string;
  if (email.length > 254) throw new HttpError(400, 'invalid-email');
  if (challengeToken.length === 0 || challengeToken.length > 2048) throw new HttpError(400, 'invalid-request');
  // The honeypot: a filled hidden field is a bot. The same 202 (with the same breaker flag), and
  // nothing is checked or stored.
  if (input.company !== null && input.company !== '') return accepted(await isMailDelayed(rc));
  // Only the current form: an earlier one has no box for the age and the country, or says something else there.
  if (formVersion !== CURRENT_FORM) throw new HttpError(400, 'invalid-request');
  // The form's required box. It is not stored by itself: the form version in the consent event stands for it.
  if (input.ageAndCountryConfirmed !== true) throw new HttpError(400, 'age-and-country-not-confirmed');
  const notice = NOTICES[noticeVersion];
  if (notice === undefined || !notice.accepting) throw new HttpError(400, 'unknown-notice-version');
  const normalised = normaliseEmail(email);
  if (!normalised.ok) throw new HttpError(400, 'invalid-email');
  // MW-D23: the local and preview Workers accept reserved test domains only (no real personal data).
  // Outside production no real address may enter the database (MW-D23): the public preview takes
  // example.com addresses only (decision row 370), a local Worker the reserved test TLDs.
  const allowed = config.environment === 'preview' ? isPreviewDomain(normalised.address) : isTestDomain(normalised.address, TEST_DOMAINS);
  if (config.environment !== 'production' && !allowed) throw new HttpError(400, 'invalid-email');
  const designPartner = input.designPartnerContact === true;

  const print = await fingerprint(config, JSON.stringify([normalised.address, noticeVersion, formVersion, designPartner]));
  const keyHash = await idempotencyKeyHash(config, key);
  // The fast path (an optimisation; the claim in the batch decides): a replay is answered at once.
  const stored = await q(env.DB, 'SELECT fingerprint FROM idempotency_record WHERE key_hash = :k AND expires_at > :now', { k: keyHash, now }).first();
  if (stored !== null) {
    if (!equalBytes(bytes(stored.fingerprint)!, print)) return problem(409, 'idempotency-key-reused', rc.requestId);
    return accepted(await isMailDelayed(rc));
  }

  const outcome = await rc.verifier.verify({ token: challengeToken, remoteIp: rc.ip, idempotencyKey: await challengeIdempotencyKey(config, key, print) });
  if (outcome === 'unavailable') return problem(503, 'temporarily-unavailable', rc.requestId, { 'Retry-After': '30' });
  if (outcome === 'failed') {
    await funnel(rc, 'rejected_challenge');
    return problem(403, 'challenge-failed', rc.requestId);
  }

  const hash = await emailHash(config, normalised.address);
  const entryId = crypto.randomUUID();
  const outboxId = crypto.randomUUID();
  const encVersion = config.emailEncKeys.current;
  const encKey = config.emailEncKeys.keys.get(encVersion)!;
  const token = await newRandomToken();
  const hw = hourStart(now);
  const dw = dayStart(now);
  const { budgets, retention } = config;
  const params: Params = {
    now, req: rc.req, k: keyHash, fp: print, iexp: now + retention.idempotencyMs,
    ipb: await ipBucket(config, rc.ip), hw, hexp: hw + HOUR + retention.subjectCounterMs, ipcap: budgets.ipSubmitHour,
    gb: await globalBucket(config), gcap: budgets.globalSubmitHour,
    eh: hash.hash, ehv: hash.version, newid: entryId,
    ct: await encrypt(encKey, utf8(normalised.address), `waitlist_entry.email|${entryId}`), ekv: encVersion,
    cooldown_before: now - budgets.confirmationCooldownMs,
    mb: await emailSendBucket(config, hash.hash), dw, dexp: dw + DAY + retention.subjectCounterMs, addrcap: budgets.confirmationsPerAddressDay,
    pb: await prefixBucket(config, rc.ip), prefixcap: budgets.prefixMailDay,
    ppurge: now + retention.pendingMs,
    th: token.hash, texp: now + TOKEN_MS,
    oid: outboxId, tv: CURRENT_TEMPLATES.confirm, giveup: now + MAIL_LIFE.confirm,
    pct: await encrypt(encKey, utf8(JSON.stringify({ token: token.raw })), `email_outbox.params|${outboxId}`), pkv: encVersion,
    nv: noticeVersion, nsha: hexToBytes(notice.sha256), fv: formVersion, purposes: designPartner ? 'waitlist+design_partner' : 'waitlist',
    day: dayOf(now),
    ...(await budgetParams(config, now)),
  };
  const results = await env.DB.batch(SUBMISSION_BATCH.map((statement) => q(env.DB, statement, params)));
  const claim = results[17]!.results[0] as { request_id: unknown; fingerprint: unknown; delayed: unknown } | undefined;
  const delayed = Number(claim?.delayed ?? 0) === 1;
  const owner = bytes(claim?.request_id ?? null);
  if (owner !== null) {
    if (equalBytes(owner, rc.req)) {
      if (results[OUTBOX_INSERT]!.meta.changes === 1) dispatchSoon(rc, outboxId);
      return accepted(delayed);
    }
    // Another request holds the key: its stored answer, or 409 for another body (never 503).
    return equalBytes(bytes(claim!.fingerprint)!, print) ? accepted(delayed) : problem(409, 'idempotency-key-reused', rc.requestId);
  }
  // No claim, and no other request's: a submission cap refused this request. The answer depends on
  // the client address and the global load only, never on the address submitted.
  const retryAfter = String(Math.max(1, Math.ceil((hw + HOUR - now) / 1000)));
  if (results[1]!.meta.changes === 0) {
    await funnel(rc, 'rejected_rate');
    return problem(429, 'rate-limited', rc.requestId, { 'Retry-After': retryAfter });
  }
  return problem(503, 'temporarily-unavailable', rc.requestId, { 'Retry-After': retryAfter });
}
