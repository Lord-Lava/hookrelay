'use server';

import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import type { AccountDeletionState } from '#lib/offboarding-form-state.ts';
import { getBff } from '#server/bff.ts';
import { clearSignedInCookies, deleteAccountFromForm, endSessionAfterDeletion } from '#server/dal/account-actions.ts';
import { actionContext } from '#server/dal/pages.ts';
import { logAction } from '#server/dal/session.ts';
import { INVITE_COOKIE } from '#server/session/cookies.ts';

/**
 * Deletes the signed-in user's account (docs/FRONTEND_PLAN.md F.7 H; design E.20): the Next.js
 * adapter of `deleteAccountFromForm` and `endSessionAfterDeletion` (dal/account-actions.ts), which
 * make every decision. A refused deletion returns the form's state; an accepted one deletes the BFF
 * session, clears the session, login and invitation cookies, and redirects to `/signed-out` (204)
 * or to Keycloak's end-session endpoint (202), so a pending deletion ends the SSO session too.
 */
export async function deleteAccountAction(_previous: AccountDeletionState, formData: FormData): Promise<AccountDeletionState> {
  const context = await actionContext();
  const attempt = await deleteAccountFromForm(
    {
      call: context.call,
      requestId: context.requestId,
      log: (outcome, status) => logAction(outcome, status, context.started, context.session.subject),
    },
    formData,
  );
  if (attempt.kind === 'refused') {
    return attempt.state;
  }
  const jar = await cookies();
  const location = endSessionAfterDeletion(getBff(), context.session, attempt.deletion, jar.get(INVITE_COOKIE)?.value);
  clearSignedInCookies(jar);
  redirect(location);
}
