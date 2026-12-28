// The manage routes (plan 11.4; ADR-042 decision 6, exception B; PRIV-3): unsubscribe with a manage
// token, the RFC 8058 one-click unsubscribe with the path token (exempt from the Origin check, and
// accepting only the body List-Unsubscribe=One-Click), the withdrawal of the design-partner choice alone,
// and erasure; the last two refuse a one-click token.
// Each first takes the strict per-IP hourly counter, so guessing links costs the guesser.
import type { RequestContext } from '../app.ts';
import { HOUR } from '../config.ts';
import { decodeUtf8, fields, HttpError, json, mediaType, parseStrictJson, problem } from '../http.ts';
import { eraseEntry, unsubscribeEntry, withdrawChoice, type UnsubscribeChannel, type Withdrawal } from '../ops.ts';
import { buf } from '../crypto.ts';
import { bytes, q } from '../sql.ts';
import { emailSendBucket, manageIpBucket } from '../subjects.ts';
import { hourStart } from '../time.ts';
import { verifyLink, type VerifiedLink } from '../tokens.ts';

async function takeManageBudget(rc: RequestContext): Promise<void> {
  const window = hourStart(rc.now);
  const result = await q(rc.env.DB, `INSERT INTO rate_counter (scope, bucket, window_start, count, last_request, expires_at)
      VALUES ('ip_manage_hour', :b, :w, 1, :req, :exp)
      ON CONFLICT (scope, bucket, window_start) DO UPDATE SET count = count + 1, last_request = excluded.last_request
      WHERE rate_counter.count < :cap`, {
    b: await manageIpBucket(rc.config, rc.ip), w: window, req: rc.req, exp: window + HOUR + rc.config.retention.subjectCounterMs, cap: rc.config.budgets.ipManageHour,
  }).run();
  if (result.meta.changes === 0) throw new HttpError(429, 'rate-limited', { 'Retry-After': String(Math.max(1, Math.ceil((window + HOUR - rc.now) / 1000))) });
}

export function manageToken(body: Uint8Array): string {
  const input = fields(parseStrictJson(decodeUtf8(body)), { manageToken: { type: 'string', required: true } });
  const token = input.manageToken as string;
  if (token.length > 200) throw new HttpError(400, 'invalid-link');
  return token;
}

/** A deleted entry gets no mail, so its link is answered as a success, but under its own name (src/ops.ts Withdrawal). */
function withdrawalAnswer(rc: RequestContext, status: string, outcome: Withdrawal): Response {
  if (outcome === 'refused') return problem(400, 'invalid-link', rc.requestId);
  return json(200, { status: outcome === 'gone' ? 'already-deleted' : status });
}

async function unsubscribeWith(rc: RequestContext, link: VerifiedLink | null, channel: UnsubscribeChannel): Promise<Response> {
  if (link === null) return problem(400, 'invalid-link', rc.requestId);
  return withdrawalAnswer(rc, 'unsubscribed', await unsubscribeEntry(rc.env.DB, rc.config, { id: link.entryId, epoch: link.epoch, req: rc.req, now: rc.now, channel }));
}

export async function unsubscribe(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const token = manageToken(body);
  await takeManageBudget(rc);
  return unsubscribeWith(rc, await verifyLink(rc.config, 'manage', token), 'email_link');
}

/** Takes back the design-partner choice and the optional answers; the entry and its other mail stay. The answer never says whether there was a choice. */
export async function designPartnerWithdrawal(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const token = manageToken(body);
  await takeManageBudget(rc);
  const link = await verifyLink(rc.config, 'manage', token);
  if (link === null) return problem(400, 'invalid-link', rc.requestId);
  return withdrawalAnswer(rc, 'design-partner-withdrawn', await withdrawChoice(rc.env.DB, { id: link.entryId, epoch: link.epoch, req: rc.req, now: rc.now }));
}

/** RFC 8058: the body is exactly List-Unsubscribe=One-Click, form-encoded or as one multipart field. */
export async function isOneClickBody(request: Request, body: Uint8Array): Promise<boolean> {
  const type = mediaType(request);
  if (type === 'application/x-www-form-urlencoded') return decodeUtf8(body) === 'List-Unsubscribe=One-Click';
  let form: FormData;
  try {
    form = await new Response(buf(body), { headers: { 'Content-Type': request.headers.get('Content-Type') ?? '' } }).formData();
  } catch {
    return false;
  }
  const entries = [...form.entries()];
  return entries.length === 1 && entries[0]![0] === 'List-Unsubscribe' && entries[0]![1] === 'One-Click';
}

export async function oneClick(rc: RequestContext, body: Uint8Array): Promise<Response> {
  if (!(await isOneClickBody(rc.request, body))) return problem(400, 'invalid-request', rc.requestId);
  await takeManageBudget(rc);
  return unsubscribeWith(rc, await verifyLink(rc.config, 'unsubscribe', rc.params[0]!), 'one_click_header');
}

export async function erasure(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const token = manageToken(body);
  await takeManageBudget(rc);
  // Only a manage token erases; a one-click token fails here as any other invalid link (exception B).
  const link = await verifyLink(rc.config, 'manage', token);
  if (link === null) return problem(400, 'invalid-link', rc.requestId);
  const row = await q(rc.env.DB, 'SELECT email_hash FROM waitlist_entry WHERE id = :id', { id: link.entryId }).first();
  if (row === null) return json(200, { status: 'erased' });
  const done = await eraseEntry(rc.env.DB, rc.config, {
    id: link.entryId, epoch: link.epoch, req: rc.req, now: rc.now, sendBucket: await emailSendBucket(rc.config, bytes(row.email_hash)!),
  });
  return done ? json(200, { status: 'erased' }) : problem(400, 'invalid-link', rc.requestId);
}
