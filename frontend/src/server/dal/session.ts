import 'server-only';

import { cookies, headers } from 'next/headers';
import { redirect } from 'next/navigation';
import { cache } from 'react';

import { consolePath } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { SessionEndedError } from '#server/backend/problems.ts';
import { consoleMeSchema } from '#server/backend/schemas.ts';
import type { ConsoleMe } from '#server/backend/schemas.ts';
import { getBff } from '#server/bff.ts';
import { toCurrentUser } from '#server/dal/current-user.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { normaliseRequestId } from '#server/log.ts';
import { RENDER_PATH_HEADER, REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { Session } from '#server/session/store.ts';
import { loginPath, sessionEndedPath } from '#server/session/verify.ts';
import type { RequestContext } from '#server/session/verify.ts';

/**
 * The session half of the data access layer (docs/FRONTEND_PLAN.md section 5.3 steps 3 and 5): the
 * thin Next.js adapter around SessionVerifier and the backend client. Rendering cannot change
 * cookies, so a session that ends during a render only loses its store entry here; the
 * `/auth/session-ended` route handler clears the cookie and breaks redirect loops.
 */

interface RenderContext extends RequestContext {
  readonly returnTo: string;
}

async function renderContext(): Promise<RenderContext> {
  const incoming = await headers();
  return {
    requestId: normaliseRequestId(incoming.get(REQUEST_ID_HEADER)),
    // A Server Action is a POST that carries Next.js's action header; a render is a GET.
    method: incoming.has('next-action') ? 'POST' : 'GET',
    returnTo: validateReturnTo(incoming.get(RENDER_PATH_HEADER), getBff().config.dashboardOrigin),
  };
}

async function sessionCookie(): Promise<string | undefined> {
  return (await cookies()).get(SESSION_COOKIE)?.value;
}

/**
 * The live session of this request, its access token refreshed when it expires within 30 seconds;
 * memoised per render. Without a session cookie the browser goes to sign-in; with a dead one, to
 * `/auth/session-ended`.
 */
export const verifySession = cache(async (): Promise<Session> => {
  const context = await renderContext();
  const result = await getBff().verifier.verify(await sessionCookie(), context);
  if (result.kind === 'live') {
    return result.session;
  }
  if (result.kind === 'none') {
    redirect(loginPath(context.returnTo));
  }
  redirect(sessionEndedPath(context.returnTo, result.fresh));
});

/**
 * Ends the session for a render path or a Server Action after a backend 401: deletes the store
 * entry (no cookie change) and redirects to `/auth/session-ended`, with `fresh=1` when the session
 * is less than 60 seconds old. `path` defaults to the path being rendered.
 */
export async function endSessionForRender(path?: string): Promise<never> {
  const bff = getBff();
  const context = await renderContext();
  const returnTo = path === undefined ? context.returnTo : validateReturnTo(path, bff.config.dashboardOrigin);
  const cookieValue = await sessionCookie();
  const ended = isIssuedId(cookieValue) ? bff.verifier.end(hashId(cookieValue)) : { fresh: false };
  bff.log.request({
    level: 'warn',
    requestId: context.requestId,
    route: 'render',
    method: context.method,
    outcome: 'session_ended',
    status: 401,
    durationMs: 0,
  });
  redirect(sessionEndedPath(returnTo, ended.fresh));
}

/** The signed-in user from `GET /v1/console/me`, as a display DTO; memoised per render. */
export const getCurrentUser = cache(async (): Promise<CurrentUser> => {
  const session = await verifySession();
  const bff = getBff();
  const context = await renderContext();
  const started = bff.clock();
  let result: BackendResult<ConsoleMe>;
  try {
    result = await bff.backend.call({
      method: 'GET',
      path: consolePath`/v1/console/me`,
      accessToken: session.accessToken,
      requestId: context.requestId,
      schema: consoleMeSchema,
    });
  } catch (error) {
    if (error instanceof SessionEndedError) {
      return endSessionForRender();
    }
    throw error;
  }
  if (!result.ok) {
    bff.log.request({
      level: 'warn',
      requestId: context.requestId,
      route: 'render',
      method: context.method,
      outcome: 'backend_error',
      status: result.problem.status,
      durationMs: bff.clock() - started,
      userSubject: session.subject,
    });
    throw new Error(`The console API answered ${result.problem.status}`);
  }
  return toCurrentUser(result.value);
});
