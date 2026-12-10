/**
 * The constants of the typed confirmations of step F.7 (docs/design/dashboard.md D.11 and F.3),
 * shared by the form (client) and the Server Actions' validation (`#server/offboarding-forms.ts`).
 * Pure; safe for client components.
 */

/** The phrase the user types to delete the account (design F.3, exact). */
export const ACCOUNT_DELETION_PHRASE = 'delete my account';

/** The field error of a typed confirmation that does not match (design D.11). */
export const CONFIRMATION_MISMATCH = 'Type the text exactly as shown.';

/** The confirmation field's name in both forms. */
export const CONFIRMATION_FIELD = 'confirmation';

/**
 * The longest text the field takes: an organization name is at most 120 code points, which is at
 * most 240 UTF-16 units (the unit `maxLength` counts). Longer input is a mismatch without more work.
 */
export const CONFIRMATION_MAX_LENGTH = 240;
