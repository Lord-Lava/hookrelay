import 'server-only';

import type { AcceptOutcome } from '#lib/form-state.ts';
import { isBackendError } from '#server/backend/problems.ts';
import { acceptInvitation } from '#server/dal/invitations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import type { InvitationStash } from '#server/invitations/stash.ts';
import type { Session } from '#server/session/store.ts';

const PROBLEM = 'urn:hookrelay:problem:';

/** What the accept action needs from its request; `invitations/accept/actions.ts` reads it from Next.js. */
export interface AcceptRequest {
  readonly session: Session | null;
  /** The value of the browser's `__Host-hr_invite` cookie, if any. */
  readonly inviteCookie: string | undefined;
  readonly requestId: string;
  readonly callerOf: (session: Session) => Promise<ConsoleCaller>;
}

/** The attempt's result: the organization joined, or the outcome the page shows; with the log line's fields. */
export type AcceptAttempt =
  | { readonly kind: 'joined'; readonly organizationId: string; readonly log: 'ok'; readonly status: 200 }
  | {
      readonly kind: 'refused';
      readonly outcome: AcceptOutcome;
      readonly log: 'backend_error' | 'invalid_request';
      readonly status: number;
    };

function refused(outcome: AcceptOutcome, log: 'backend_error' | 'invalid_request', status: number): AcceptAttempt {
  return { kind: 'refused', outcome, log, status };
}

function outcomeOf(type: string, status: number, retryAfterSeconds: number | undefined, requestId: string): AcceptOutcome {
  if (type === `${PROBLEM}invitation-email-mismatch`) {
    return { kind: 'email-mismatch' };
  }
  if (type === `${PROBLEM}email-not-verified`) {
    return { kind: 'email-not-verified' };
  }
  if (type === `${PROBLEM}already-member`) {
    return { kind: 'already-member' };
  }
  if (type === `${PROBLEM}organization-limit-reached`) {
    return { kind: 'limit' };
  }
  if (status === 404) {
    return { kind: 'invalid' };
  }
  if (status === 429) {
    return { kind: 'rate-limited', retryAfterSeconds: retryAfterSeconds ?? 60 };
  }
  return { kind: 'error', requestId };
}

/**
 * Accepts the invitation whose token the stash keeps for this browser (FRONTEND_PLAN F.4 H.3). The
 * stash entry is taken (read and deleted) before the backend is called, so it is gone whatever the
 * answer: success, a problem, or an unreachable backend. The token goes to the backend in the JSON
 * body only. The browser's cookie stays until it expires or the user signs out: it names no entry
 * any more, so a later visit says that the link expired in this browser.
 */
export async function acceptStashedInvitation(
  invitations: Pick<InvitationStash, 'take'>,
  request: AcceptRequest,
): Promise<AcceptAttempt> {
  const { session } = request;
  if (session === null) {
    return refused({ kind: 'signed-out' }, 'invalid_request', 401);
  }
  const token = invitations.take(request.inviteCookie);
  if (token === null) {
    return refused({ kind: 'no-token' }, 'invalid_request', 400);
  }
  try {
    const result = await acceptInvitation(await request.callerOf(session), token);
    if (!result.ok) {
      const { problem } = result;
      return refused(outcomeOf(problem.type, problem.status, problem.retryAfterSeconds, request.requestId), 'backend_error', problem.status);
    }
    return { kind: 'joined', organizationId: result.value.organizationId, log: 'ok', status: 200 };
  } catch (error) {
    if (isBackendError(error)) {
      return refused({ kind: 'error', requestId: request.requestId }, 'backend_error', 502);
    }
    throw error;
  }
}
