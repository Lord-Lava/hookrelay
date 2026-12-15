import { expect, request as playwrightRequest, test } from '@playwright/test';

import { expectSecurityHeaders } from './headers.ts';
import { networkLog } from './network-log.ts';
import { everyRoute, seedEveryRoute } from './routes.ts';
import { DASHBOARD, SESSION_COOKIE, signOut, userFor } from './support.ts';

/**
 * The security headers of every dashboard route (docs/FRONTEND_PLAN.md F.9 I and J; F.2 H.8 and F.3
 * H.3): the full nonce Content-Security-Policy with a fresh nonce per response, `frame-ancestors
 * 'none'`, `nosniff`, `Referrer-Policy: same-origin`, the closed Permissions-Policy, cross-origin
 * isolation, HSTS from Caddy, no Server or Via banner, and `Cache-Control: no-store` on every
 * response the proxy handles (section 5.3: every path but the bundler's static files and
 * favicon.ico). Pages, their redirects and errors, the public pages, the route handlers (the event
 * data, the licence notices, the health route, the sign-in routes, the sign-in unavailable page,
 * the invitation stash, sign-out), a Server Action's answer, the proxy's own redirect to sign-in
 * and its 403 (e2e/headers.ts; the forbidden page and the unverified /verify-email are checked in
 * a11y.spec.ts, the 500 page by the standalone check). Then no request outside the dashboard's origin while every non-billing route
 * and the public pages load in the browser.
 */

test('givenEveryRoute_whenHeadersInspected_thenSecurityHeadersPresent', async ({ page }, testInfo) => {
  test.slow();
  // Given: a signed-in owner with every route's data
  const seed = await seedEveryRoute(page, userFor(testInfo, 'headersOwner'), 'Headers');
  const project = `/projects/${seed.projectId}`;
  const cases: ReadonlyArray<readonly [label: string, path: string, status: number, contentType: RegExp | null]> = [
    ...everyRoute(seed).map((route) => [route.label, route.path.split('#')[0] ?? route.path, route.label === 'not found' ? 404 : 200, /^text\/html/] as const),
    ['root', '/', 307, null],
    ['verify email of a verified user', '/verify-email', 307, null],
    ['invitation accept', '/invitations/accept', 200, /^text\/html/],
    ['event data', `${project}/events/${seed.eventId}/data`, 200, /^application\/json/],
    ['unknown path', '/no-such-page', 404, /^text\/html/],
    ['third-party notices', '/third-party-notices', 200, /^text\/plain/],
    ['health', '/healthz', 200, /^text\/plain/],
    ['sign-in start', '/auth/login?returnTo=%2Forganizations', 303, null],
    ['session ended with a live session', '/auth/session-ended?returnTo=%2Forganizations', 303, null],
    ['sign-in callback without its login', '/auth/callback?code=e2e-code&state=e2e-state', 400, /^text\/html/],
    ['sign-in unavailable', '/auth/sign-in-unavailable?returnTo=%2Forganizations', 503, /^text\/html/],
    ['signed out', '/signed-out', 200, /^text\/html/],
  ];
  const nonces: string[] = [];

  // When / Then: each route's own response (redirects not followed), with the browser's cookies
  for (const [label, path, status, contentType] of cases) {
    const response = await page.request.get(path, { maxRedirects: 0 });
    expect(response.status(), label).toBe(status);
    if (contentType !== null) {
      expect(response.headers()['content-type'] ?? '', label).toMatch(contentType);
    }
    nonces.push(expectSecurityHeaders(response.headersArray(), label));
  }
  // a Server Action's answer (the idle warning's first read of a page)
  const action = page.waitForResponse((response) => response.request().method() === 'POST' && response.request().headers()['next-action'] !== undefined);
  await page.goto(project);
  const answered = await action;
  expect(answered.status()).toBe(200);
  nonces.push(expectSecurityHeaders(await answered.headersArray(), 'a Server Action answer'));
  // the invitation stash refusing a malformed body
  const stash = await page.request.post('/invitations/stash', { headers: { Origin: DASHBOARD, 'Content-Type': 'application/json' }, data: '{', maxRedirects: 0 });
  expect(stash.status()).toBe(400);
  nonces.push(expectSecurityHeaders(stash.headersArray(), 'the invitation stash'));
  // the loop breaker without any session cookie (back to sign-in)
  const anonymous = await playwrightRequest.newContext({ baseURL: DASHBOARD, ignoreHTTPSErrors: true });
  const ended = await anonymous.get('/auth/session-ended?returnTo=%2Forganizations', { maxRedirects: 0 });
  expect(ended.status()).toBe(303);
  nonces.push(expectSecurityHeaders(ended.headersArray(), 'session ended without a session'));
  // the proxy's own redirect of a signed-out request for a protected page to sign-in (F.9 PR review 12)
  const toSignIn = await anonymous.get('/organizations', { maxRedirects: 0 });
  expect(toSignIn.status()).toBe(303);
  const signInTarget = new URL(toSignIn.headers()['location'] ?? '', DASHBOARD);
  expect([signInTarget.origin, signInTarget.pathname, signInTarget.searchParams.get('returnTo')]).toEqual([DASHBOARD, '/auth/login', '/organizations']);
  nonces.push(expectSecurityHeaders(toSignIn.headersArray(), 'the proxy\'s redirect to sign-in'));
  await anonymous.dispose();
  // and the proxy's refusal of a cross-origin POST carries them too
  const refused = await page.request.post(`${project}/settings`, { headers: { Origin: 'https://evil.localhost' }, data: 'x', maxRedirects: 0 });
  expect(refused.status()).toBe(403);
  nonces.push(expectSecurityHeaders(refused.headersArray(), 'the proxy\'s 403'));
  // last, sign-out (it ends this session)
  const loggedOut = await page.request.post('/auth/logout', { headers: { Origin: DASHBOARD }, maxRedirects: 0 });
  expect(loggedOut.status()).toBe(303);
  nonces.push(expectSecurityHeaders(loggedOut.headersArray(), 'sign-out'));

  // Then: a fresh nonce for every response
  expect(new Set(nonces).size).toBe(nonces.length);
});

test('givenNonBillingRoutes_whenLoaded_thenNoThirdPartyRequests', async ({ page }, testInfo) => {
  test.slow();
  // Given: a signed-in owner with every route's data; the browser's network log from now on
  const seed = await seedEveryRoute(page, userFor(testInfo, 'thirdPartyOwner'), 'Third parties');
  await page.goto('about:blank');
  const log = networkLog(page.context());

  // When: every non-billing route loads (the billing routes of F.8 are the only ones allowed Razorpay),
  // then the signed-in invitation page, /verify-email (a verified user is sent on) and the licence
  // notices
  const visited = [
    ...everyRoute(seed).map((route) => ({ path: route.path, heading: route.heading as string | RegExp | null })),
    { path: seed.acceptUrl, heading: null },
    { path: '/verify-email', heading: null },
    { path: '/third-party-notices', heading: null },
  ];
  for (const { path, heading } of visited) {
    await page.goto(path);
    if (heading !== null) {
      await expect(page.getByRole('heading', { level: 1, name: heading })).toBeVisible();
    }
    await page.waitForLoadState('networkidle');
  }
  const signedIn = await log.settled();
  // and, signed out (the sign-out itself passes Keycloak's end-session page, the sign-in host),
  // /signed-out and the loop breaker for a cookie that names no session
  await page.goto('/organizations');
  await signOut(page);
  const signedOutLog = networkLog(page.context());
  await page.reload();
  await expect(page.getByRole('heading', { level: 1, name: 'You are signed out' })).toBeVisible();
  await page.context().addCookies([{ name: SESSION_COOKIE, value: 'A'.repeat(43), url: `${DASHBOARD}/`, secure: true, httpOnly: true, sameSite: 'Lax' }]);
  await page.goto('/auth/session-ended?returnTo=%2Forganizations&fresh=1');
  await expect(page.getByRole('heading', { level: 1, name: 'We could not open your dashboard' })).toBeVisible();
  await page.waitForLoadState('networkidle');
  const signedOut = await signedOutLog.settled();

  // Then: every request went to the dashboard's own origin, and every response came from it
  expect(signedIn.requests.length).toBeGreaterThan(visited.length);
  expect(signedOut.requests.length).toBeGreaterThanOrEqual(2);
  for (const { requests, responses } of [signedIn, signedOut]) {
    expect([...new Set(requests.map((request) => new URL(request.url).origin))]).toEqual([DASHBOARD]);
    expect([...new Set(responses.map((response) => new URL(response.url).origin))]).toEqual([DASHBOARD]);
  }
});
