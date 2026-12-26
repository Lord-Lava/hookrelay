// POST /api/v1/waitlist/confirmations (plan 11.4, ADR-042 decisions 6 and 7). One batch: use the
// token (only a live token of a PENDING entry), and, guarded on this request's use of it, delete the
// address's `unsubscribed` ledger row when the entry is a pending re-join, record the consent event,
// confirm the entry (raising the epoch of a re-join, so links sent before its unsubscribe retire)
// and issue a one-hour follow-up token. Concurrent confirmations: exactly one uses the token.
import type { RequestContext } from '../app.ts';
import { HOUR } from '../config.ts';
import { decodeUtf8, fields, HttpError, json, parseStrictJson, problem } from '../http.ts';
import { bytes, q } from '../sql.ts';
import { equalBytes } from '../crypto.ts';
import { addMonths, dayOf } from '../time.ts';
import { hashPresented, newRandomToken } from '../tokens.ts';

const OWN = 'SELECT entry_id FROM confirmation_token WHERE token_hash = :th AND used_by = :req';
export const CONFIRMATION_BATCH = [
  /* 0 */ `UPDATE confirmation_token SET used_at = :now, used_by = :req
     WHERE token_hash = :th AND used_at IS NULL AND superseded_at IS NULL AND expires_at > :now
       AND entry_id IN (SELECT id FROM waitlist_entry WHERE status = 'pending')`,
  /* 1 */ `DELETE FROM withdrawal_ledger WHERE kind = 'unsubscribed' AND (email_hash, email_hash_version) IN
     (SELECT email_hash, email_hash_version FROM waitlist_entry WHERE id IN (${OWN}) AND status = 'pending' AND unsubscribed_at IS NOT NULL)`,
  /* 2 */ `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, occurred_at)
     SELECT s.entry_id, 'confirmed', s.notice_version, s.notice_sha256, s.form_version, s.purposes, 'email_link', :now
     FROM consent_event s JOIN waitlist_entry e ON e.id = s.entry_id
     WHERE s.entry_id IN (${OWN}) AND e.status = 'pending' AND s.kind = 'submitted'
     ORDER BY s.occurred_at DESC, s.id DESC LIMIT 1`,
  /* 3 */ `UPDATE waitlist_entry SET status = 'confirmed', confirmed_at = :now, updated_at = max(:now, updated_at),
       manage_epoch = CASE WHEN unsubscribed_at IS NOT NULL THEN manage_epoch + 1 ELSE manage_epoch END,
       unsubscribed_at = NULL,
       design_partner_contact = coalesce((SELECT s.purposes = 'waitlist+design_partner' FROM consent_event s
         WHERE s.entry_id = waitlist_entry.id AND s.kind = 'submitted' ORDER BY s.occurred_at DESC, s.id DESC LIMIT 1), 0),
       purge_after = :cpurge, last_request = :req
     WHERE id IN (${OWN}) AND status = 'pending'`,
  /* 4 */ `INSERT INTO follow_up_token (token_hash, entry_id, expires_at)
     SELECT :fth, id, :fexp FROM waitlist_entry WHERE id IN (${OWN}) AND status = 'confirmed' AND last_request = :req`,
  /* 5 */ `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'confirmed', 1
     WHERE EXISTS (SELECT 1 FROM waitlist_entry WHERE id IN (${OWN}) AND status = 'confirmed' AND last_request = :req)
     ON CONFLICT (day, step) DO UPDATE SET count = count + 1`,
  /* 6 read back */ `SELECT t.used_by, t.used_at, e.status FROM confirmation_token t LEFT JOIN waitlist_entry e ON e.id = t.entry_id
     WHERE t.token_hash = :th`,
];

export async function confirm(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const input = fields(parseStrictJson(decodeUtf8(body)), { token: { type: 'string', required: true } });
  const hash = await hashPresented(input.token as string);
  if (hash === null) throw new HttpError(400, 'invalid-link');
  const followUp = await newRandomToken();
  const expires = rc.now + HOUR;
  const params = {
    now: rc.now, req: rc.req, th: hash, fth: followUp.hash, fexp: expires,
    cpurge: addMonths(rc.now, rc.config.retention.confirmedMonths), day: dayOf(rc.now),
  };
  const results = await rc.env.DB.batch(CONFIRMATION_BATCH.map((statement) => q(rc.env.DB, statement, params)));
  const row = results[6]!.results[0] as { used_by: unknown; used_at: unknown; status: unknown } | undefined;
  const usedBy = bytes(row?.used_by ?? null);
  if (usedBy !== null && equalBytes(usedBy, rc.req)) {
    return json(200, { status: 'confirmed', followUpToken: followUp.raw, followUpExpiresAt: new Date(expires).toISOString() });
  }
  // A used token of an entry that is still confirmed: the same answer, without a follow-up token.
  if (row !== undefined && row.used_at !== null && row.status === 'confirmed') return json(200, { status: 'confirmed' });
  // Unknown, expired, superseded, or the entry has moved on: the page links to the form.
  return problem(410, 'link-expired', rc.requestId);
}
