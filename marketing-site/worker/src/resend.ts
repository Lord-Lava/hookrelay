// The mail provider's adapter (Resend's HTTPS API, MW.6; ADR-042, amendment of 2026-12-27), behind the
// MailTransport port. One POST per call, with the outbox's idempotency key; Resend keeps a key for 24
// hours, longer than the outbox tries (23 hours). It never retries, never follows a redirect, reads at
// most 16 KiB of an answer, and logs nothing: an error of the provider can quote the recipient's address,
// so its text is classified here and dropped.
//
// Open and click tracking have no switch in this request. They are settings of the sending domain, off
// by default; tools/waitlist-mail-dns.ts checks them (documentation read 2026-12-27:
// resend.com/docs/api-reference/emails/send-email, /api-reference/errors, /api-reference/rate-limit,
// /dashboard/emails/idempotency-keys, /dashboard/domains/tracking).
import type { MailTransport, OutgoingMail, SendResult } from './mail.ts';
import { DAY, HOUR, MINUTE } from './config.ts';

export const MAX_ANSWER_BYTES = 16_384;
/** Resend refuses a request without a User-Agent. */
const USER_AGENT = 'marketing-waitlist/1';

/** How long the whole outbox waits when the provider names no time. */
export const HOLD_DEFAULTS = { rate: MINUTE, monthlyQuota: 6 * HOUR, credentials: 15 * MINUTE } as const;
/** A longer Retry-After is taken as this; a mail's own end comes first, or the next call asks again. */
const RETRY_AFTER_MAX = 7 * DAY;

/** Retry-After in milliseconds from now (RFC 9110: seconds or an HTTP date), or undefined. */
export function retryAfterMs(value: string | null, now: number): number | undefined {
  if (value === null) return undefined;
  const text = value.trim();
  const delay = /^\d{1,9}$/.test(text) ? Number(text) * 1000 : /^[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT$/.test(text) ? Date.parse(text) - now : Number.NaN;
  return Number.isFinite(delay) ? Math.min(Math.max(delay, 0), RETRY_AFTER_MAX) : undefined;
}

/** The JSON object of an answer, or an empty one: unreadable, oversized and other answers tell nothing. */
async function readAnswer(response: Response): Promise<Record<string, unknown>> {
  try {
    if (response.body === null) return {};
    const reader = response.body.getReader();
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let text = '';
    let total = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > MAX_ANSWER_BYTES) {
        await reader.cancel().catch(() => undefined);
        return {};
      }
      text += decoder.decode(value, { stream: true });
    }
    const parsed: unknown = JSON.parse(text + decoder.decode());
    return typeof parsed === 'object' && parsed !== null && !Array.isArray(parsed) ? parsed as Record<string, unknown> : {};
  } catch {
    return {};
  }
}

/** The outcome of an answer. The status decides; the error's name only tells apart what shares a status. */
export function classify(status: number, answer: Record<string, unknown>, retryAfter: number | undefined, now: number): SendResult {
  if (status >= 200 && status < 300) {
    return { ok: true, messageId: typeof answer.id === 'string' && /^[A-Za-z0-9-]{1,64}$/.test(answer.id) ? answer.id : null };
  }
  const name = typeof answer.name === 'string' ? answer.name : '';
  const waiting = retryAfter === undefined ? {} : { retryAfterMs: retryAfter };
  if (status === 429) {
    // The daily quota is a UTC calendar day; the month's end is not known here, so it is asked again.
    if (name === 'daily_quota_exceeded') return { ok: false, code: 'rate_limited', reason: 'quota', retryAfterMs: Math.max(retryAfter ?? 0, DAY - (now % DAY)) };
    if (name === 'monthly_quota_exceeded') return { ok: false, code: 'rate_limited', reason: 'quota', retryAfterMs: Math.max(retryAfter ?? 0, HOLD_DEFAULTS.monthlyQuota) };
    return { ok: false, code: 'rate_limited', reason: 'rate', retryAfterMs: retryAfter ?? HOLD_DEFAULTS.rate };
  }
  // A missing, revoked, suspended or restricted key, or a sending domain that is not verified: every mail
  // would be refused, so this one is not to blame. Resend also answers a malformed key with 400.
  if (status === 401 || status === 403 || (status === 400 && typeof answer.message === 'string' && /\bapi key\b/i.test(answer.message))) {
    return { ok: false, code: 'rate_limited', reason: 'credentials', retryAfterMs: Math.max(retryAfter ?? 0, HOLD_DEFAULTS.credentials) };
  }
  // 409 for the same key with another body (the sender's address or a link key changed between two attempts):
  // Resend has taken this key's first mail in the last 24 hours and will never send the new body, so the
  // mail counts as accepted, without an id.
  if (status === 409 && name === 'invalid_idempotent_request') return { ok: true, messageId: null };
  if (status === 409) return { ok: false, code: 'provider_unavailable', ...waiting };
  if (status === 400 || status === 413 || status === 422) return { ok: false, code: 'rejected_permanent' };
  // 5xx, a redirect, or a status that says nothing about this mail: unknown, so try again later.
  return { ok: false, code: 'provider_unavailable', ...waiting };
}

export function resendTransport(settings: { apiKey: string; baseUrl: string }, fetcher: typeof fetch = fetch, now: () => number = Date.now): MailTransport {
  return {
    name: 'resend',
    async send(mail: OutgoingMail, signal: AbortSignal): Promise<SendResult> {
      let response: Response;
      try {
        response = await fetcher(`${settings.baseUrl}/emails`, {
          method: 'POST',
          redirect: 'manual',
          signal,
          headers: {
            Authorization: `Bearer ${settings.apiKey}`,
            'Content-Type': 'application/json',
            Accept: 'application/json',
            'User-Agent': USER_AGENT,
            'Idempotency-Key': mail.idempotencyKey,
          },
          body: JSON.stringify({
            from: mail.from, to: [mail.to], ...(mail.replyTo === null ? {} : { reply_to: mail.replyTo }),
            subject: mail.subject, text: mail.text, html: mail.html, headers: mail.headers,
          }),
        });
      } catch {
        return { ok: false, code: signal.aborted ? 'timeout' : 'provider_unavailable' };
      }
      const answer = await readAnswer(response);
      const at = now();
      return classify(response.status, answer, retryAfterMs(response.headers.get('Retry-After'), at), at);
    },
  };
}
