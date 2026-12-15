import assert from 'node:assert/strict';
import { createServer } from 'node:net';
import type { AddressInfo } from 'node:net';
import { after, before, beforeEach, describe, test } from 'node:test';

import { isBackendError } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import { endForRender, loadCurrentUser, peekForRender, verifyForRender } from '#server/dal/render.ts';
import type { RenderRequest } from '#server/dal/render.ts';
import type { Environment } from '#server/config.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import type { Session } from '#server/session/store.ts';

import { CookieJar, signIn, TestClock, testBff } from './support/bff.ts';
import { FAKE_ME, startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The DAL's decisions without Next.js (src/server/dal/render.ts; docs/FRONTEND_PLAN.md section 5.3
// steps 3 and 5, F.2 H.5, H.7 and H.9), with the real backend client against a fake console API.

const RETURN_TO = '/projects/0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41/deliveries?status=DEAD_LETTERED';
const ENCODED_RETURN_TO = encodeURIComponent(RETURN_TO);

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let clock: TestClock;
let logLines: string[];
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

function bffWith(overrides: Environment = {}): Bff {
  return testBff(
    oidc,
    { clock: clock.now, write: (line) => logLines.push(line) },
    { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl, ...overrides },
  );
}

beforeEach(() => {
  oidc.reset();
  consoleApi.meStatus = 200;
  consoleApi.requests.length = 0;
  clock = new TestClock();
  logLines = [];
  bff = bffWith();
});

function renderRequest(sessionCookie: string | undefined): RenderRequest {
  return { sessionCookie, requestId: 'req-render-1', method: 'GET', returnTo: RETURN_TO };
}

async function signedIn(): Promise<{ readonly request: RenderRequest; readonly session: Session }> {
  const jar = new CookieJar();
  await signIn(bff, oidc, jar, RETURN_TO);
  const request = renderRequest(jar.get(SESSION_COOKIE));
  const verified = await verifyForRender(bff, request);
  assert.equal(verified.kind, 'ok');
  return { request, session: verified.kind === 'ok' ? verified.value : assert.fail('not signed in') };
}

function loggedOutcomes(): unknown[] {
  return logLines.map((line) => (JSON.parse(line) as { outcome?: unknown }).outcome);
}

// ==================== VERIFY TESTS ====================

describe('verifyForRender', () => {
  test('givenNoSessionCookie_whenVerifiedForRender_thenRedirectToLoginWithReturnTo', async () => {
    // When
    const verified = await verifyForRender(bff, renderRequest(undefined));

    // Then
    assert.deepEqual(verified, { kind: 'redirect', location: `/auth/login?returnTo=${ENCODED_RETURN_TO}` });
  });

  test('givenCookieNamingNoSession_whenVerifiedForRender_thenRedirectToSessionEndedWithoutFresh', async () => {
    // When: for example after a restart of the BFF
    const verified = await verifyForRender(bff, renderRequest('D'.repeat(43)));

    // Then
    assert.deepEqual(verified, { kind: 'redirect', location: `/auth/session-ended?returnTo=${ENCODED_RETURN_TO}` });
  });

  test('givenKeycloakUnreachableWithExpiredAccessToken_whenVerifiedForRender_thenRedirectToSignInUnavailableAndSessionKept', async () => {
    // Given: S-A1, Keycloak stopped after the access token expired
    const { request } = await signedIn();
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const verified = await verifyForRender(bff, request);

    // Then: the page asks to wait and try again instead of the 500 error page
    assert.deepEqual(verified, { kind: 'redirect', location: `/auth/sign-in-unavailable?returnTo=${ENCODED_RETURN_TO}` });
    assert.equal(bff.sessions.size, 1);
  });
});

describe('peekForRender', () => {
  test('givenNoSessionCookie_whenPeekedForRender_thenNoSession', async () => {
    // When
    const peeked = await peekForRender(bff, renderRequest(undefined));

    // Then
    assert.equal(peeked, null);
  });

  test('givenLiveSession_whenPeekedForRender_thenSession', async () => {
    // Given
    const { request, session } = await signedIn();

    // When
    const peeked = await peekForRender(bff, request);

    // Then
    assert.deepEqual(peeked, session);
  });

  test('givenKeycloakUnreachableWithExpiredAccessToken_whenPeekedForRender_thenNoSessionWithoutRedirectAndSessionKept', async () => {
    // Given: the invitation page of a signed-in user during S-A1; a redirect would carry the
    // invitation token in the URL fragment to the target page
    const { request } = await signedIn();
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const peeked = await peekForRender(bff, request);

    // Then
    assert.equal(peeked, null);
    assert.equal(bff.sessions.size, 1);
  });
});

// ==================== CONSOLE CALL TESTS ====================

describe('loadCurrentUser', () => {
  test('givenLiveSession_whenCurrentUserLoaded_thenDisplayDtoFromConsoleWithBearerAndNoCookie', async () => {
    // Given
    const { request, session } = await signedIn();

    // When
    const rendered = await loadCurrentUser(bff, request, session);

    // Then
    assert.deepEqual(rendered, {
      kind: 'ok',
      value: {
        id: FAKE_ME.id,
        email: FAKE_ME.email,
        emailVerified: true,
        displayName: FAKE_ME.displayName,
        memberships: [],
      },
    });
    assert.deepEqual(consoleApi.requests, [
      { method: 'GET', url: '/v1/console/me', authorization: `Bearer ${session.accessToken}`, cookie: undefined, body: '' },
    ]);
  });

  const sessionAges: ReadonlyArray<readonly [name: string, ageMs: number, query: string]> = [
    ['givenConsole401ToFreshSession_whenCurrentUserLoaded_thenSessionDeletedAndRedirectWithFresh', 5_000, '&fresh=1'],
    ['givenConsole401ToOlderSession_whenCurrentUserLoaded_thenSessionDeletedAndRedirectWithoutFresh', 120_000, ''],
  ];
  for (const [name, ageMs, query] of sessionAges) {
    test(name, async () => {
      // Given: every console call answers 401
      const { request, session } = await signedIn();
      clock.advance(ageMs);
      consoleApi.meStatus = 401;

      // When
      const rendered = await loadCurrentUser(bff, request, session);

      // Then
      assert.deepEqual(rendered, { kind: 'redirect', location: `/auth/session-ended?returnTo=${ENCODED_RETURN_TO}${query}` });
      assert.equal(bff.sessions.size, 0);
      assert.equal(loggedOutcomes().at(-1), 'session_ended');
    });
  }

  test('givenConsoleProblem_whenCurrentUserLoaded_thenBackendErrorLoggedAndSessionKept', async () => {
    // Given
    const { request, session } = await signedIn();
    consoleApi.meStatus = 503;

    // When / Then
    await assert.rejects(loadCurrentUser(bff, request, session), { message: 'The console API answered 503' });
    assert.equal(bff.sessions.size, 1);
    const last = JSON.parse(logLines.at(-1) ?? '{}') as Record<string, unknown>;
    assert.equal(last['outcome'], 'backend_error');
    assert.equal(last['status'], 503);
  });

  test('givenConsoleUnreachable_whenCurrentUserLoaded_thenBackendErrorPropagatesAndSessionKept', async () => {
    // Given: a port that nothing listens on
    const probe = createServer();
    await new Promise<void>((resolve) => probe.listen(0, '127.0.0.1', resolve));
    const { port } = probe.address() as AddressInfo;
    await new Promise((resolve) => probe.close(resolve));
    bff = bffWith({ HOOKRELAY_BACKEND_INTERNAL_URL: `http://localhost:${port}` });
    const { request, session } = await signedIn();

    // When / Then
    await assert.rejects(
      loadCurrentUser(bff, request, session),
      (error: unknown) => isBackendError(error) && error.failure === 'unavailable',
    );
    assert.equal(bff.sessions.size, 1);
  });
});

// ==================== SESSION END TESTS ====================

describe('endForRender', () => {
  test('givenExplicitPath_whenEndedForRender_thenSessionDeletedAndRedirectReturnsToThatPath', async () => {
    // Given
    const { request } = await signedIn();

    // When
    const rendered = endForRender(bff, request, '/organizations');

    // Then
    assert.deepEqual(rendered, { kind: 'redirect', location: '/auth/session-ended?returnTo=%2Forganizations&fresh=1' });
    assert.equal(bff.sessions.size, 0);
  });

  test('givenNoSessionCookie_whenEndedForRender_thenRedirectWithoutFresh', () => {
    // When
    const rendered = endForRender(bff, renderRequest(undefined));

    // Then
    assert.deepEqual(rendered, { kind: 'redirect', location: `/auth/session-ended?returnTo=${ENCODED_RETURN_TO}` });
    assert.deepEqual(loggedOutcomes(), ['session_ended']);
  });
});
