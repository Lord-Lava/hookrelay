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
