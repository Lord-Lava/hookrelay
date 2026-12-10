import 'server-only';

import type { IdleDeadline } from '#lib/idle-session.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { SessionDeadline, SessionStore } from '#server/session/store.ts';
import type { RequestContext, SessionVerifier } from '#server/session/verify.ts';

/**
 * The server half of the idle warning (docs/FRONTEND_PLAN.md F.9 H): the decisions of the
 * `getIdleDeadline()` and `extendSession()` Server Actions and of the dashboard layout's first
 * value, without Next.js (testability rule). Every answer is a duration the server computed with
 * its own clock, `min(lastSeenAt + idle, createdAt + absolute) − now`, never an instant.
 */

const ENDED: IdleDeadline = { session: 'ended' };

function toIdleDeadline(deadline: SessionDeadline | null): IdleDeadline {
  return deadline === null ? ENDED : { session: 'live', remainingMs: deadline.remainingMs, limit: deadline.limit };
}

/**
 * The remaining time of the session the cookie names, read with the store's `peekDeadline`: no
 * `lastSeenAt` update, no token refresh, no change of the store's order (F.2 H.4), so asking never
 * keeps a session alive. A missing or malformed cookie is an ended session.
 */
export function readIdleDeadline(store: SessionStore, cookieValue: string | undefined): IdleDeadline {
  return isIssuedId(cookieValue) ? toIdleDeadline(store.peekDeadline(hashId(cookieValue))) : ENDED;
}

/**
 * "Stay signed in": verifies the session as every request does (refreshing a token that is due),
 * then touches it without the 60-second throttle and answers the new remaining time. `touch`
 * rewrites `lastSeenAt` only, so the absolute deadline (`createdAt + absolute`) never moves: at or
 * after it the session has already ended, and before it the answer is capped by it.
 */
export async function extendIdleDeadline(
  verifier: SessionVerifier,
  store: SessionStore,
  cookieValue: string | undefined,
  context: RequestContext,
): Promise<{ readonly deadline: IdleDeadline; readonly subject: string | undefined }> {
  const verified = await verifier.verify(cookieValue, context);
  if (verified.kind !== 'live') {
    return { deadline: ENDED, subject: undefined };
  }
  const { idHash, subject } = verified.session;
  const deadline = store.touch(idHash) ? toIdleDeadline(store.peekDeadline(idHash)) : ENDED;
  return { deadline, subject };
}
