import 'server-only';

import { CONFIRMATION_FIELD, CONFIRMATION_MAX_LENGTH, CONFIRMATION_MISMATCH } from '#lib/typed-confirmation.ts';
import type { Parsed } from '#server/forms.ts';

export { ACCOUNT_DELETION_PHRASE, CONFIRMATION_FIELD, CONFIRMATION_MAX_LENGTH, CONFIRMATION_MISMATCH } from '#lib/typed-confirmation.ts';

/**
 * The typed confirmations of the two destructive actions of step F.7 (docs/design/dashboard.md D.11
 * and F.3): the account deletion phrase and the organization's name. The Server Action checks the
 * typed text before any call, and the backend checks again (`X-Confirm-Delete`, `confirmName`).
 * Pure, so it is unit-tested.
 */

/**
 * The characters Java's `String.strip()` removes from both ends, which the backend applies to
 * `confirmName` before it compares it with the stored name exactly: `Character.isWhitespace`, that is
 * the controls U+0009..U+000D and U+001C..U+001F, the Unicode space separators except the no-break
 * ones (U+00A0, U+2007, U+202F), and the line and paragraph separators. JavaScript's `trim()` also
 * removes the no-break spaces and U+FEFF and keeps U+001C..U+001F, so a check with it could accept
 * what the backend refuses, or refuse a name the backend would take (F.7 security review S1).
 */
const JAVA_WHITESPACE = '\\t-\\r\\x1C-\\x20\\u1680\\u2000-\\u2006\\u2008-\\u200A\\u2028\\u2029\\u205F\\u3000';
const EDGE_WHITESPACE = new RegExp(`^[${JAVA_WHITESPACE}]+|[${JAVA_WHITESPACE}]+$`, 'g');

/** `text` without the white space Java's `String.strip()` removes from its ends. */
export function javaStrip(text: string): string {
  return text.replace(EDGE_WHITESPACE, '');
}

/**
 * The typed text, accepted when it is `expected` once stripped as the backend strips `confirmName`
 * ({@link javaStrip}); otherwise the field error, keeping what was typed. The accepted value is the
 * text as typed: the deactivation sends it unchanged, so the backend makes the same comparison.
 */
export function parseTypedConfirmation(formData: FormData, expected: string): Parsed<string> {
  const value = formData.get(CONFIRMATION_FIELD);
  const raw = typeof value === 'string' ? value : '';
  const stripped = javaStrip(raw);
  if (raw.length > CONFIRMATION_MAX_LENGTH || stripped === '' || stripped !== expected) {
    return {
      ok: false,
      state: {
        status: 'error',
        fieldErrors: { [CONFIRMATION_FIELD]: CONFIRMATION_MISMATCH },
        values: { [CONFIRMATION_FIELD]: raw.slice(0, CONFIRMATION_MAX_LENGTH) },
      },
    };
  }
  return { ok: true, value: raw };
}
