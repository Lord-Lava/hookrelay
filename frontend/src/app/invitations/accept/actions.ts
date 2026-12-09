'use server';

import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import type { AcceptOutcome } from '#lib/form-state.ts';
import { getBff } from '#server/bff.ts';
import { consoleCallerOf, currentRequestId, logAction, peekSession } from '#server/dal/session.ts';
import { acceptStashedInvitation } from '#server/invitations/accept.ts';
import { INVITE_COOKIE } from '#server/session/cookies.ts';

/**
 * Accepts the invitation whose token the stash keeps for this browser (FRONTEND_PLAN F.4 H.3): the
 * Next.js adapter of `acceptStashedInvitation`, which makes every decision. Success opens the
 * organization's overview.
 */
export async function acceptInvitationAction(): Promise<AcceptOutcome> {
  const bff = getBff();
  const started = bff.clock();
  const session = await peekSession();
  const attempt = await acceptStashedInvitation(bff.invitations, {
    session,
    inviteCookie: (await cookies()).get(INVITE_COOKIE)?.value,
    requestId: await currentRequestId(),
    callerOf: consoleCallerOf,
  });
  await logAction(attempt.log, attempt.status, started, session?.subject);
  if (attempt.kind === 'refused') {
    return attempt.outcome;
  }
  redirect(`/organizations/${attempt.organizationId}?joined=1`);
}
