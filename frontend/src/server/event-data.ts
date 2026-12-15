import 'server-only';

import { isUuid } from '#lib/delivery-filters.ts';
import { isBackendError, isSessionEndedError } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import { getEvent } from '#server/dal/events.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { normaliseRequestId } from '#server/log.ts';
import type { Outcome } from '#server/log.ts';
import { REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { readCookie, SESSION_COOKIE } from '#server/session/cookies.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import { REFRESH_RETRY_AFTER_MS } from '#server/session/verify.ts';
import { brand } from '#lib/brand.ts';

/**
 * `GET /projects/{projectId}/events/{eventId}/data` (docs/FRONTEND_PLAN.md F.6 H.2 and H.3): the
 * whole text of an event's data for "Show all", and with `?download=1` as the "Download JSON" file.
 * The event page sends a browser at most the first 64 KiB, so a large payload never rides in the
 * page; this route reads the event again through the event DAL with the session's access token, so
 * the backend authorizes it exactly like the page (another project's event, or one of a project the
 * user is not a member of, is 404). The text is the page's: indented within 4 MiB, compact beyond.
 *
 * The rules of the rest of the BFF apply: a GET, so the proxy's Origin check (unsafe methods only)
 * does not run and the session cookie (`SameSite=Lax`) is the credential; without a live session the
 * answer is 401, never a sign-in redirect, because the page fetches it; a console 401 ends the
 * session; an expired access token that Keycloak cannot refresh is 503 with `Retry-After` and keeps
 * the session. Every answer is `no-store` and `nosniff`; errors are fixed sentences.
 */

export const EVENT_DATA_ROUTE = '/projects/[projectId]/events/[eventId]/data';

export interface EventDataParams {
  readonly projectId: string;
  readonly eventId: string;
}

/** The path of an event's data route; `download` asks for the attachment. */
export function eventDataPath(projectId: string, eventId: string, download = false): string {
  const path = `/projects/${projectId}/events/${eventId}/data`;
  return download ? `${path}?download=1` : path;
}

const ERRORS: Readonly<Record<number, string>> = {
  401: 'Sign in again to read this event.',
  403: 'You do not have access to this event.',
  404: 'This event was not found.',
  429: 'Too many requests. Try again shortly.',
  502: `${brand.productName} could not read this event. Try again.`,
  503: 'Sign-in is temporarily unavailable. Try again in a few seconds.',
};

function plain(status: number): Response {
  return new Response(ERRORS[status] ?? ERRORS[502], {
    status,
    headers: { 'Cache-Control': 'no-store', 'Content-Type': 'text/plain; charset=utf-8', 'X-Content-Type-Options': 'nosniff' },
  });
}

export async function handleEventData(request: Request, bff: Bff, params: EventDataParams): Promise<Response> {
  const started = bff.clock();
  const requestId = normaliseRequestId(request.headers.get(REQUEST_ID_HEADER));
  const finish = (response: Response, outcome: Outcome, userSubject?: string): Response => {
    bff.log.request({
      level: response.status < 400 ? 'info' : 'warn',
      requestId,
      route: EVENT_DATA_ROUTE,
      method: 'GET',
      outcome,
      status: response.status,
      durationMs: bff.clock() - started,
      userSubject,
    });
    return response;
  };

  if (!isUuid(params.projectId) || !isUuid(params.eventId)) {
    return finish(plain(404), 'invalid_request');
  }
  const projectId = params.projectId.toLowerCase();
  const eventId = params.eventId.toLowerCase();
  const cookie = readCookie(request.headers.get('cookie'), SESSION_COOKIE);
  const verified = await bff.verifier.verify(cookie, { requestId, method: 'GET' });
  if (verified.kind === 'unavailable') {
    // The access token expired and Keycloak cannot refresh it; the session stays (game day S-A1).
    const unavailable = plain(503);
    unavailable.headers.set('Retry-After', String(REFRESH_RETRY_AFTER_MS / 1000));
    return finish(unavailable, 'sign_in_unavailable');
  }
  if (verified.kind !== 'live') {
    return finish(plain(401), 'session_ended');
  }
  const session = verified.session;
  const call: ConsoleCaller = (consoleCall) => bff.backend.call({ ...consoleCall, accessToken: session.accessToken, requestId });

  let result: Awaited<ReturnType<typeof getEvent>>;
  try {
    result = await getEvent(call, projectId, eventId);
  } catch (error) {
    if (isSessionEndedError(error)) {
      if (isIssuedId(cookie)) {
        bff.verifier.end(hashId(cookie));
      }
      return finish(plain(401), 'session_ended', session.subject);
    }
    if (isBackendError(error)) {
      return finish(plain(502), 'backend_error', session.subject);
    }
    throw error;
  }
  if (!result.ok) {
    const status = [403, 404, 429].includes(result.problem.status) ? result.problem.status : 502;
    return finish(plain(status), 'backend_error', session.subject);
  }

  const headers = new Headers({
    'Cache-Control': 'no-store',
    'Content-Type': 'application/json; charset=utf-8',
    'X-Content-Type-Options': 'nosniff',
  });
  if (new URL(request.url).searchParams.get('download') === '1') {
    headers.set('Content-Disposition', `attachment; filename="event-${eventId}.json"`);
  }
  return finish(new Response(result.value.dataText, { status: 200, headers }), 'ok', session.subject);
}
