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

/** The answer of "Stay signed in" and the subject for its log line. */
export interface IdleExtension {
  readonly deadline: IdleDeadline;
  readonly subject: string | undefined;
}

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
 * after it the session has already ended, and before it the answer is capped by it. A session
 * whose expired access token Keycloak cannot refresh (`unavailable`) is kept by the BFF and is
 * touched as well: it is still the user's session once Keycloak answers again.
 */
export async function extendIdleDeadline(
  verifier: SessionVerifier,
  store: SessionStore,
  cookieValue: string | undefined,
  context: RequestContext,
): Promise<IdleExtension> {
  const verified = await verifier.verify(cookieValue, context);
  if (verified.kind === 'live') {
    return touched(store, verified.session.idHash, verified.session.subject);
  }
  if (verified.kind === 'unavailable' && isIssuedId(cookieValue)) {
    const idHash = hashId(cookieValue);
    return touched(store, idHash, store.get(idHash)?.subject);
  }
  return { deadline: ENDED, subject: undefined };
}

/** Touches the session without the throttle and reads its new remaining time. */
function touched(store: SessionStore, idHash: string, subject: string | undefined): IdleExtension {
  const deadline = store.touch(idHash) ? toIdleDeadline(store.peekDeadline(idHash)) : ENDED;
  return { deadline, subject };
}
