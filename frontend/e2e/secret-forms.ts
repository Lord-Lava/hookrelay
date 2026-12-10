/**
 * The forms a secret can take on the wire (F.6 tests review T1): as written, percent-encoded as in a
 * URL or a `Location` or `Set-Cookie` header (upper- and lower-case hex), and form-encoded
 * (`application/x-www-form-urlencoded`, which also writes a space as `+`). A `whsec_` signing secret
 * ends in `=` and may hold `+` and `/`, so matching only the exact text would miss an encoded leak.
 * Pure, so the unit tests check it (`test/secret-forms.test.ts`).
 */
export function secretForms(secret: string): readonly string[] {
  const percent = encodeURIComponent(secret);
  const lowerHex = percent.replace(/%[0-9A-F]{2}/g, (escape) => escape.toLowerCase());
  const form = new URLSearchParams({ s: secret }).toString().slice('s='.length);
  return [...new Set([secret, percent, lowerHex, form, form.replace(/%[0-9A-F]{2}/g, (escape) => escape.toLowerCase())])];
}

/** Whether `text` holds the secret in any of its {@link secretForms}. */
export function holdsSecret(text: string, secret: string): boolean {
  return secretForms(secret).some((form) => text.includes(form));
}

/**
 * A URL as a failure message or a network-log entry may name it: origin and path only. A query or
 * fragment can hold a token (an end-session request's `id_token_hint`, a callback's `code`, an
 * invitation link's token), so it is replaced by `?…` (F.7 tests review T9). An unparsable URL is
 * not shown at all.
 */
export function redactedUrl(url: string): string {
  if (!URL.canParse(url)) {
    return '[a URL that does not parse]';
  }
  const parsed = new URL(url);
  return `${parsed.origin}${parsed.pathname}${parsed.search === '' && parsed.hash === '' ? '' : '?…'}`;
}
