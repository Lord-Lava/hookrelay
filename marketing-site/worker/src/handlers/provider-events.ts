// POST /api/v1/provider-events (plan 11.4, SEC-20; ADR-042, amendment of 2026-12-27): the mail
// provider's signed notices of hard bounces, spam complaints and suppressed sends. A push fits the free
// plan better than a poll: it costs a request only when something happened, it needs no API key that can
// read mail, and Resend repeats an event for about 27 hours until it gets a 2xx.
//
// Exempt from the Origin check, because the provider's server sends it; the signature authenticates it
// instead, and nothing in the body is read before the signature holds. Resend signs as Svix does:
// HMAC-SHA256 over `<svix-id>.<svix-timestamp>.<raw body>` (documentation read 2026-12-27:
// resend.com/docs/webhooks/verify-webhooks-requests, docs.svix.com/receiving/verifying-payloads/how-manual).
//
// Idempotent without a store of event ids: a suppression that exists is left as it is, so a repeated
// event changes nothing. An address in the body becomes its keyed hash and is never stored or logged.
import type { RequestContext } from '../app.ts';
import { MINUTE } from '../config.ts';
import { buf, concat, utf8 } from '../crypto.ts';
import { decodeUtf8, HttpError, json, parseStrictJson, type JsonValue } from '../http.ts';
import { SENDER_ADDRESS } from '../mail.ts';
import { suppressAddress } from '../ops.ts';
import { fromBase64 } from '../resend-credentials.ts';
import { normaliseEmail } from '../validate.ts';

/** An event repeats the whole subject and the receiving server's answer, so it needs more than the 4 KiB of the other routes. */
export const MAX_EVENT_BYTES = 65_536;
/** The oldest and the newest timestamp accepted, as Svix's own libraries do: a copied request is useless after it. */
export const TOLERANCE_MS = 5 * MINUTE;
const MAX_SIGNATURES = 10;

/** Whether one of the `v1` signatures is the provider's for exactly these bytes, at about this time. */
export async function isSigned(key: CryptoKey, headers: Headers, body: Uint8Array, now: number): Promise<boolean> {
  const id = headers.get('svix-id') ?? '';
  const timestamp = headers.get('svix-timestamp') ?? '';
  const signatures = headers.get('svix-signature') ?? '';
  if (!/^[A-Za-z0-9_-]{1,128}$/.test(id) || !/^[1-9]\d{0,11}$/.test(timestamp) || signatures.length > 2048) return false;
  if (Math.abs(now - Number(timestamp) * 1000) > TOLERANCE_MS) return false;
  const signed = buf(concat(utf8(`${id}.${timestamp}.`), body));
  for (const entry of signatures.split(' ').slice(0, MAX_SIGNATURES)) {
    const mac = entry.startsWith('v1,') ? fromBase64(entry.slice(3)) : null;
    // crypto.subtle.verify compares in constant time.
    if (mac !== null && mac.length === 32 && (await crypto.subtle.verify('HMAC', key, buf(mac), signed))) return true;
  }
  return false;
}

type Fields = Record<string, JsonValue>;
const object = (value: JsonValue | undefined): Fields => (typeof value === 'object' && value !== null && !Array.isArray(value) ? value : {});

/**
 * The addresses that an event says must get no more mail: a permanent bounce, a complaint, or a send the
 * provider skipped because the address is on its own suppression list. A soft or undetermined bounce is
 * not one. The provider's account may send other mail too, so only an event of this sender's mail counts.
 */
export function addressesToSuppress(event: JsonValue): string[] {
  const { type, data } = object(event);
  const mail = object(data);
  const hard = type === 'email.complained' || type === 'email.suppressed' || (type === 'email.bounced' && object(mail.bounce).type === 'Permanent');
  if (!hard || typeof mail.from !== 'string' || !Array.isArray(mail.to)) return [];
  const from = (/<([^<>]*)>\s*$/.exec(mail.from)?.[1] ?? mail.from).trim().toLowerCase();
  if (from !== SENDER_ADDRESS) return [];
  return mail.to.slice(0, 50).flatMap((to) => {
    const normalised = typeof to === 'string' ? normaliseEmail(to) : { ok: false as const };
    return normalised.ok ? [normalised.address] : [];
  });
}

export async function providerEvents(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const key = rc.config.providerEventsKey;
  // Without a provider (the preview and local Workers) the route does not exist.
  if (key === null) throw new HttpError(404, 'not-found');
  if (!(await isSigned(key, rc.request.headers, body, rc.now))) throw new HttpError(401, 'invalid-signature');
  // By address, not by message id: the event of a mail whose answer was lost has no id here.
  for (const address of addressesToSuppress(parseStrictJson(decodeUtf8(body), 8))) await suppressAddress(rc.env.DB, rc.config, address, rc.now);
  return json(200, { status: 'received' });
}
