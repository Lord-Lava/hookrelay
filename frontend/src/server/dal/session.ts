import 'server-only';

import { cookies, headers } from 'next/headers';
import { redirect } from 'next/navigation';
import { cache } from 'react';

import type { IdleDeadline } from '#lib/idle-session.ts';
import { getBff } from '#server/bff.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { consoleCallerFor, endForRender, loadCurrentUser, verifyForRender } from '#server/dal/render.ts';
import type { ConsoleCaller, Rendered, RenderRequest } from '#server/dal/render.ts';
import { actionEntry, normaliseRequestId } from '#server/log.ts';
import type { ActionOutcome } from '#server/log.ts';
import { RENDER_PATH_HEADER, REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import { extendIdleDeadline, readIdleDeadline } from '#server/session/idle.ts';
import type { Session } from '#server/session/store.ts';

/**
 * The session half of the data access layer (docs/FRONTEND_PLAN.md section 5.3 steps 3 and 5):
 * the Next.js adapter of `dal/render.ts`, which makes every decision. Rendering cannot change
 * cookies, so a session that ends during a render only loses its store entry; the
 * `/auth/session-ended` route handler clears the cookie and breaks redirect loops.
 */

async function renderRequest(): Promise<RenderRequest> {
  const incoming = await headers();
  return {
    requestId: normaliseRequestId(incoming.get(REQUEST_ID_HEADER)),
    // A Server Action is a POST that carries Next.js's action header; a render is a GET.
    method: incoming.has('next-action') ? 'POST' : 'GET',
    sessionCookie: (await cookies()).get(SESSION_COOKIE)?.value,
    returnTo: validateReturnTo(incoming.get(RENDER_PATH_HEADER), getBff().config.dashboardOrigin),
  };
}

/** The value of a render, or Next.js's `redirect()` (which throws) to where the render must go instead. */
function valueOrRedirect<T>(rendered: Rendered<T>): T {
  if (rendered.kind === 'redirect') {
    redirect(rendered.location);
  }
  return rendered.value;
}

/**
 * The live session of this request, its access token refreshed when it expires within 30 seconds;
 * memoised per render. Without a session cookie the browser goes to sign-in; with a dead one, to
 * `/auth/session-ended`.
 */
export const verifySession = cache(async (): Promise<Session> => {
  return valueOrRedirect(await verifyForRender(getBff(), await renderRequest()));
});

/**
 * Ends the session for a render path or a Server Action after a backend 401: deletes the store
 * entry (no cookie change) and redirects to `/auth/session-ended`, with `fresh=1` when the session
 * is less than 60 seconds old. `path` defaults to the path being rendered.
 */
export async function endSessionForRender(path?: string): Promise<never> {
  const bff = getBff();
  const request = await renderRequest();
  const returnTo = path === undefined ? request.returnTo : validateReturnTo(path, bff.config.dashboardOrigin);
  redirect(endForRender(bff, request, returnTo).location);
}

/** The signed-in user from `GET /v1/console/me`, as a display DTO; memoised per render. */
export const getCurrentUser = cache(async (): Promise<CurrentUser> => {
  const session = await verifySession();
  return valueOrRedirect(await loadCurrentUser(getBff(), await renderRequest(), session));
});

/** The verified session's console calls for this render or Server Action; a 401 ends the session. */
export async function consoleCaller(): Promise<ConsoleCaller> {
  const session = await verifySession();
  return consoleCallerFor(getBff(), await renderRequest(), session, (rendered) => redirect(rendered.location));
}

/** The request's ID (the proxy's `x-request-id`), shown on error pages and sent to the backend. */
export async function currentRequestId(): Promise<string> {
  return (await renderRequest()).requestId;
}

/** The validated path and query being rendered (or that a Server Action was posted to). */
export async function currentPath(): Promise<string> {
  return (await renderRequest()).returnTo;
}

const ORGANIZATION_PATH = /^\/organizations\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?]|$)/i;

/**
 * The organization of the page a Server Action was posted to: the UUID segment of its path, never
 * a form field, a cookie or browser storage (FRONTEND_PLAN F.4 H.1 and I). Null when the path has
 * none. The backend still authorizes it through the caller's membership.
 */
export async function organizationIdFromPath(): Promise<string | null> {
  const match = ORGANIZATION_PATH.exec(await currentPath());
  return match?.[1]?.toLowerCase() ?? null;
}

/**
 * The live session of a public page without any redirect: null when there is no cookie or the
 * session has ended (the invitation accept page shows the sign-in step instead).
 */
export async function peekSession(): Promise<Session | null> {
  const request = await renderRequest();
  const verified = await getBff().verifier.verify(request.sessionCookie, request);
  return verified.kind === 'live' ? verified.session : null;
}

/** The console calls of a session that {@link peekSession} found. */
export async function consoleCallerOf(session: Session): Promise<ConsoleCaller> {
  return consoleCallerFor(getBff(), await renderRequest(), session, (rendered) => redirect(rendered.location));
}

/** One log line per Server Action (F.2 H.10): the outcome and status, never the form data. */
export async function logAction(outcome: ActionOutcome, status: number, started: number, userSubject?: string): Promise<void> {
  const bff = getBff();
  bff.log.request(actionEntry(outcome, status, await currentRequestId(), bff.clock() - started, userSubject));
}

/**
 * The remaining time of this request's session without touching it or refreshing a token (F.9 H):
 * the dashboard layout's first value for `IdleWarning` and the answer of `getIdleDeadline()`.
 */
export async function peekIdleDeadline(): Promise<IdleDeadline> {
  return readIdleDeadline(getBff().sessions, (await renderRequest()).sessionCookie);
}

/** `extendSession()`'s core: verify, touch without the throttle, answer the remaining time (F.9 H). */
export async function extendIdleSession(): Promise<{ readonly deadline: IdleDeadline; readonly subject: string | undefined }> {
  const bff = getBff();
  const request = await renderRequest();
  return extendIdleDeadline(bff.verifier, bff.sessions, request.sessionCookie, request);
}
