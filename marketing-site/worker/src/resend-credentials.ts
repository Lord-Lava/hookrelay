// The shape of the mail provider's two credentials (Resend, MW.6) and the published test values that
// production refuses. Documentation read 2026-12-27: resend.com/docs/webhooks/verify-webhooks-requests
// and docs.svix.com/receiving/verifying-payloads/how-manual (Resend signs its events as Svix does).

/** The only address the provider's API is called at on production. */
export const RESEND_API = 'https://api.resend.com';

export const RESEND_KEY = /^re_[A-Za-z0-9_]{16,128}$/;

/** A documentation sample (`re_123…`, `re_xxx…`) or a key that names itself a test or placeholder value. */
export function isResendTestKey(value: string): boolean {
  return /^re_(?:x{3,}|123|0{3,}|test|fake|dummy|sample|example|placeholder|your|local)/i.test(value.trim());
}

/** The sample signing secrets of the documentation above, without their `whsec_` prefix. */
const DOCUMENTED_SECRETS: ReadonlySet<string> = new Set(['MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw', '5WbX5kEWLlfzsGNjH64I8lOOqUB6e8FH', 'plJ3nmyCDGBKInavdOK15jsl']);

export function isWebhookTestSecret(value: string): boolean {
  const body = value.trim().replace(/^whsec_/, '');
  return DOCUMENTED_SECRETS.has(body) || /^(?:x{3,}|test|fake|dummy|sample|example|placeholder|your)/i.test(body);
}

/** Standard base64, padding optional; null for anything else. */
export function fromBase64(text: string): Uint8Array | null {
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(text)) return null;
  try {
    return Uint8Array.from(atob(text), (character) => character.charCodeAt(0));
  } catch {
    return null;
  }
}

/** The HMAC key inside a signing secret: the base64 part after `whsec_`, 16 to 64 bytes. */
export function webhookSecretBytes(value: string): Uint8Array | null {
  if (!value.startsWith('whsec_')) return null;
  const key = fromBase64(value.slice('whsec_'.length));
  return key === null || key.length < 16 || key.length > 64 ? null : key;
}
