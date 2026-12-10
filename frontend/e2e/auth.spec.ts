import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';

import { expect, test } from '@playwright/test';
import type { Page, Response } from '@playwright/test';

import { expectNoMatch, expectSecretAbsent, expectShape } from './leak-safe.ts';
import {
  AUTHORIZATION_ENDPOINT,
  CROSS_SITE_ORIGIN,
  DASHBOARD,
  expectNoKeycloakError,
  JWT_PATTERN,
  PROTECTED_HEADING,
  PROTECTED_PAGE,
  reachSignIn,
  recordCspViolations,
  SAME_SITE_ORIGIN,
  SESSION_COOKIE,
  signIn,
  signOut,
  submitSignIn,
  userFor,
} from './support.ts';

/**
 * The sign-in chain in a real browser (FRONTEND_PLAN F.3, H.7 and J; Phase A gate criterion M.7):
 * Keycloak's own sign-in pages, the BFF's callback, the dashboard's real pages (step F.4 replaced
 * the /auth-check placeholder: a sign-in now lands on /organizations, or on /onboarding without a
 * membership), sign-out through Keycloak's end-session endpoint, and the browser-level proofs of
 * section I (cookie attributes, no token in browser storage, session fixation, the Origin check on
 * sign-out, the back button, the loop breaker). The first sign-in journey is
 * givenTestUser_whenSigningIn_thenOrganizationsOrOnboardingShown in organizations.spec.ts.
 */

// ==================== SIGN-IN AND SIGN-OUT ====================

test('givenSignedIn_whenSignOut_thenLandsOnSignedOutWithoutKeycloakError', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo));
  const violations = await recordCspViolations(page);

  // When: the form posts to /auth/logout, which redirects to Keycloak's end-session endpoint; the
  // page's form-action must allow that redirect, and Keycloak must accept the post-logout URI
  await signOut(page);

  // Then
  await expect(page.getByRole('heading', { name: 'You are signed out' })).toBeVisible();
  await expectNoKeycloakError(page);
  expect(violations).toEqual([]);
  expect((await page.context().cookies(DASHBOARD)).map((cookie) => cookie.name)).not.toContain(SESSION_COOKIE);
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false });

  test('givenJavaScriptDisabled_whenSignOutFormSubmitted_thenSignedOut', async ({ page }, testInfo) => {
    // Given: Keycloak's form and the dashboard's sign-out form are plain HTML forms
    await signIn(page, userFor(testInfo));
    await expect(page.getByRole('heading', { name: PROTECTED_HEADING })).toBeVisible();

    // When
    await signOut(page);

    // Then: signed out at the dashboard and at Keycloak (a new visit asks for the password again)
    await expect(page.getByRole('heading', { name: 'You are signed out' })).toBeVisible();
    await reachSignIn(page, () => page.goto(PROTECTED_PAGE));
    await expect(page.locator('#password')).toBeVisible();
  });
});

// ==================== COOKIES, STORAGE AND SESSION FIXATION ====================

test('givenSignedIn_whenCookiesInspected_thenSessionCookieHttpOnlySecureLaxHostPrefixed', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo));

  // When
  const cookies = await page.context().cookies(DASHBOARD);
  const session = cookies.find((cookie) => cookie.name === SESSION_COOKIE);

  // Then: the __Host- prefix requires Secure, Path=/ and no Domain attribute (a host-only cookie)
  expect(session).toBeDefined();
  expect(session?.httpOnly).toBe(true);
  expect(session?.secure).toBe(true);
  expect(session?.sameSite).toBe('Lax');
  expect(session?.path).toBe('/');
  expect(session?.domain).toBe('app.localhost');
  expect(session?.expires).toBe(-1);
  expectShape(session?.value ?? '', /[A-Za-z0-9_-]{43}/, 'the session cookie');
  for (const cookie of cookies) {
    expect(cookie.httpOnly, `${cookie.name} is readable by scripts`).toBe(true);
  }
});

test('givenSignedIn_whenStorageInspected_thenNoTokenInLocalStorageSessionStorageOrDocumentCookie', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo));
  const session = (await page.context().cookies(DASHBOARD)).find((cookie) => cookie.name === SESSION_COOKIE);
  expect(session).toBeDefined();

  // When
  const storage = await page.evaluate(() => ({
    local: Object.entries(window.localStorage),
    session: Object.entries(window.sessionStorage),
    cookie: document.cookie,
  }));
  const html = await page.content();

  // Then
  expect(storage.local).toEqual([]);
  expect(storage.session).toEqual([]);
  expect(storage.cookie).toBe('');
  for (const text of [JSON.stringify(storage), html]) {
    expectNoMatch(text, JWT_PATTERN, 'the page or the browser storage');
    expectSecretAbsent(text, session?.value ?? 'no session cookie', 'the page or the browser storage');
  }
});

test('givenPlantedSessionCookie_whenSignInCompletes_thenCookieValueChanged', async ({ page }, testInfo) => {
  // Given: a session cookie value that an attacker planted before the sign-in
  const planted = randomBytes(32).toString('base64url');
  await page.context().addCookies([
    { name: SESSION_COOKIE, value: planted, url: `${DASHBOARD}/`, secure: true, httpOnly: true, sameSite: 'Lax' },
  ]);

  // When
  await signIn(page, userFor(testInfo));

  // Then: the callback issued a new session ID; the planted value names nothing
  const session = (await page.context().cookies(DASHBOARD)).find((cookie) => cookie.name === SESSION_COOKIE);
  expect(session?.value).toBeDefined();
  expect(session?.value !== planted, 'the planted session cookie value was kept').toBe(true);
  await expect(page.getByRole('heading', { name: PROTECTED_HEADING })).toBeVisible();
});

// ==================== ORIGIN CHECK AND BACK NAVIGATION ====================

interface ForgedLogout {
  readonly response: Response;
  /** The `name=value` pairs of the request's Cookie headers, as the browser put them on the wire. */
  readonly cookies: readonly string[];
  readonly headers: Record<string, string>;
}

/** The `name=value` pair of the dashboard's session cookie in the browser's cookie jar. */
async function sessionCookiePair(page: Page): Promise<string> {
  const session = (await page.context().cookies(DASHBOARD)).find((cookie) => cookie.name === SESSION_COOKIE);
  expect(session?.value).toBeTruthy();
  return `${SESSION_COOKIE}=${session?.value ?? ''}`;
}

/**
 * Serves `attacker` a page (Playwright answers it; nothing listens there) with a sign-out form aimed
 * at the dashboard, submits it, and returns the BFF's answer with the headers of the forged request.
 */
async function submitForgedLogout(page: Page, attacker: string): Promise<ForgedLogout> {
  await page.route(`${attacker}/**`, (route) =>
    route.fulfill({
      contentType: 'text/html',
      body: `<!DOCTYPE html><title>Elsewhere</title><form method="post" action="${DASHBOARD}/auth/logout"><button type="submit">Claim your prize</button></form>`,
    }),
  );
  await page.goto(`${attacker}/offer`);
  const [response] = await Promise.all([
    page.waitForResponse((candidate) => candidate.url() === `${DASHBOARD}/auth/logout`),
    page.getByRole('button', { name: 'Claim your prize' }).click(),
  ]);
  const request = response.request();
  const cookies = (await request.headersArray())
    .filter((header) => header.name.toLowerCase() === 'cookie')
    .flatMap((header) => header.value.split(';').map((pair) => pair.trim()));
  return { response, cookies, headers: await request.allHeaders() };
}

async function expectForbiddenAndStillSignedIn(page: Page, forged: ForgedLogout, attacker: string): Promise<void> {
  expect(forged.response.status()).toBe(403);
  expect(forged.headers['origin']).toBe(attacker);
  expect((await forged.response.text()).trim()).toBe('Forbidden');
  await page.goto(PROTECTED_PAGE);
  await expect(page).toHaveURL(`${DASHBOARD}${PROTECTED_PAGE}`);
  await expect(page.getByRole('heading', { name: PROTECTED_HEADING })).toBeVisible();
}

test('givenSameSiteForeignOriginForm_whenPostingLogout_thenSessionCookieSentButForbiddenAndStillSignedIn', async ({
  page,
}, testInfo) => {
  // Given: signed in; the attacker page is another origin of the dashboard's own site (SAME_SITE_ORIGIN
  // differs only in its port, which SameSite ignores), as api.<domain> is to app.<domain> in
  // production, so SameSite=Lax lets its forged POST carry the session cookie
  await signIn(page, userFor(testInfo));
  const sessionCookie = await sessionCookiePair(page);

  // When
  const forged = await submitForgedLogout(page, SAME_SITE_ORIGIN);

  // Then: the premise holds (the browser sent the session cookie), so only the Origin check refused it
  expect(forged.cookies.includes(sessionCookie), 'the forged request carried the session cookie').toBe(true);
  await expectForbiddenAndStillSignedIn(page, forged, SAME_SITE_ORIGIN);
});

test('givenCrossSiteOriginForm_whenPostingLogout_thenNoSessionCookieAndForbiddenAndStillSignedIn', async ({
  page,
}, testInfo) => {
  // Given: signed in; the attacker page is another site (*.localhost hosts are distinct sites,
  // because localhost is a public suffix)
  await signIn(page, userFor(testInfo));
  const sessionCookie = await sessionCookiePair(page);

  // When
  const forged = await submitForgedLogout(page, CROSS_SITE_ORIGIN);

  // Then: SameSite=Lax withheld the session cookie, and the Origin check refused the request as well
  expect(forged.cookies.includes(sessionCookie), 'the forged request carried the session cookie').toBe(false);
  await expectForbiddenAndStillSignedIn(page, forged, CROSS_SITE_ORIGIN);
});

test('givenSignedOut_whenBackNavigation_thenRedirectedToLogin', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo));
  await signOut(page);

  // When: back to the protected page, which the browser may not show from its cache (no-store); it
  // ends at Keycloak's sign-in form
  await reachSignIn(page, () => page.goBack());

  // Then
  await expect(page.locator('#password')).toBeVisible();
  await expect(page.getByRole('heading', { name: PROTECTED_HEADING })).toHaveCount(0);
});

// ==================== LOOP BREAKER (backend phase with a mismatched audience) ====================

test(
  'givenBackend401AfterFreshLogin_whenPageRequested_thenErrorPageAndNoRedirectLoop',
  { tag: '@backend-401' },
  async ({ page }, testInfo) => {
    // Given: scripts/verify-dashboard-e2e.py restarted the backend with an audience that no dashboard
    // token carries, so every console call answers 401 (this test runs only in that phase)
    const authorizations: string[] = [];
    const sessionEnded: { url: string; status: number }[] = [];
    page.on('request', (request) => {
      if (request.url().startsWith(AUTHORIZATION_ENDPOINT)) {
        authorizations.push(request.url());
      }
    });
    page.on('response', (response) => {
      if (response.url().startsWith(`${DASHBOARD}/auth/session-ended`)) {
        sessionEnded.push({ url: response.url(), status: response.status() });
      }
    });

    // When
    await submitSignIn(page, userFor(testInfo));
    await page.waitForURL((url) => url.href.startsWith(`${DASHBOARD}/auth/session-ended`));
    await page.waitForLoadState('networkidle');

    // Then: one redirect to Keycloak (the sign-in itself), then the error page with the sign-out form
    expect(authorizations).toHaveLength(1);
    expect(sessionEnded).toHaveLength(1);
    expect(sessionEnded[0]?.status).toBe(200);
    const ended = new URL(sessionEnded[0]?.url ?? DASHBOARD);
    expect(ended.searchParams.get('returnTo')).toBe('/organizations');
    expect(ended.searchParams.get('fresh')).toBe('1');
    await expect(page.getByRole('heading', { name: 'We could not open your dashboard' })).toBeVisible();
    await expect(page.getByRole('button', { name: 'Sign out' })).toBeVisible();
    expect((await page.context().cookies(DASHBOARD)).map((cookie) => cookie.name)).not.toContain(SESSION_COOKIE);
  },
);

// ==================== ACCESS LOG ====================

test('givenCallbackCompleted_whenCaddyAccessLogRead_thenNoCodeOrStateValue', async ({ page }, testInfo) => {
  // Given: the callback URL of this sign-in, with Keycloak's code, state, session_state and iss, and
  // a marker header on every request of this page, so the log lines of this sign-in can be told
  // from those of the tests that run at the same time
  const marker = randomBytes(12).toString('hex');
  await page.setExtraHTTPHeaders({ 'X-HookRelay-E2E': marker });
  let callback: URL | undefined;
  page.on('request', (request) => {
    if (request.url().startsWith(`${DASHBOARD}/auth/callback?`)) {
      callback = new URL(request.url());
    }
  });
  await signIn(page, userFor(testInfo));
  const values = ['code', 'state', 'session_state'].map((name) => callback?.searchParams.get(name) ?? '');
  expect(values.every((value) => value.length >= 8), 'the callback carried code, state and session_state').toBe(true);
  const logFile = process.env['HOOKRELAY_E2E_CADDY_LOG'];
  expect(logFile, 'HOOKRELAY_E2E_CADDY_LOG names the file that receives Caddy\'s log').toBeTruthy();

  // When: Caddy's log once it holds both requests of this sign-in: the sign-in host's form post, whose
  // answer redirects to the callback with the code, and the callback itself. The harness replaces the
  // file atomically twice a second; a shared folder of Docker Desktop can show that as a moment
  // without the file, which is read as an empty log.
  const readLog = (): string => {
    try {
      return readFileSync(logFile ?? '', 'utf8');
    } catch (error) {
      if (error instanceof Error && 'code' in error && error.code === 'ENOENT') {
        return '';
      }
      throw error;
    }
  };
  const logged = (text: string, host: string, path: string): boolean =>
    text.split('\n').some((line) => line.includes(marker) && line.includes(`"host":"${host}"`) && line.includes(path));
  let log = '';
  await expect
    .poll(
      () => {
        log = readLog();
        return logged(log, 'auth.localhost', '/login-actions/authenticate') && logged(log, 'app.localhost', '/auth/callback');
      },
      { timeout: 20_000 },
    )
    .toBe(true);

  // Then
  for (const [index, value] of values.entries()) {
    expectSecretAbsent(log, value, `Caddy's log (callback parameter ${index + 1})`);
  }
  expectNoMatch(log, JWT_PATTERN, 'Caddy\'s log');
});
