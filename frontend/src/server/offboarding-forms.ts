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
 * The typed text, accepted when it equals `expected` after trimming both (the backend compares
 * `confirmName` exactly after trimming); otherwise the field error, keeping what was typed.
 */
export function parseTypedConfirmation(formData: FormData, expected: string): Parsed<string> {
  const value = formData.get(CONFIRMATION_FIELD);
  const raw = typeof value === 'string' ? value : '';
  if (raw.length > CONFIRMATION_MAX_LENGTH || raw.trim() === '' || raw.trim() !== expected.trim()) {
    return {
      ok: false,
      state: {
        status: 'error',
        fieldErrors: { [CONFIRMATION_FIELD]: CONFIRMATION_MISMATCH },
        values: { [CONFIRMATION_FIELD]: raw.slice(0, CONFIRMATION_MAX_LENGTH) },
      },
    };
  }
  return { ok: true, value: raw.trim() };
}
