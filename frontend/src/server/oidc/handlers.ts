import 'server-only';

import { createHash, timingSafeEqual } from 'node:crypto';

import { htmlResponse } from '#lib/html-page.ts';
import type { HtmlPage } from '#lib/html-page.ts';
import { plainTextResponse } from '#lib/plain-text.ts';
import type { Bff } from '#server/bff.ts';
import { normaliseRequestId } from '#server/log.ts';
import type { Outcome, RouteLabel } from '#server/log.ts';
import { isOidcGrantError } from '#server/oidc/client.ts';
import { assertSameOrigin } from '#server/security/origin.ts';
import { clientAddress } from '#server/security/rate-limit.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import {
  clearCookie,
  ENDED_COOKIE,
  ENDED_COOKIE_MAX_AGE_SECONDS,
  INVITE_COOKIE,
  LOGIN_COOKIE,
  LOGIN_COOKIE_MAX_AGE_SECONDS,
  readCookie,
  serializeCookie,
  SESSION_COOKIE,
} from '#server/session/cookies.ts';
import { hashId, isIssuedId } from '#server/session/store.ts';
import type { SessionTokens } from '#server/session/store.ts';
import { REFRESH_RETRY_AFTER_MS, sessionTokens } from '#server/session/verify.ts';

/**
 * The BFF's sign-in, callback, sign-out and session-end route handlers (docs/FRONTEND_PLAN.md
 * F.2 H.2, H.3, H.6 and H.9) on the Web `Request` and `Response` only, so they are unit-tested
 * without Next.js; each `src/app/auth/<name>/route.ts` only binds one to the process's {@link Bff}.
 */

const ERROR_CODE = /^[a-z_]{1,64}$/;

interface Handled {
  readonly requestId: string;
  readonly started: number;
  readonly method: string;
  readonly route: RouteLabel;
}

function begin(request: Request, bff: Bff, route: RouteLabel): Handled {
  return {
    requestId: normaliseRequestId(request.headers.get('x-request-id')),
    started: bff.clock(),
    method: request.method,
    route,
  };
}

function finish(bff: Bff, handled: Handled, outcome: Outcome, response: Response, userSubject?: string): Response {
  bff.log.request({
    level: response.status >= 500 ? 'error' : response.status >= 400 ? 'warn' : 'info',
    requestId: handled.requestId,
    route: handled.route,
    method: handled.method,
    outcome,
    status: response.status,
    durationMs: bff.clock() - handled.started,
    userSubject,
  });
  return response;
}

function redirect(location: string, headers: Headers = new Headers()): Response {
  headers.set('Location', location);
  headers.set('Cache-Control', 'no-store');
  return new Response(null, { status: 303, headers });
}

/** Compares secrets without an early exit (equal-length digests for `timingSafeEqual`). */
function constantTimeEqual(actual: string | null, expected: string): boolean {
  const digest = (value: string): Buffer => createHash('sha256').update(value, 'utf8').digest();
  return actual !== null && timingSafeEqual(digest(actual), digest(expected));
}

const SIGN_IN_AGAIN = { kind: 'link', href: '/auth/login', label: 'Sign in again' } as const;

function signInExpiredPage(): HtmlPage {
  return {
    title: 'Sign-in expired, start again',
    paragraphs: ['This sign-in attempt is no longer valid. It may have expired or been used already.'],
    actions: [SIGN_IN_AGAIN],
  };
}

/** `GET /auth/login?returnTo=`: a new login transaction, then 303 to Keycloak's authorization endpoint. */
export async function handleLogin(request: Request, bff: Bff): Promise<Response> {
  const handled = begin(request, bff, '/auth/login');
  const address = clientAddress(request.headers);
  const retryAfter = bff.loginLimiter.take(address);
  if (retryAfter > 0) {
    const limited = plainTextResponse('Too many requests', 429);
    limited.headers.set('Retry-After', String(retryAfter));
    return finish(bff, handled, 'rate_limited', limited);
  }
  const returnTo = validateReturnTo(new URL(request.url).searchParams.get('returnTo'), bff.config.dashboardOrigin);
  const { id, transaction } = bff.transactions.create(returnTo, address);
  const authorizationUrl = await bff.oidc.authorizationUrl(transaction);
  const headers = new Headers();
  headers.append('Set-Cookie', serializeCookie(LOGIN_COOKIE, id, LOGIN_COOKIE_MAX_AGE_SECONDS));
  return finish(bff, handled, 'login_started', redirect(authorizationUrl.href, headers));
}

/** The methods `/auth/login` answers. */
const LOGIN_METHODS = 'GET, OPTIONS';

/**
 * `HEAD /auth/login`: 405 without a login transaction or a cookie. Next.js 16.5 answers HEAD with a
 * route's GET handler unless the route exports HEAD, and that GET creates a transaction for any
 * link checker or prefetcher that sends HEAD.
 */
export function handleLoginHead(request: Request, bff: Bff): Response {
  const handled = begin(request, bff, '/auth/login');
  const refused = new Response(null, { status: 405, headers: { Allow: LOGIN_METHODS, 'Cache-Control': 'no-store' } });
  return finish(bff, handled, 'method_not_allowed', refused);
}

/** `OPTIONS /auth/login`: Next.js's automatic answer would list HEAD, which {@link handleLoginHead} refuses. */
export function handleLoginOptions(): Response {
  return new Response(null, { status: 204, headers: { Allow: LOGIN_METHODS } });
}

/**
 * `GET /auth/callback?code&state`: consume the login transaction, check `state`, exchange the code
 * with the PKCE verifier, validate the ID token, replace any existing session by a new one under a
 * new ID (fixation defence), then 303 to the saved `returnTo`.
 */
export async function handleCallback(request: Request, bff: Bff): Promise<Response> {
  const handled = begin(request, bff, '/auth/callback');
  const cookies = request.headers.get('cookie');
  const headers = new Headers();
  headers.append('Set-Cookie', clearCookie(LOGIN_COOKIE));
  const transactionId = readCookie(cookies, LOGIN_COOKIE);
  const transaction = isIssuedId(transactionId) ? bff.transactions.take(transactionId) : null;
  if (transaction === null) {
    return finish(bff, handled, 'login_expired', htmlResponse(signInExpiredPage(), 400, headers));
  }
  const received = new URL(request.url).searchParams;
  // State first: only the sign-in service's answer to this transaction may show its error code.
  if (!constantTimeEqual(received.get('state'), transaction.state)) {
    return finish(bff, handled, 'state_mismatch', htmlResponse(signInExpiredPage(), 400, headers));
  }
  const error = received.get('error');
  if (error !== null) {
    const code = ERROR_CODE.test(error) ? error : 'unknown_error';
    const page: HtmlPage = {
      title: 'Sign-in did not complete',
      paragraphs: [`The sign-in service answered with the error code ${code}.`],
      actions: [SIGN_IN_AGAIN],
    };
    return finish(bff, handled, 'login_error', htmlResponse(page, 400, headers));
  }
  // The token request's redirect_uri must be exactly the registered <origin>/auth/callback.
  const callbackUrl = new URL('/auth/callback', bff.config.dashboardOrigin);
  callbackUrl.search = received.toString();
  let tokens: SessionTokens;
  let subject: string;
  try {
    const granted = await bff.oidc.exchangeCode(callbackUrl, transaction);
    tokens = sessionTokens(granted, bff.clock());
    subject = granted.subject;
  } catch (error) {
    const unavailable = isOidcGrantError(error) && error.failure === 'unavailable';
    const page: HtmlPage = unavailable
      ? {
          title: 'Sign-in is unavailable',
          paragraphs: [`Try again in a moment. Request ID: ${handled.requestId}.`],
          actions: [SIGN_IN_AGAIN],
        }
      : signInExpiredPage();
    return finish(bff, handled, 'token_exchange_failed', htmlResponse(page, unavailable ? 502 : 400, headers));
  }
  const previous = readCookie(cookies, SESSION_COOKIE);
  if (isIssuedId(previous)) {
    bff.sessions.remove(hashId(previous));
  }
  const { id } = bff.sessions.create({ subject, ...tokens });
  headers.append('Set-Cookie', serializeCookie(SESSION_COOKIE, id));
  const location = new URL(transaction.returnTo, bff.config.dashboardOrigin).href;
  return finish(bff, handled, 'login_completed', redirect(location, headers), subject);
}

/**
 * `POST /auth/logout` (behind the proxy's Origin check, repeated here): delete the session and the
 * invitation stash entry, clear the session, login and invitation cookies, then 303 to Keycloak's
 * end-session endpoint with the
 * ID token as hint and the registered post-logout redirect `<origin>/signed-out`.
 */
export function handleLogout(request: Request, bff: Bff): Response {
  const handled = begin(request, bff, '/auth/logout');
  const refused = assertSameOrigin(request, bff.config.dashboardOrigin);
  if (refused !== undefined) {
    return finish(bff, handled, 'origin_rejected', refused);
  }
  const cookieValue = readCookie(request.headers.get('cookie'), SESSION_COOKIE);
  const session = isIssuedId(cookieValue) ? bff.sessions.remove(hashId(cookieValue)) : null;
  bff.invitations.remove(readCookie(request.headers.get('cookie'), INVITE_COOKIE));
  const headers = new Headers();
  headers.append('Set-Cookie', clearCookie(SESSION_COOKIE));
  headers.append('Set-Cookie', clearCookie(LOGIN_COOKIE));
  headers.append('Set-Cookie', clearCookie(INVITE_COOKIE));
  const location = bff.oidc.endSessionUrl(session?.idToken).href;
  return finish(bff, handled, 'signed_out', redirect(location, headers), session?.subject);
}

/**
 * `GET /auth/session-ended?returnTo=&fresh=`, the loop breaker of F.2 H.9. A live session is never
 * touched (a crafted link cannot sign anyone out). Otherwise the dead cookie is cleared, and either
 * the error page is shown (the session had just been created, or this happened less than a minute
 * ago) or the marker is set and the browser goes to sign-in once.
 */
export function handleSessionEnded(request: Request, bff: Bff): Response {
  const handled = begin(request, bff, '/auth/session-ended');
  const received = new URL(request.url).searchParams;
  const returnTo = validateReturnTo(received.get('returnTo'), bff.config.dashboardOrigin);
  const cookies = request.headers.get('cookie');
  const cookieValue = readCookie(cookies, SESSION_COOKIE);
  if (isIssuedId(cookieValue) && bff.sessions.peek(hashId(cookieValue)) !== null) {
    return finish(bff, handled, 'session_live', redirect(new URL(returnTo, bff.config.dashboardOrigin).href));
  }
  const headers = new Headers();
  headers.append('Set-Cookie', clearCookie(SESSION_COOKIE));
  if (received.get('fresh') === '1' || readCookie(cookies, ENDED_COOKIE) !== undefined) {
    const page: HtmlPage = {
      title: 'We could not open your dashboard',
      paragraphs: [
        'You signed in, but the dashboard could not load your account. Try again, or sign out completely.',
        `Request ID: ${handled.requestId}`,
      ],
      actions: [
        { kind: 'link', href: '/auth/login', label: 'Try again' },
        { kind: 'post', action: '/auth/logout', label: 'Sign out' },
      ],
    };
    return finish(bff, handled, 'loop_breaker', htmlResponse(page, 200, headers));
  }
  headers.append('Set-Cookie', serializeCookie(ENDED_COOKIE, '1', ENDED_COOKIE_MAX_AGE_SECONDS));
  const login = new URL('/auth/login', bff.config.dashboardOrigin);
  login.searchParams.set('returnTo', returnTo);
  return finish(bff, handled, 'session_ended', redirect(login.href, headers));
}

/**
 * `GET /auth/sign-in-unavailable?returnTo=`: where a render sends the browser when the session's
 * access token has expired and Keycloak cannot refresh it (game day 2026-12-14, S-A1: these renders
 * answered 500). 503 with `Retry-After` and a "Try again" link to the validated `returnTo`. It changes
 * no session and no cookie and only peeks at the store (no `lastSeenAt` update, no refresh): the
 * session stays, so the next render after Keycloak's return refreshes it without a new sign-in, and
 * a crafted link only shows this page, which says "still signed in" only to a live session.
 */
export function handleSignInUnavailable(request: Request, bff: Bff): Response {
  const handled = begin(request, bff, '/auth/sign-in-unavailable');
  const returnTo = validateReturnTo(new URL(request.url).searchParams.get('returnTo'), bff.config.dashboardOrigin);
  const cookieValue = readCookie(request.headers.get('cookie'), SESSION_COOKIE);
  const signedIn = isIssuedId(cookieValue) && bff.sessions.peek(hashId(cookieValue)) !== null;
  const page: HtmlPage = {
    title: 'Sign-in is temporarily unavailable',
    paragraphs: [
      'The dashboard needs the sign-in service to continue, and the sign-in service cannot be reached right now.',
      signedIn ? 'You are still signed in. Try again in a few seconds.' : 'Try again in a few seconds.',
      `Request ID: ${handled.requestId}`,
    ],
    actions: [{ kind: 'link', href: returnTo, label: 'Try again' }],
  };
  const headers = new Headers({ 'Retry-After': String(REFRESH_RETRY_AFTER_MS / 1000) });
  return finish(bff, handled, 'sign_in_unavailable', htmlResponse(page, 503, headers));
}
