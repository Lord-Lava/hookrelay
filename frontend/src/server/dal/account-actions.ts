import 'server-only';

import { DELETION_UNCONFIRMED_STATE } from '#lib/offboarding-form-state.ts';
import type { AccountDeletionState, SoleOwnedOrganization } from '#lib/offboarding-form-state.ts';
import { tryAgainIn } from '#lib/format.ts';
import { consolePath } from '#server/backend/client.ts';
import { isBackendError } from '#server/backend/problems.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import { consoleMeSchema } from '#server/backend/schemas.ts';
import type { Bff } from '#server/bff.ts';
import { ACCOUNT_DELETION_TIMEOUT_MS, deleteAccount } from '#server/dal/account.ts';
import type { AccountDeletion } from '#server/dal/account.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { PERMISSION_DENIED, unexpectedState } from '#server/forms.ts';
import type { ActionOutcome } from '#server/log.ts';
import { ACCOUNT_DELETION_PHRASE, parseTypedConfirmation } from '#server/offboarding-forms.ts';
import { INVITE_COOKIE, LOGIN_COOKIE, SESSION_COOKIE } from '#server/session/cookies.ts';
import type { Session } from '#server/session/store.ts';
import { brand } from '#lib/brand.ts';

/**
 * The decisions of the account deletion Server Action (docs/FRONTEND_PLAN.md F.7 H and I; design
 * E.20), without Next.js, so they are unit-tested with the real logger and backend client. The
 * action in src/app supplies the session, its console calls and its one log line, then clears the
 * cookies and redirects to the location this module chose. The ID token is read from the session
 * only to build the one end-session redirect; it is never logged or returned to the page.
 */

export interface AccountActionContext {
  readonly call: ConsoleCaller;
  readonly requestId: string;
  /** Writes the action's one log line (`logAction` of dal/session.ts): outcome and status only. */
  readonly log: (outcome: ActionOutcome, status: number) => Promise<void> | void;
  /** The deletion's deadline; dal/account.ts's {@link ACCOUNT_DELETION_TIMEOUT_MS} unless a test sets it. */
  readonly deletionTimeoutMs?: number;
}

export type AccountDeletionAttempt =
  | { readonly kind: 'refused'; readonly state: AccountDeletionState }
  | { readonly kind: 'accepted'; readonly deletion: AccountDeletion };

const LAST_OWNER = 'urn:hookrelay:problem:last-owner';

/**
 * The organizations of a 409, named from the caller's memberships (`GET /v1/console/me`); an ID
 * without a membership, or a profile that cannot be read, has no name (design E.20: no guessing).
 */
async function soleOwnedOrganizations(context: AccountActionContext, ids: readonly string[]): Promise<readonly SoleOwnedOrganization[]> {
  const names = new Map<string, string>();
  try {
    const me = await context.call({ method: 'GET', path: consolePath`/v1/console/me`, schema: consoleMeSchema });
    for (const membership of me.ok ? me.value.memberships : []) {
      names.set(membership.organizationId.toLowerCase(), membership.organizationName);
    }
  } catch (error) {
    if (!isBackendError(error)) {
      throw error;
    }
  }
  return ids.map((id) => ({ id, name: names.get(id) ?? null }));
}

/** A refused deletion's message (docs/design/dashboard.md F.5); the backend's detail is never shown. */
function refusal(problem: BackendProblem, requestId: string): AccountDeletionState {
  if (problem.status === 403) {
    return { status: 'error', message: PERMISSION_DENIED };
  }
  if (problem.status === 429) {
    return { status: 'error', message: `Too many requests. ${tryAgainIn(problem.retryAfterSeconds ?? 60)}` };
  }
  if (problem.status === 503) {
    return { status: 'error', message: `${brand.productName} is temporarily unavailable. ${tryAgainIn(problem.retryAfterSeconds ?? 5)}` };
  }
  // A 400 means the confirmation header did not arrive as the contract says: nothing changed.
  return unexpectedState(requestId);
}

/**
 * Deletes the account after the typed confirmation (design D.11): a mismatch is a field error and
 * no backend call; a 409 `last-owner` lists the organizations that need another owner first, by
 * the names of the caller's memberships, and the session stays; 204 and 202 are accepted
 * deletions, which end the session ({@link endSessionAfterDeletion}). A request that was sent but
 * timed out or lost its connection is `unconfirmed`, not refused: the backend may have committed
 * the deletion (and then answers 401 to this session), so the session ends as for a 202 and the
 * user is told that the deletion may still be completing (CodeRabbit on #71). Any answer the backend
 * gave (a problem document) stays a refusal with its message.
 */
export async function deleteAccountFromForm(context: AccountActionContext, formData: FormData): Promise<AccountDeletionAttempt> {
  const parsed = parseTypedConfirmation(formData, ACCOUNT_DELETION_PHRASE);
  if (!parsed.ok) {
    await context.log('invalid_request', 400);
    return { kind: 'refused', state: parsed.state };
  }
  const values = { confirmation: parsed.value };
  try {
    const result = await deleteAccount(context.call, context.deletionTimeoutMs ?? ACCOUNT_DELETION_TIMEOUT_MS);
    if (result.ok) {
      await context.log('ok', result.value === 'deleted' ? 204 : 202);
      return { kind: 'accepted', deletion: result.value };
    }
    await context.log('backend_error', result.problem.status);
    if (result.problem.status === 409 && result.problem.type === LAST_OWNER && result.problem.organizationIds !== undefined) {
      return {
        kind: 'refused',
        state: { status: 'error', soleOwnerOf: await soleOwnedOrganizations(context, result.problem.organizationIds), values },
      };
    }
    return { kind: 'refused', state: { ...refusal(result.problem, context.requestId), values } };
  } catch (error) {
    if (isBackendError(error) && (error.failure === 'timeout' || error.failure === 'unavailable')) {
      await context.log('backend_error', error.failure === 'timeout' ? 504 : 502);
      return { kind: 'accepted', deletion: 'unconfirmed' };
    }
    if (isBackendError(error)) {
      await context.log('backend_error', 502);
      return { kind: 'refused', state: unexpectedState(context.requestId, values) };
    }
    throw error;
  }
}

/**
 * Ends the BFF's session after an accepted deletion (F.7 H) and returns where the browser goes:
 * the session and this browser's invitation stash entry are removed from their stores (the action
 * clears the cookies), then
 *   - 204 (`deleted`): `/signed-out`, because the Keycloak user and its SSO sessions are gone;
 *   - 202 (`pending`): Keycloak's end-session endpoint with `id_token_hint`, `client_id` and
 *     `post_logout_redirect_uri=<origin>/signed-out` (RP-initiated logout), because Keycloak's SSO
 *     session may still exist and a later visit must not sign in again silently;
 *   - no answer in time (`unconfirmed`): the same, with `state=deletion-unconfirmed`, which Keycloak
 *     returns to `/signed-out` so that the page says the deletion may still be completing.
 * This is the only place outside `/auth/logout` where the ID token leaves the server: in the one
 * redirect to Keycloak.
 */
export function endSessionAfterDeletion(bff: Bff, session: Session, deletion: AccountDeletion, inviteCookie: string | undefined): string {
  bff.sessions.remove(session.idHash);
  bff.invitations.remove(inviteCookie);
  if (deletion === 'deleted') {
    return '/signed-out';
  }
  return bff.oidc.endSessionUrl(session.idToken, deletion === 'unconfirmed' ? DELETION_UNCONFIRMED_STATE : undefined).href;
}

/** The attributes the `__Host-` cookies were set with (session/cookies.ts), which a deletion repeats, and Max-Age=0. */
export const CLEARED_COOKIE = { path: '/', secure: true, httpOnly: true, sameSite: 'lax', maxAge: 0 } as const;

/** The cookies of a signed-in browser: the session, the pending login and the invitation stash entry. */
export const SIGNED_IN_COOKIES = [SESSION_COOKIE, LOGIN_COOKIE, INVITE_COOKIE] as const;

/** What the deletion needs of a cookie store (Next.js `cookies()` in the action). */
export interface CookieWriter {
  set(name: string, value: string, options: typeof CLEARED_COOKIE): unknown;
}

/**
 * Clears the signed-in cookies after an accepted deletion ({@link endSessionAfterDeletion} has
 * removed what they named): each is set empty with its own attributes and Max-Age=0, because a
 * browser deletes a `__Host-` cookie only when the attributes match.
 */
export function clearSignedInCookies(jar: CookieWriter): void {
  for (const name of SIGNED_IN_COOKIES) {
    jar.set(name, '', CLEARED_COOKIE);
  }
}
