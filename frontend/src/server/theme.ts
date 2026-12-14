import 'server-only';

import { plainTextResponse } from '#lib/plain-text.ts';
import { isTheme, parseTheme } from '#lib/theme.ts';
import type { Theme } from '#lib/theme.ts';
import type { Bff } from '#server/bff.ts';
import { normaliseRequestId } from '#server/log.ts';
import type { Outcome } from '#server/log.ts';
import { readBoundedText } from '#server/security/bounded-body.ts';
import { assertSameOrigin } from '#server/security/origin.ts';
import { readCookie, serializeCookie, THEME_COOKIE, THEME_COOKIE_MAX_AGE_SECONDS } from '#server/session/cookies.ts';

/** The theme form's body is one short field (`theme=system`); anything near this size is not it. */
export const THEME_MAX_BODY_BYTES = 256;

/** Where the theme form lives, and where the browser goes after a choice (design E.20, "Appearance"). */
export const THEME_RETURN_PATH = '/account#appearance';

/** The theme of a request's `Cookie` header: the allowlisted value, else dark (src/lib/theme.ts). */
export function themeOfCookieHeader(cookieHeader: string | null): Theme {
  return parseTheme(readCookie(cookieHeader, THEME_COOKIE));
}

function isFormEncoded(request: Request): boolean {
  const type = (request.headers.get('content-type') ?? '').split(';')[0]?.trim().toLowerCase();
  return type === 'application/x-www-form-urlencoded';
}

/** The `theme` field of a form body when it is there exactly once and allowlisted; null otherwise. */
function chosenTheme(text: string): Theme | null {
  const values = new URLSearchParams(text).getAll('theme');
  const [value] = values;
  return values.length === 1 && isTheme(value) ? value : null;
}

/**
 * `GET /account/theme`: never a choice. A post whose session cookie was gone was sent by the proxy to
 * sign-in with this path as its return target, and the browser comes back here with a GET, so it
 * goes on to the form (303 to the Appearance section) instead of a 405. No state changes.
 */
export function handleThemeReturn(request: Request, bff: Bff): Response {
  const started = bff.clock();
  const response = new Response(null, {
    status: 303,
    headers: { Location: new URL(THEME_RETURN_PATH, bff.config.dashboardOrigin).href, 'Cache-Control': 'no-store' },
  });
  bff.log.request({
    requestId: normaliseRequestId(request.headers.get('x-request-id')),
    route: '/account/theme',
    method: request.method,
    outcome: 'ok',
    status: response.status,
    durationMs: bff.clock() - started,
  });
  return response;
}

/**
 * `POST /account/theme`, the theme choice of the account page (maintainer decision #71): a plain
 * HTML form post, so it works without JavaScript. proxy.ts checks the Origin first (and a session
 * cookie, since the path is not public); the handler checks the Origin again, as `/auth/logout`
 * does. The body must be a form of at most {@link THEME_MAX_BODY_BYTES} bytes with exactly one
 * allowlisted `theme`, else 400 and no cookie. Success is 303 to the account page's Appearance
 * section with the `__Host-hr_theme` cookie (Path=/, Secure, HttpOnly, SameSite=Lax, a one-year
 * Max-Age): only the server reads it. No other cookie is read or written, so the session cookies
 * are untouched.
 */
export async function handleThemeChoice(request: Request, bff: Bff): Promise<Response> {
  const started = bff.clock();
  const requestId = normaliseRequestId(request.headers.get('x-request-id'));
  const finish = (outcome: Outcome, response: Response): Response => {
    bff.log.request({
      level: response.status >= 400 ? 'warn' : 'info',
      requestId,
      route: '/account/theme',
      method: request.method,
      outcome,
      status: response.status,
      durationMs: bff.clock() - started,
    });
    return response;
  };
  const refused = assertSameOrigin(request, bff.config.dashboardOrigin);
  if (refused !== undefined) {
    await request.body?.cancel().catch(() => undefined);
    return finish('origin_rejected', refused);
  }
  const text = isFormEncoded(request) ? await readBoundedText(request, THEME_MAX_BODY_BYTES) : null;
  const theme = text === null ? null : chosenTheme(text);
  if (theme === null) {
    await request.body?.cancel().catch(() => undefined);
    return finish('invalid_request', plainTextResponse('Bad Request', 400));
  }
  const response = new Response(null, {
    status: 303,
    headers: {
      Location: new URL(THEME_RETURN_PATH, bff.config.dashboardOrigin).href,
      'Cache-Control': 'no-store',
      'Set-Cookie': serializeCookie(THEME_COOKIE, theme, THEME_COOKIE_MAX_AGE_SECONDS),
    },
  });
  return finish('theme_saved', response);
}
