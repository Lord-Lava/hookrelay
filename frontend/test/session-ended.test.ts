import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { loadCurrentUser, verifyForRender } from '#server/dal/render.ts';
import { handleCallback, handleLogin, handleSessionEnded } from '#server/oidc/handlers.ts';
import { validateReturnTo } from '#server/security/return-to.ts';
import { ENDED_COOKIE, SESSION_COOKIE } from '#server/session/cookies.ts';

import { browserRequest, CookieJar, DASHBOARD_ORIGIN, location, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The session end and loop breaker of docs/FRONTEND_PLAN.md F.2 H.9 (`/auth/session-ended`).

const CLEAR_SESSION = `${SESSION_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0`;

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let clock: TestClock;
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

function consoleBff(overrides: Record<string, string> = {}): Bff {
  return testBff(oidc, { clock: clock.now }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl, ...overrides });
}

beforeEach(() => {
  oidc.reset();
  consoleApi.meStatus = 200;
  consoleApi.requests.length = 0;
  clock = new TestClock();
  bff = consoleBff();
});

function sessionEnded(query: string, jar: CookieJar): Response {
  return handleSessionEnded(browserRequest(`/auth/session-ended?${query}`, jar), bff);
}

// ==================== ROUTE HANDLER TESTS ====================

describe('/auth/session-ended', () => {
  test('givenLiveSessionCookie_whenSessionEndedRequested_thenNothingClearedAndRedirectToReturnTo', async () => {
    // Given: a crafted link that a signed-in user follows
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);

    // When
    const response = sessionEnded('returnTo=%2Forganizations%3Ftab%3Dall&fresh=1', jar);

    // Then
    assert.equal(response.status, 303);
    assert.equal(location(response).href, `${DASHBOARD_ORIGIN}/organizations?tab=all`);
    assert.deepEqual(response.headers.getSetCookie(), []);
    assert.equal(bff.sessions.size, 1);
  });

  test('givenDeadSessionCookie_whenSessionEndedRequested_thenCookieClearedAndRedirectToLogin', () => {
    // Given: a cookie whose session the store no longer holds (for example after a restart)
    const jar = new CookieJar();
    jar.set(SESSION_COOKIE, 'D'.repeat(43));

    // When
    const response = sessionEnded('returnTo=%2Fprojects%2Fx', jar);

    // Then
    assert.equal(response.status, 303);
    const target = location(response);
    assert.equal(`${target.origin}${target.pathname}`, `${DASHBOARD_ORIGIN}/auth/login`);
    assert.equal(target.searchParams.get('returnTo'), '/projects/x');
    assert.deepEqual(response.headers.getSetCookie(), [
      CLEAR_SESSION,
      `${ENDED_COOKIE}=1; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=60`,
    ]);
  });

  test('givenFreshFlag_whenSessionEndedRequested_thenErrorPageAndNoRedirect', async () => {
    // Given
    const jar = new CookieJar();
    jar.set(SESSION_COOKIE, 'D'.repeat(43));

    // When
    const response = handleSessionEnded(
      browserRequest('/auth/session-ended?returnTo=%2Forganizations&fresh=1', jar, { headers: { 'x-request-id': 'req-loop-1' } }),
      bff,
    );

    // Then
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('location'), null);
    assert.deepEqual(response.headers.getSetCookie(), [CLEAR_SESSION]);
    const page = await response.text();
    assert.match(page, /We could not open your dashboard/);
    assert.match(page, /Request ID: req-loop-1/);
    assert.match(page, /<a href="\/auth\/login">Try again<\/a>/);
    assert.match(page, /<form method="post" action="\/auth\/logout"><button type="submit">Sign out<\/button><\/form>/);
    assert.doesNotMatch(page, /<script/i);
  });

  test('givenEndedMarkerPresent_whenSessionEndedRequestedAgain_thenErrorPageAndNoRedirect', async () => {
    // Given: the marker of a session end less than 60 seconds ago
    const jar = new CookieJar();
    const first = sessionEnded('returnTo=%2Forganizations', jar);
    jar.apply(first);
    assert.equal(jar.get(ENDED_COOKIE), '1');

    // When
    const second = sessionEnded('returnTo=%2Forganizations', jar);

    // Then
    assert.equal(second.status, 200);
    assert.equal(second.headers.get('location'), null);
    assert.match(await second.text(), /We could not open your dashboard/);
  });

  test('givenCraftedReturnTo_whenSessionEndedRequested_thenRedirectStaysOnDashboard', () => {
    // Given
    const jar = new CookieJar();

    // When
    const response = sessionEnded('returnTo=%2F%2Fevil.example%2Fphish', jar);

    // Then
    assert.equal(location(response).searchParams.get('returnTo'), '/organizations');
  });
});

// ==================== LOOP BREAKER TESTS ====================

/**
 * A browser that follows the BFF's automatic redirects while every console call answers 401 (a
 * user in DELETION_PENDING, deactivated in HookRelay, or an audience misconfiguration). A page
 * render is what the `(dashboard)` layout's `getCurrentUser()` does without Next.js: the DAL's
 * `verifyForRender`, then `GET /v1/console/me` through the real backend client and the fake console
 * API, whose 401 the DAL turns into the session end of `endSessionForRender`.
 */
async function followRedirects(startPath: string, jar: CookieJar): Promise<{ logins: number; final: Response }> {
  consoleApi.meStatus = 401;
  let path = startPath;
  let logins = 0;
  for (let hop = 0; hop < 20; hop += 1) {
    const url = new URL(path, DASHBOARD_ORIGIN);
    if (url.pathname === '/auth/login') {
      logins += 1;
      const login = await handleLogin(browserRequest(path, jar), bff);
      jar.apply(login);
      const callbackUrl = await oidc.authorize(location(login));
      const callback = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);
      jar.apply(callback);
      path = location(callback).pathname + location(callback).search;
    } else if (url.pathname === '/auth/session-ended') {
      const response = handleSessionEnded(browserRequest(path, jar), bff);
      jar.apply(response);
      if (response.status !== 303) {
        return { logins, final: response };
      }
      path = location(response).pathname + location(response).search;
    } else {
      // A protected page: the (dashboard) layout's getCurrentUser().
      const request = {
        sessionCookie: jar.get(SESSION_COOKIE),
        requestId: 'loop',
        method: 'GET',
        returnTo: validateReturnTo(path, DASHBOARD_ORIGIN),
      };
      const verified = await verifyForRender(bff, request);
      const rendered = verified.kind === 'ok' ? await loadCurrentUser(bff, request, verified.value) : verified;
      assert.equal(rendered.kind, 'redirect', 'the console answers 401, so no page renders');
      path = rendered.kind === 'redirect' ? rendered.location : '';
    }
  }
  assert.fail(`redirect loop: still redirecting after 20 hops (${logins} sign-ins)`);
}

describe('loop breaker', () => {
  test('givenPersistentBackend401AfterFreshLogin_whenPageRequested_thenErrorPageAfterOneSignIn', async () => {
    // Given: a signed-in user whose every console call answers 401
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);

    // When
    const { logins, final } = await followRedirects('/organizations', jar);

    // Then: the session was seconds old, so the first session end shows the page
    assert.equal(logins, 0);
    assert.equal(final.status, 200);
    assert.match(await final.text(), /We could not open your dashboard/);
    assert.deepEqual(
      consoleApi.requests.map((request) => request.url),
      ['/v1/console/me'],
    );
  });

  test('givenPersistentBackend401OnOlderSession_whenPageRequested_thenAtMostOneAutomaticSignInWithin60Seconds', async () => {
    // Given: a session older than 60 seconds
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(5 * 60_000);

    // When
    const { logins, final } = await followRedirects('/organizations', jar);

    // Then: one silent sign-in through Keycloak's SSO session, then the error page
    assert.equal(logins, 1);
    assert.equal(final.status, 200);
    assert.equal(jar.get(SESSION_COOKIE), undefined);
    assert.equal(consoleApi.requests.length, 2, 'one console 401 before and one after the sign-in');
    assert.equal(bff.sessions.size, 0);
  });

  test('givenDeadCookieAndPersistentBackend401_whenPageReloaded_thenEveryNavigationStopsAfterOneSignIn', async () => {
    // Given: a cookie that names no session (the BFF restarted)
    const jar = new CookieJar();
    jar.set(SESSION_COOKIE, 'R'.repeat(43));

    // When: the first navigation, then two reloads by the user within the minute
    const runs = [];
    for (let navigation = 0; navigation < 3; navigation += 1) {
      runs.push(await followRedirects('/organizations', jar));
      clock.advance(10_000);
    }

    // Then: no navigation signs in automatically more than once before the error page
    assert.deepEqual(
      runs.map((run) => [run.logins, run.final.status]),
      [
        [1, 200],
        [1, 200],
        [1, 200],
      ],
    );
  });

  test('givenEvictedFreshSession_whenEndedMarkerPresent_thenErrorPageWithoutSecondSignIn', async () => {
    // Given: a store so small that the new session is gone before the page renders, so the
    // render cannot tell that it was fresh; only the 60-second marker can stop the loop. The
    // fillers are 100 users, because one subject holds at most 10 sessions
    bff = consoleBff({ HOOKRELAY_SESSION_MAX_ENTRIES: '100' });
    const jar = new CookieJar();
    jar.set(SESSION_COOKIE, 'E'.repeat(43));
    const evict = (): void => {
      for (let filler = 0; filler < 100; filler += 1) {
        bff.sessions.create({
          subject: `filler-${filler}`,
          accessToken: 'a',
          accessTokenExpiresAt: Number.MAX_SAFE_INTEGER,
          refreshToken: 'r',
          refreshTokenExpiresAt: Number.MAX_SAFE_INTEGER,
          idToken: 'i',
        });
      }
    };
    const first = sessionEnded('returnTo=%2Forganizations', jar);
    jar.apply(first);
    await signIn(bff, oidc, jar);
    evict();

    // When: the page finds no session and goes to /auth/session-ended without fresh=1
    const verified = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'evicted', method: 'GET' });
    assert.deepEqual(verified, { kind: 'ended', fresh: false });
    const second = sessionEnded('returnTo=%2Forganizations', jar);

    // Then
    assert.equal(second.status, 200);
    assert.equal(second.headers.get('location'), null);
  });
});
