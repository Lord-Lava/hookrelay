'use server';

import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import type { AcceptOutcome } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { getBff } from '#server/bff.ts';
import { acceptInvitation } from '#server/dal/invitations.ts';
import { consoleCallerOf, currentRequestId, logAction, peekSession } from '#server/dal/session.ts';
import { INVITE_COOKIE } from '#server/session/cookies.ts';

const PROBLEM = 'urn:hookrelay:problem:';

/**
 * Accepts the invitation whose token the stash keeps for this browser (FRONTEND_PLAN F.4 H.3). The
 * stash entry is deleted when acceptance is attempted, whatever the answer; the token goes to the
 * backend in the JSON body only. Success opens the organization's overview.
 */
export async function acceptInvitationAction(): Promise<AcceptOutcome> {
  const bff = getBff();
  const started = bff.clock();
  const session = await peekSession();
  if (session === null) {
    await logAction('invalid_request', 401, started);
    return { kind: 'signed-out' };
  }
  // The cookie stays until it expires or the user signs out: it names no entry any more, so a later
  // visit says that the link expired in this browser.
  const token = bff.invitations.take((await cookies()).get(INVITE_COOKIE)?.value);
  if (token === null) {
    await logAction('invalid_request', 400, started, session.subject);
    return { kind: 'no-token' };
  }
  let organizationId: string;
  try {
    const result = await acceptInvitation(await consoleCallerOf(session), token);
    if (!result.ok) {
      const { problem } = result;
      await logAction('backend_error', problem.status, started, session.subject);
      if (problem.type === `${PROBLEM}invitation-email-mismatch`) {
        return { kind: 'email-mismatch' };
      }
      if (problem.type === `${PROBLEM}email-not-verified`) {
        return { kind: 'email-not-verified' };
      }
      if (problem.type === `${PROBLEM}already-member`) {
        return { kind: 'already-member' };
      }
      if (problem.type === `${PROBLEM}organization-limit-reached`) {
        return { kind: 'limit' };
      }
      if (problem.status === 404) {
        return { kind: 'invalid' };
      }
      if (problem.status === 429) {
        return { kind: 'rate-limited', retryAfterSeconds: problem.retryAfterSeconds ?? 60 };
      }
      return { kind: 'error', requestId: await currentRequestId() };
    }
    organizationId = result.value.organizationId;
  } catch (error) {
    if (isBackendError(error)) {
      await logAction('backend_error', 502, started, session.subject);
      return { kind: 'error', requestId: await currentRequestId() };
    }
    throw error;
  }
  await logAction('ok', 200, started, session.subject);
  redirect(`/organizations/${organizationId}?joined=1`);
}
