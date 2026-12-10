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
function javaWhitespace(code: number): boolean {
  return (
    (code >= 0x09 && code <= 0x0d) ||
    (code >= 0x1c && code <= 0x20) ||
    code === 0x1680 ||
    (code >= 0x2000 && code <= 0x2006) ||
    (code >= 0x2008 && code <= 0x200a) ||
    code === 0x2028 ||
    code === 0x2029 ||
    code === 0x205f ||
    code === 0x3000
  );
}

/**
 * `text` without the white space Java's `String.strip()` removes from its ends: one scan inward from
 * each end, so it is linear in the input whatever white space it holds. (A regular expression such
 * as `^[ws]+|[ws]+$` with the `g` flag retries the second branch from every position of an inner run
 * of white space, which is quadratic: 2.2 s for 40,000 spaces between two letters; CodeRabbit on #71.)
 * Every character of the set is in the Basic Multilingual Plane, so UTF-16 units are compared.
 */
export function javaStrip(text: string): string {
  let start = 0;
  let end = text.length;
  while (start < end && javaWhitespace(text.charCodeAt(start))) {
    start += 1;
  }
  while (end > start && javaWhitespace(text.charCodeAt(end - 1))) {
    end -= 1;
  }
  return text.slice(start, end);
}

/** The field error of a typed confirmation, keeping at most what the field takes of the typed text. */
function mismatch(raw: string): Parsed<string> {
  return {
    ok: false,
    state: {
      status: 'error',
      fieldErrors: { [CONFIRMATION_FIELD]: CONFIRMATION_MISMATCH },
      values: { [CONFIRMATION_FIELD]: raw.slice(0, CONFIRMATION_MAX_LENGTH) },
    },
  };
}

/**
 * The typed text, accepted when it is `expected` once stripped as the backend strips `confirmName`
 * ({@link javaStrip}); otherwise the field error, keeping what was typed. The accepted value is the
 * text as typed: the deactivation sends it unchanged, so the backend makes the same comparison.
 */
export function parseTypedConfirmation(formData: FormData, expected: string): Parsed<string> {
  const value = formData.get(CONFIRMATION_FIELD);
  const raw = typeof value === 'string' ? value : '';
  // The length first: a longer text is a mismatch without any further work on it.
  if (raw.length > CONFIRMATION_MAX_LENGTH) {
    return mismatch(raw);
  }
  const stripped = javaStrip(raw);
  if (stripped === '' || stripped !== expected) {
    return mismatch(raw);
  }
  return { ok: true, value: raw };
}
