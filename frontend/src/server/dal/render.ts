import 'server-only';

import { consolePath } from '#server/backend/client.ts';
import type { BackendCall, BackendResult } from '#server/backend/client.ts';
import { isSessionEndedError } from '#server/backend/problems.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import { consoleMeSchema } from '#server/backend/schemas.ts';
import type { Bff } from '#server/bff.ts';
import { toCurrentUser } from '#server/dal/current-user.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { Session } from '#server/session/store.ts';
import { loginPath, sessionEndedPath, signInUnavailablePath } from '#server/session/verify.ts';
import type { RequestContext, VerifyResult } from '#server/session/verify.ts';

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

/** Where a render goes when the session is not live (`verified.kind` is not `live`). */
function notLiveLocation(verified: Exclude<VerifyResult, { readonly kind: 'live' }>, returnTo: string): string {
  switch (verified.kind) {
    case 'none':
      return loginPath(returnTo);
    case 'ended':
      return sessionEndedPath(returnTo, verified.fresh);
    case 'unavailable':
      return signInUnavailablePath(returnTo);
  }
}

/**
 * `verifySession`: the live session, its access token refreshed when it expires within 30
 * seconds; without a session cookie, sign-in; with a dead one, `/auth/session-ended`; with an
 * expired access token that Keycloak cannot refresh, `/auth/sign-in-unavailable` (the session is
 * kept, so the page renders again once Keycloak answers; game day S-A1).
 */
export async function verifyForRender(bff: Bff, request: RenderRequest): Promise<Rendered<Session>> {
  const verified = await bff.verifier.verify(request.sessionCookie, request);
  if (verified.kind === 'live') {
    return { kind: 'ok', value: verified.session };
  }
  return { kind: 'redirect', location: notLiveLocation(verified, request.returnTo) };
}

/**
 * `peekSession` of a public page: the live session, or null without any redirect, also when Keycloak
 * cannot refresh an expired access token. The invitation page then shows its sign-in step, whose
 * script still removes the invitation token from the address bar and stashes it; a redirect would
 * keep the token in the URL's fragment on the target page (review of the S-A1 fix).
 */
export async function peekForRender(bff: Bff, request: RenderRequest): Promise<Session | null> {
  const verified = await bff.verifier.verify(request.sessionCookie, request);
  return verified.kind === 'live' ? verified.session : null;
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

/** A console call bound to the request's session: the DAL modules take one, so they are unit-tested. */
export type ConsoleCaller = <T>(call: ConsoleCall<T>) => Promise<BackendResult<T>>;

/** The session's console calls for one render or Server Action; a 401 becomes a {@link RenderRedirect}. */
export function consoleCallerFor(
  bff: Bff,
  request: RenderRequest,
  session: Session,
  onRedirect: (redirect: RenderRedirect) => never,
): ConsoleCaller {
  return async <T>(call: ConsoleCall<T>): Promise<BackendResult<T>> => {
    const result = await callConsole(bff, request, session, call);
    if (result.kind === 'redirect') {
      return onRedirect(result);
    }
    return result.value;
  };
}

/**
 * Paths an unverified user may open (docs/FRONTEND_PLAN.md F.4 H.1 with decision Q-D4 of
 * docs/design/dashboard.md): `/verify-email` itself and `/account`, where A.7 lets an unverified
 * user delete the account (`DELETE /v1/console/me` is `@AllowUnverifiedEmail`; the page is step F.7).
 */
export const UNVERIFIED_ALLOWED_PATHS: ReadonlySet<string> = new Set(['/verify-email', '/account']);

/** `/verify-email` for an unverified user on any other dashboard path, else `null`. */
export function emailVerificationRedirect(path: string, emailVerified: boolean): string | null {
  if (emailVerified) {
    return null;
  }
  const pathname = path.split('?')[0] ?? path;
  return UNVERIFIED_ALLOWED_PATHS.has(pathname) ? null : '/verify-email';
}

/** How a page shows a console problem (docs/design/dashboard.md sections D.19 and F.5). */
export type PageProblem =
  | { readonly kind: 'not-found' }
  | { readonly kind: 'verify-email' }
  | { readonly kind: 'forbidden' }
  | { readonly kind: 'invalid-cursor' }
  | { readonly kind: 'rate-limited'; readonly retryAfterSeconds: number | undefined }
  | { readonly kind: 'unavailable'; readonly retryAfterSeconds: number | undefined }
  | { readonly kind: 'error' };

export const EMAIL_NOT_VERIFIED = 'urn:hookrelay:problem:email-not-verified';

/**
 * A console problem as a page decision: 404 is "not found" without a hint (another organization's
 * ID included), an unverified email goes to `/verify-email`, any other 403 is the permission page,
 * an invalid cursor offers the first page, 429 and 503 name the wait, everything else is the
 * unexpected-error page with the request ID.
 */
export function pageProblem(problem: BackendProblem): PageProblem {
  if (problem.status === 404) {
    return { kind: 'not-found' };
  }
  if (problem.status === 403) {
    return problem.type === EMAIL_NOT_VERIFIED ? { kind: 'verify-email' } : { kind: 'forbidden' };
  }
  if (problem.status === 400 && problem.detail === 'Invalid cursor') {
    return { kind: 'invalid-cursor' };
  }
  if (problem.status === 429) {
    return { kind: 'rate-limited', retryAfterSeconds: problem.retryAfterSeconds };
  }
  if (problem.status === 503) {
    return { kind: 'unavailable', retryAfterSeconds: problem.retryAfterSeconds };
  }
  return { kind: 'error' };
}
