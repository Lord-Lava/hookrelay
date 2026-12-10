import { expect, test } from '@playwright/test';
import type { APIResponse } from '@playwright/test';

import { networkLog } from './network-log.ts';
import { everyRoute, seedEveryRoute } from './routes.ts';
import { DASHBOARD, SIGN_IN_HOST, userFor } from './support.ts';

/**
 * The security headers of every dashboard route (docs/FRONTEND_PLAN.md F.9 I and J; F.2 H.8 and F.3
 * H.3): the full nonce Content-Security-Policy with a fresh nonce per response, `frame-ancestors
 * 'none'`, `nosniff`, `Referrer-Policy: same-origin`, the closed Permissions-Policy, cross-origin
 * isolation, HSTS from Caddy, no Server or Via banner, and `Cache-Control: no-store` on every
 * response the proxy handles (section 5.3: every path but the bundler's static files and
 * favicon.ico). Pages, their redirects and errors, the public pages, the route handlers (the event
 * data, the licence notices, the health route, the sign-in routes) and the proxy's own 403. Then no
 * request outside the dashboard's origin while every non-billing route loads in the browser.
 */

/** The production policy of src/server/security/csp.ts for the e2e stack's origins, with `nonce`. */
function expectedPolicy(nonce: string): string {
  return [
    "default-src 'self'",
    `script-src 'self' 'nonce-${nonce}' 'strict-dynamic'`,
    `style-src 'self' 'nonce-${nonce}'`,
    "img-src 'self' data:",
    "font-src 'self'",
    "connect-src 'self'",
    "frame-src 'none'",
    "object-src 'none'",
    "base-uri 'none'",
    `form-action 'self' ${SIGN_IN_HOST}`,
    "frame-ancestors 'none'",
    'upgrade-insecure-requests',
  ].join('; ');
}

/** Checks one response's headers and returns its nonce. */
function expectSecurityHeaders(response: APIResponse, label: string): string {
  const headers = response.headersArray();
  const values = (name: string): string[] => headers.filter((header) => header.name.toLowerCase() === name).map((header) => header.value);
  const [policy = ''] = values('content-security-policy');
  const nonce = /'nonce-([A-Za-z0-9+/=]{24})'/.exec(policy)?.[1] ?? '';
  expect(values('content-security-policy'), `one Content-Security-Policy on ${label}`).toHaveLength(1);
  expect(policy, `the policy of ${label}`).toBe(expectedPolicy(nonce));
  expect(values('x-content-type-options'), label).toEqual(['nosniff']);
  expect(values('referrer-policy'), label).toEqual(['same-origin']);
  expect(values('permissions-policy'), label).toEqual(['camera=(), microphone=(), geolocation=(), payment=()']);
  expect(values('cross-origin-opener-policy'), label).toEqual(['same-origin']);
  expect(values('cross-origin-resource-policy'), label).toEqual(['same-origin']);
  const cacheControl = values('cache-control');
  expect(cacheControl, `one Cache-Control on ${label}`).toHaveLength(1);
  expect((cacheControl[0] ?? '').split(',').map((directive) => directive.trim()), label).toContain('no-store');
  expect(values('strict-transport-security'), label).toEqual(['max-age=31536000; includeSubDomains']);
  expect(values('server'), label).toEqual([]);
  expect(values('via'), label).toEqual([]);
  return nonce;
}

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
    ['signed out', '/signed-out', 200, /^text\/html/],
  ];
  const nonces = new Set<string>();

  // When / Then: each route's own response (redirects not followed), with the browser's cookies
  for (const [label, path, status, contentType] of cases) {
    const response = await page.request.get(path, { maxRedirects: 0 });
    expect(response.status(), label).toBe(status);
    if (contentType !== null) {
      expect(response.headers()['content-type'] ?? '', label).toMatch(contentType);
    }
    nonces.add(expectSecurityHeaders(response, label));
  }
  // and the proxy's refusal of a cross-origin POST carries them too
  const refused = await page.request.post(`${project}/settings`, { headers: { Origin: 'https://evil.localhost' }, data: 'x', maxRedirects: 0 });
  expect(refused.status()).toBe(403);
  nonces.add(expectSecurityHeaders(refused, 'the proxy\'s 403'));

  // Then: a fresh nonce for every response
  expect(nonces.size).toBe(cases.length + 1);
});

test('givenNonBillingRoutes_whenLoaded_thenNoThirdPartyRequests', async ({ page }, testInfo) => {
  test.slow();
  // Given: a signed-in owner with every route's data; the browser's network log from now on
  const seed = await seedEveryRoute(page, userFor(testInfo, 'thirdPartyOwner'), 'Third parties');
  await page.goto('about:blank');
  const log = networkLog(page.context());

  // When: every non-billing route loads (the billing routes of F.8 are the only ones allowed Razorpay)
  for (const route of everyRoute(seed)) {
    await page.goto(route.path);
    await expect(page.getByRole('heading', { level: 1, name: route.heading })).toBeVisible();
    await page.waitForLoadState('networkidle');
  }
  const { requests, responses } = await log.settled();

  // Then: every request went to the dashboard's own origin, and every response came from it
  expect(requests.length).toBeGreaterThan(everyRoute(seed).length);
  expect([...new Set(requests.map((request) => new URL(request.url).origin))]).toEqual([DASHBOARD]);
  expect([...new Set(responses.map((response) => new URL(response.url).origin))]).toEqual([DASHBOARD]);
});
