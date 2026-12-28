// POST /api/v1/waitlist/follow-up (plan 11.3 and 11.4, PRIV-5): the optional enumerated answers and
// the design-partner choice, accepted only with the one-hour follow-up token of a CONFIRMED entry,
// once. The choice can only be added here: the page's box starts empty whatever was chosen on the form,
// so false, like an absent field, keeps the stored choice, and the consent event records the purposes
// that hold after saving. No free text exists. Saving answers restarts the confirmed entry's retention (MW-Q15).
import type { RequestContext } from '../app.ts';
import { decodeUtf8, empty, fields, HttpError, parseStrictJson, problem } from '../http.ts';
import { FORMS } from '../legal.generated.ts';
import { q } from '../sql.ts';
import { addMonths, dayOf } from '../time.ts';
import { hashPresented } from '../tokens.ts';

export const USE_CASES = ['add_outgoing_webhooks', 'replace_in_house', 'notify_partners', 'exploring'] as const;
export const MONTHLY_VOLUMES = ['not_live', 'lt_100k', '100k_1m', '1m_10m', 'gt_10m'] as const;
export const RECEIVER_REGIONS = ['india', 'asia_other', 'europe', 'north_america', 'mixed', 'unknown'] as const;

const SPEC = {
  followUpToken: { type: 'string', required: true },
  formVersion: { type: 'string', required: true },
  useCase: { type: 'string', required: false },
  monthlyVolume: { type: 'string', required: false },
  receiverRegion: { type: 'string', required: false },
  designPartnerContact: { type: 'boolean', required: false },
} as const;

const OWN = 'SELECT entry_id FROM follow_up_token WHERE token_hash = :th AND used_by = :req';

export const FOLLOW_UP_BATCH = [
  /* 0 */ `UPDATE follow_up_token SET used_at = :now, used_by = :req
     WHERE token_hash = :th AND used_at IS NULL AND expires_at > :now
       AND entry_id IN (SELECT id FROM waitlist_entry WHERE status = 'confirmed')`,
  /* 1 */ `INSERT INTO follow_up_answer (entry_id, form_version, use_case, monthly_volume, receiver_region, answered_at)
     SELECT entry_id, :fv, :uc, :mv, :rr, :now FROM follow_up_token WHERE token_hash = :th AND used_by = :req
     ON CONFLICT (entry_id) DO UPDATE SET form_version = excluded.form_version, use_case = excluded.use_case,
       monthly_volume = excluded.monthly_volume, receiver_region = excluded.receiver_region, answered_at = excluded.answered_at`,
  /* 2 */ `UPDATE waitlist_entry SET design_partner_contact = max(design_partner_contact, :dp),
       updated_at = max(:now, updated_at), purge_after = :cpurge
     WHERE id IN (${OWN}) AND status = 'confirmed'`,
  /* 3 */ `INSERT INTO consent_event (entry_id, kind, notice_version, notice_sha256, form_version, purposes, channel, occurred_at)
     SELECT s.entry_id, 'follow_up_saved', s.notice_version, s.notice_sha256, :fv,
       CASE WHEN e.design_partner_contact = 1 THEN 'waitlist+design_partner' ELSE 'waitlist' END, 'web_form', :now
     FROM consent_event s JOIN waitlist_entry e ON e.id = s.entry_id
     WHERE s.entry_id IN (${OWN}) AND e.status = 'confirmed' AND s.kind = 'submitted'
     ORDER BY s.occurred_at DESC, s.id DESC LIMIT 1`,
  /* 4 */ `INSERT INTO funnel_daily (day, step, count) SELECT :day, 'follow_up_saved', 1
     WHERE EXISTS (${OWN}) ON CONFLICT (day, step) DO UPDATE SET count = count + 1`,
];

function enumerated(value: string | boolean | null | undefined, allowed: readonly string[]): string | null {
  if (value === null || value === undefined) return null;
  if (typeof value !== 'string' || !allowed.includes(value)) throw new HttpError(400, 'invalid-request');
  return value;
}

export async function followUp(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const input = fields(parseStrictJson(decodeUtf8(body)), SPEC);
  if (!Object.hasOwn(FORMS, input.formVersion as string)) throw new HttpError(400, 'invalid-request');
  const params = {
    now: rc.now, req: rc.req, fv: input.formVersion as string,
    uc: enumerated(input.useCase, USE_CASES), mv: enumerated(input.monthlyVolume, MONTHLY_VOLUMES), rr: enumerated(input.receiverRegion, RECEIVER_REGIONS),
    dp: input.designPartnerContact === true,
    cpurge: addMonths(rc.now, rc.config.retention.confirmedMonths), day: dayOf(rc.now),
  };
  const hash = await hashPresented(input.followUpToken as string);
  if (hash === null) throw new HttpError(400, 'invalid-link');
  const results = await rc.env.DB.batch(FOLLOW_UP_BATCH.map((statement) => q(rc.env.DB, statement, { ...params, th: hash })));
  return results[0]!.meta.changes === 1 ? empty(204) : problem(410, 'link-expired', rc.requestId);
}
