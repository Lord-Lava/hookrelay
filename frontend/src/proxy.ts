import { NextResponse } from 'next/server.js';
import type { NextRequest } from 'next/server.js';

import { loadConfig } from '#server/config.ts';
import { createLogger, normaliseRequestId } from '#server/log.ts';
import { applySecurityHeaders, buildContentSecurityPolicy, createNonce } from '#server/security/csp.ts';
import { NONCE_HEADER, RENDER_PATH_HEADER, renderPath, REQUEST_ID_HEADER } from '#server/security/forwarded.ts';
import { forbiddenResponse, isSameOriginRequest, isUnsafeMethod } from '#server/security/origin.ts';
import { isPublicPath } from '#server/security/public-paths.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';

const log = createLogger();

/**
 * The request interceptor of docs/FRONTEND_PLAN.md section 5.3 and F.2 H.8, in this order:
 * (1) the exact Origin check for every unsafe method, which covers Server Actions and every route
 * handler without relying on Next.js's own check; (2) a fresh nonce and its CSP on the forwarded
 * request (Next.js reads the nonce from it) and on the response; (3) the public-path allowlist,
 * default deny: any other path without a session cookie goes to sign-in (an optimistic check: the
 * proxy never reads the session store); (4) the security headers and `no-store` on every response.
 */
export function proxy(request: NextRequest): Response {
  const started = Date.now();
  const settings = loadConfig();
  const requestId = normaliseRequestId(request.headers.get(REQUEST_ID_HEADER));
  const nonce = createNonce();
  const policy = buildContentSecurityPolicy({
    nonce,
    authOrigin: new URL(settings.oidcIssuer).origin,
    dashboardOrigin: settings.dashboardOrigin,
    development: process.env.NODE_ENV === 'development',
  });

  if (isUnsafeMethod(request.method) && !isSameOriginRequest(request, settings.dashboardOrigin)) {
    const refused = forbiddenResponse();
    applySecurityHeaders(refused.headers, policy);
    log.request({
      level: 'warn',
      requestId,
      route: 'proxy',
      method: request.method,
      outcome: 'origin_rejected',
      status: refused.status,
      durationMs: Date.now() - started,
    });
    return refused;
  }

  const path = renderPath(request.nextUrl);
  if (!isPublicPath(request.nextUrl.pathname) && !request.cookies.has(SESSION_COOKIE)) {
    const login = new URL('/auth/login', settings.dashboardOrigin);
    login.searchParams.set('returnTo', validateReturnTo(path, settings.dashboardOrigin));
    const toLogin = new Response(null, { status: 303, headers: { Location: login.href } });
    applySecurityHeaders(toLogin.headers, policy);
    return toLogin;
  }

  const forwarded = new Headers(request.headers);
  forwarded.set(NONCE_HEADER, nonce);
  forwarded.set('Content-Security-Policy', policy);
  forwarded.set(REQUEST_ID_HEADER, requestId);
  forwarded.set(RENDER_PATH_HEADER, path);
  const response = NextResponse.next({ request: { headers: forwarded } });
  applySecurityHeaders(response.headers, policy);
  return response;
}

/**
 * Every path except the bundler's static output (`/_next/static/...`), the image optimizer
 * (exactly `/_next/image`) and exactly `/favicon.ico`. The exclusions are anchored, so a lookalike
 * such as `/favicon.icoX` or `/_next/staticX` still gets the headers and the Origin check. No
 * `missing` clause, so no header opts out.
 */
export const config = {
  matcher: ['/((?!_next/static/|_next/image$|favicon\\.ico$).*)'],
};
