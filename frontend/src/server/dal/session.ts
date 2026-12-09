import 'server-only';

import { cookies, headers } from 'next/headers';
import { redirect } from 'next/navigation';
import { cache } from 'react';

import { getBff } from '#server/bff.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { endForRender, loadCurrentUser, verifyForRender } from '#server/dal/render.ts';
import type { Rendered, RenderRequest } from '#server/dal/render.ts';
import { normaliseRequestId } from '#server/log.ts';
import { RENDER_PATH_HEADER, REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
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
