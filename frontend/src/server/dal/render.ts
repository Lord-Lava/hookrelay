import 'server-only';

import { consolePath } from '#server/backend/client.ts';
import type { BackendCall, BackendResult } from '#server/backend/client.ts';
import { isSessionEndedError } from '#server/backend/problems.ts';
import { consoleMeSchema } from '#server/backend/schemas.ts';
import type { Bff } from '#server/bff.ts';
import { toCurrentUser } from '#server/dal/current-user.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { Session } from '#server/session/store.ts';
import { loginPath, sessionEndedPath } from '#server/session/verify.ts';
import type { RequestContext } from '#server/session/verify.ts';

/**
 * The decisions of the session DAL without Next.js (docs/FRONTEND_PLAN.md section 5.3 steps 3 and
 * 5, F.2 H.5, H.7 and H.9), so they are unit-tested: `dal/session.ts` only reads the request from
 * `headers()` and `cookies()` and turns a {@link RenderRedirect} into Next.js's `redirect()`.
 */

/** The request that a render or a Server Action serves. */
export interface RenderRequest extends RequestContext {
  /** The value of the `__Host-hr_session` cookie, if the browser sent one. */
  readonly sessionCookie: string | undefined;
  /** The validated path and query being rendered: where sign-in and the session end return to. */
  readonly returnTo: string;
}

/** The render cannot go on; the DAL redirects the browser to this same-origin path. */
export interface RenderRedirect {
  readonly kind: 'redirect';
  readonly location: string;
}

export type Rendered<T> = { readonly kind: 'ok'; readonly value: T } | RenderRedirect;

/** A console call without the parts that the render supplies (access token and request ID). */
export type ConsoleCall<T> = Omit<BackendCall<T>, 'accessToken' | 'requestId'>;

/**
 * `verifySession`: the live session, its access token refreshed when it expires within 30
 * seconds; without a session cookie, sign-in; with a dead one, `/auth/session-ended`.
 */
export async function verifyForRender(bff: Bff, request: RenderRequest): Promise<Rendered<Session>> {
  const verified = await bff.verifier.verify(request.sessionCookie, request);
  if (verified.kind === 'live') {
    return { kind: 'ok', value: verified.session };
  }
  const location =
    verified.kind === 'none' ? loginPath(request.returnTo) : sessionEndedPath(request.returnTo, verified.fresh);
  return { kind: 'redirect', location };
}

/**
 * `endSessionForRender` after a console 401: deletes the store entry (rendering cannot change
 * cookies) and sends the browser to `/auth/session-ended`, with `fresh=1` when the session was
 * less than 60 seconds old, where the route handler clears the cookie and breaks redirect loops.
 */
export function endForRender(bff: Bff, request: RenderRequest, returnTo = request.returnTo): RenderRedirect {
  const ended = isIssuedId(request.sessionCookie) ? bff.verifier.end(hashId(request.sessionCookie)) : { fresh: false };
  bff.log.request({
    level: 'warn',
    requestId: request.requestId,
    route: 'render',
    method: request.method,
    outcome: 'session_ended',
    status: 401,
    durationMs: 0,
  });
  return { kind: 'redirect', location: sessionEndedPath(returnTo, ended.fresh) };
}

/**
 * A console call with the session's access token and the request's ID (H.7). The console's 401
 * ends the session ({@link endForRender}); a problem answer is the caller's result; every other
 * failure (a `BackendError`, for example) propagates to the error page.
 */
export async function callConsole<T>(
  bff: Bff,
  request: RenderRequest,
  session: Session,
  call: ConsoleCall<T>,
): Promise<Rendered<BackendResult<T>>> {
  try {
    const result = await bff.backend.call({ ...call, accessToken: session.accessToken, requestId: request.requestId });
    return { kind: 'ok', value: result };
  } catch (error) {
    if (isSessionEndedError(error)) {
      return endForRender(bff, request);
    }
    throw error;
  }
}

/** `getCurrentUser`: `GET /v1/console/me` as the display DTO; a problem answer is an error. */
export async function loadCurrentUser(bff: Bff, request: RenderRequest, session: Session): Promise<Rendered<CurrentUser>> {
  const started = bff.clock();
  const me = await callConsole(bff, request, session, {
    method: 'GET',
    path: consolePath`/v1/console/me`,
    schema: consoleMeSchema,
  });
  if (me.kind === 'redirect') {
    return me;
  }
  if (!me.value.ok) {
    bff.log.request({
      level: 'warn',
      requestId: request.requestId,
      route: 'render',
      method: request.method,
      outcome: 'backend_error',
      status: me.value.problem.status,
      durationMs: bff.clock() - started,
      userSubject: session.subject,
    });
    throw new Error(`The console API answered ${me.value.problem.status}`);
  }
  return { kind: 'ok', value: toCurrentUser(me.value.value) };
}
