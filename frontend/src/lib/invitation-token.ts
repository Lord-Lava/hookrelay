/**
 * The invitation token of docs/AUTH_PLAN.md A.4 (`hri_` and 43 base64url characters: 256 random
 * bits). Shared by the accept page in the browser, the stash route and the DAL, which all refuse
 * anything else before it is stored or sent.
 */
export const INVITATION_TOKEN = /^hri_[A-Za-z0-9_-]{43}$/;

export function isInvitationToken(value: unknown): value is string {
  return typeof value === 'string' && INVITATION_TOKEN.test(value);
}
