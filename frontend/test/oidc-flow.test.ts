import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { handleCallback, handleLogin, handleLogout } from '#server/oidc/handlers.ts';
import { LOGIN_COOKIE, SESSION_COOKIE } from '#server/session/cookies.ts';
import { hashId } from '#server/session/store.ts';
import { REFRESH_RETRY_AFTER_MS } from '#server/session/verify.ts';

import {
  browserRequest,
  CookieJar,
  DASHBOARD_ORIGIN,
  location,
  sessionCookieOf,
  signIn,
  TestClock,
  testBff,
} from './support/bff.ts';
import { basicCredentials, startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The sign-in flow of docs/FRONTEND_PLAN.md F.2 H.2, H.3 and H.5 against the fake realm of
// test/support/fake-oidc.ts: real HTTP, real RS256 signatures and JWKS, openid-client unmodified.

const PROJECT = '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41';
const SESSION_ID = /^[A-Za-z0-9_-]{43}$/;

let oidc: FakeOidc;
let clock: TestClock;
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  clock = new TestClock();
  bff = testBff(oidc, { clock: clock.now });
});

function grantTypes(): (string | null)[] {
  return oidc.tokenRequests.map((request) => request.form.get('grant_type'));
}

// ==================== SIGN-IN TESTS ====================

describe('sign-in', () => {
  test('givenValidCallback_whenHandled_thenNewSessionCookieAndRedirectToReturnTo', async () => {
    // Given
    const jar = new CookieJar();
    const returnTo = `/projects/${PROJECT}/deliveries?status=DEAD_LETTERED`;

    // When
    const { login, callback } = await signIn(bff, oidc, jar, returnTo);

    // Then: the authorization request
    assert.equal(login.status, 303);
    const authorization = location(login);
    assert.equal(`${authorization.origin}${authorization.pathname}`, `${oidc.issuer}/protocol/openid-connect/auth`);
    const query = authorization.searchParams;
    assert.equal(query.get('response_type'), 'code');
    assert.equal(query.get('client_id'), 'hookrelay-dashboard');
    assert.equal(query.get('redirect_uri'), `${DASHBOARD_ORIGIN}/auth/callback`);
    assert.equal(query.get('scope'), 'openid email profile');
    assert.equal(query.get('code_challenge_method'), 'S256');
    assert.match(query.get('state') ?? '', SESSION_ID);
    assert.match(query.get('nonce') ?? '', SESSION_ID);
    assert.match(query.get('code_challenge') ?? '', SESSION_ID);
    const loginCookie = login.headers.getSetCookie().find((line) => line.startsWith(`${LOGIN_COOKIE}=`));
    assert.match(loginCookie ?? '', /^__Host-hr_login=[A-Za-z0-9_-]{43}; Path=\/; Secure; HttpOnly; SameSite=Lax; Max-Age=600$/);

    // Then: the callback
    assert.equal(callback.status, 303);
    assert.equal(location(callback).href, `${DASHBOARD_ORIGIN}${returnTo}`);
    const sessionCookie = callback.headers.getSetCookie().find((line) => line.startsWith(`${SESSION_COOKIE}=`));
    assert.match(sessionCookie ?? '', /^__Host-hr_session=[A-Za-z0-9_-]{43}; Path=\/; Secure; HttpOnly; SameSite=Lax$/);
    assert.ok(callback.headers.getSetCookie().includes(`${LOGIN_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0`));
    assert.equal(callback.headers.get('cache-control'), 'no-store');
    const session = bff.sessions.get(hashId(sessionCookieOf(callback) ?? ''));
    assert.ok(session);
    assert.equal(session.subject, oidc.subject);
    assert.equal(session.accessToken, oidc.issued.accessTokens[0]);
    assert.equal(session.refreshToken, oidc.issued.refreshTokens[0]);
    assert.equal(session.idToken, oidc.issued.idTokens[0]);
    assert.equal(session.accessTokenExpiresAt, clock.current + 300_000);
    assert.equal(session.refreshTokenExpiresAt, clock.current + 1_800_000);
    assert.equal(bff.sessions.size, 1);
    assert.equal(bff.transactions.size, 0);
  });

  test('givenTokenRequest_whenSent_thenClientSecretBasicAuthorizationHeaderAndCodeVerifier', async () => {
    // Given
    const jar = new CookieJar();

    // When
    const { login } = await signIn(bff, oidc, jar);

    // Then
    assert.equal(oidc.tokenRequests.length, 1);
    const [request] = oidc.tokenRequests;
    assert.ok(request);
    assert.equal(request.host, new URL(oidc.internalBaseUrl).host, 'the internal token endpoint');
    assert.deepEqual(basicCredentials(request.authorization), { id: oidc.clientId, secret: oidc.clientSecret });
    assert.equal(request.contentType, 'application/x-www-form-urlencoded;charset=UTF-8');
    assert.equal(request.cookie, undefined);
    assert.equal(request.form.get('grant_type'), 'authorization_code');
    assert.equal(request.form.get('redirect_uri'), `${DASHBOARD_ORIGIN}/auth/callback`);
    assert.equal(request.form.has('client_secret'), false);
    const verifier = request.form.get('code_verifier') ?? '';
    assert.match(verifier, /^[A-Za-z0-9._~-]{43,128}$/);
    const challenge = createHash('sha256').update(verifier).digest('base64url');
    assert.equal(location(login).searchParams.get('code_challenge'), challenge);
  });

  test('givenStateMismatch_whenCallbackHandled_thenRejectedAndNoSession', async () => {
    // Given
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);
    const callbackUrl = await oidc.authorize(location(login));
    callbackUrl.searchParams.set('state', 'A'.repeat(43));

    // When
    const callback = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);

    // Then
    assert.equal(callback.status, 400);
    assert.match(await callback.text(), /Sign-in expired, start again/);
    assert.equal(sessionCookieOf(callback), undefined);
    assert.equal(bff.sessions.size, 0);
    assert.deepEqual(grantTypes(), [], 'no code exchange');
  });

  const authorizationResponseIssuers: ReadonlyArray<readonly [name: string, issuer: string | null]> = [
    ['givenAuthorizationResponseWithoutIss_whenCallbackHandled_thenRejectedWithoutTokenRequest', null],
    ['givenAuthorizationResponseWithForeignIss_whenCallbackHandled_thenRejectedWithoutTokenRequest', 'https://auth.example.in/realms/hookrelay'],
  ];
  for (const [name, issuer] of authorizationResponseIssuers) {
    test(name, async () => {
      // Given: the RFC 9207 mix-up defence (ADR-037 note 1); the realm answers with this `iss`
      oidc.behaviour.authorizationResponseIssuer = issuer;
      const jar = new CookieJar();

      // When
      const { callback, callbackUrl } = await signIn(bff, oidc, jar);

      // Then
      assert.equal(callbackUrl.searchParams.get('iss'), issuer);
      assert.equal(callback.status, 400);
      assert.equal(sessionCookieOf(callback), undefined);
      assert.equal(bff.sessions.size, 0);
      assert.deepEqual(grantTypes(), [], 'no code exchange');
    });
  }

  test('givenErrorAnswerWithForeignState_whenCallbackHandled_thenExpiredPageWithoutErrorCode', async () => {
    // Given: a crafted callback link with an error parameter but not this transaction's state
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);

    // When
    const callback = await handleCallback(browserRequest('/auth/callback?error=access_denied&state=forged', jar), bff);

    // Then
    assert.equal(callback.status, 400);
    const page = await callback.text();
    assert.match(page, /Sign-in expired, start again/);
    assert.doesNotMatch(page, /access_denied/);
  });

  test('givenReusedLoginTransaction_whenCallbackHandledTwice_thenSecondRejected', async () => {
    // Given: a completed sign-in, and the login cookie and callback URL captured on the way
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);
    const loginCookie = jar.get(LOGIN_COOKIE) ?? '';
    const callbackUrl = await oidc.authorize(location(login));
    const replay = new CookieJar();
    replay.set(LOGIN_COOKIE, loginCookie);
    const first = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);
    assert.equal(first.status, 303);

    // When
    const second = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, replay), bff);

    // Then
    assert.equal(second.status, 400);
    assert.equal(sessionCookieOf(second), undefined);
    assert.equal(bff.sessions.size, 1);
    assert.deepEqual(grantTypes(), ['authorization_code'], 'the code is exchanged once');
  });

  test('givenWrongNonce_whenIdTokenValidated_thenRejected', async () => {
    // Given
    oidc.behaviour.nonceOverride = 'n'.repeat(43);
    const jar = new CookieJar();

    // When
    const { callback } = await signIn(bff, oidc, jar);

    // Then
    assert.equal(callback.status, 400);
    assert.equal(sessionCookieOf(callback), undefined);
    assert.equal(bff.sessions.size, 0);
    assert.deepEqual(grantTypes(), ['authorization_code']);
  });

  const invalidIdTokens: ReadonlyArray<readonly [name: string, change: (oidc: FakeOidc) => void]> = [
    ['givenIdTokenSignedByKeyOutsideJwks_whenValidated_thenRejected', (fake) => (fake.behaviour.foreignIdTokenKey = true)],
    ['givenIdTokenForAnotherAudience_whenValidated_thenRejected', (fake) => (fake.behaviour.idTokenAudience = 'hookrelay-api')],
    ['givenIdTokenOfAnotherIssuer_whenValidated_thenRejected', (fake) => (fake.behaviour.idTokenIssuer = 'https://auth.example.in/realms/hookrelay')],
    ['givenExpiredIdToken_whenValidated_thenRejected', (fake) => (fake.behaviour.idTokenSeconds = -120)],
  ];
  for (const [name, change] of invalidIdTokens) {
    test(name, async () => {
      // Given
      change(oidc);
      const jar = new CookieJar();

      // When
      const { callback } = await signIn(bff, oidc, jar);

      // Then
      assert.equal(callback.status, 400);
      assert.equal(sessionCookieOf(callback), undefined);
      assert.equal(bff.sessions.size, 0);
    });
  }

  test('givenValidIdToken_whenValidated_thenSignatureCheckedAgainstInternalJwks', async () => {
    // Given
    const jar = new CookieJar();

    // When
    const { callback } = await signIn(bff, oidc, jar);

    // Then: openid-client fetched the key set (non-repudiation checks) from the internal host
    assert.equal(callback.status, 303);
    assert.deepEqual(oidc.jwksRequests, [new URL(oidc.internalBaseUrl).host]);
  });

  test('givenExistingSessionCookie_whenLoginCompletes_thenOldSessionDeletedAndNewIdIssued', async () => {
    // Given: a live session, and in a second browser a cookie value planted before sign-in
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    const oldId = jar.get(SESSION_COOKIE) ?? '';
    const planted = new CookieJar();
    planted.set(SESSION_COOKIE, 'P'.repeat(43));

    // When
    const again = await signIn(bff, oidc, jar);
    const fixated = await signIn(bff, oidc, planted);

    // Then
    const newId = sessionCookieOf(again.callback) ?? '';
    assert.match(newId, SESSION_ID);
    assert.notEqual(newId, oldId);
    assert.equal(bff.sessions.get(hashId(oldId)), null);
    assert.ok(bff.sessions.get(hashId(newId)));
    assert.notEqual(sessionCookieOf(fixated.callback), 'P'.repeat(43));
    assert.equal(bff.sessions.get(hashId('P'.repeat(43))), null);
    assert.equal(bff.sessions.size, 2);
  });

  test('givenTokenEndpointUnreachable_whenCallbackHandled_then502SignInUnavailable', async () => {
    // Given
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);
    const callbackUrl = await oidc.authorize(location(login));
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const callback = await handleCallback(
      browserRequest(callbackUrl.pathname + callbackUrl.search, jar, { headers: { 'x-request-id': 'req-down-1' } }),
      bff,
    );

    // Then
    assert.equal(callback.status, 502);
    const page = await callback.text();
    assert.match(page, /Sign-in is unavailable/);
    assert.match(page, /Request ID: req-down-1/);
    assert.equal(sessionCookieOf(callback), undefined);
    assert.equal(bff.sessions.size, 0);
  });
});

// ==================== REFRESH TESTS ====================

describe('refresh', () => {
  test('givenConcurrentRequestsNeedingRefresh_whenVerified_thenOneRefreshGrant', async () => {
    // Given: 25 seconds of access-token life left, and a slow token endpoint
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    const cookie = jar.get(SESSION_COOKIE);
    clock.advance(275_000);
    oidc.behaviour.tokenDelayMs = 100;
    const context = { requestId: 'req-1', method: 'GET' };

    // When
    const results = await Promise.all(Array.from({ length: 5 }, () => bff.verifier.verify(cookie, context)));

    // Then
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token']);
    assert.equal(oidc.tokenRequests[1]?.form.get('refresh_token'), oidc.issued.refreshTokens[0]);
    for (const result of results) {
      assert.equal(result.kind, 'live');
      assert.equal(result.kind === 'live' ? result.session.accessToken : '', oidc.issued.accessTokens[1]);
    }
    const session = bff.sessions.get(hashId(cookie ?? ''));
    assert.equal(session?.refreshToken, oidc.issued.refreshTokens[1]);
    assert.equal(session?.accessTokenExpiresAt, clock.current + 300_000);
  });

  test('givenLogoutDuringRefresh_whenRefreshCompletes_thenRenderSessionEnded', async () => {
    // Given: a render that needs a refresh, and a sign-out in another tab while the grant is in flight
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(275_000);
    const rendering = bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-7', method: 'GET' });
    const logout = handleLogout(
      browserRequest('/auth/logout', jar, { method: 'POST', headers: { origin: DASHBOARD_ORIGIN, 'sec-fetch-site': 'same-origin' } }),
      bff,
    );
    assert.equal(logout.status, 303);

    // When
    const result = await rendering;

    // Then: the grant's tokens are not kept, and the render does not act as signed in
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token']);
    assert.equal(bff.sessions.size, 0);
  });

  test('givenInvalidGrantOnRefresh_whenVerified_thenSessionEnded', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(275_000);
    oidc.behaviour.refreshInvalidGrant = true;

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-2', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.equal(bff.sessions.size, 0);
    assert.equal(bff.counters.refreshFailures, 1);
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token']);
  });

  test('givenAccessTokenWithMoreThanThirtySecondsLeft_whenVerified_thenNoRefreshGrant', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(269_000);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-3', method: 'GET' });

    // Then
    assert.equal(result.kind, 'live');
    assert.deepEqual(grantTypes(), ['authorization_code']);
  });

  test('givenKeycloakUnreachableOnRefresh_whenAccessTokenStillValid_thenSessionKeptWithCurrentToken', async () => {
    // Given: 20 seconds left on the access token, and no answer from the token endpoint
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(280_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-5', method: 'GET' });

    // Then
    assert.equal(result.kind, 'live');
    assert.equal(result.kind === 'live' ? result.session.accessToken : '', oidc.issued.accessTokens[0]);
    assert.equal(bff.sessions.size, 1);
    assert.equal(bff.counters.refreshFailures, 1);
  });

  test('givenKeycloakUnreachableOnRefresh_whenAccessTokenExpired_thenUnavailableAndSessionKept', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-6', method: 'GET' });

    // Then: a result, not an exception (S-A1: an unhandled error rendered the 500 page)
    assert.deepEqual(result, { kind: 'unavailable' });
    assert.equal(bff.sessions.size, 1);
    assert.equal(bff.counters.refreshFailures, 1);
  });

  test('givenRefreshJustFoundKeycloakUnreachable_whenVerifiedAgainWithinTheRetryWindow_thenNoNewGrant', async () => {
    // Given: one failed refresh (S-A1: every console request waited about 5 s for its own attempt)
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;
    await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-7', method: 'GET' });
    clock.advance(REFRESH_RETRY_AFTER_MS - 1);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-8', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'unavailable' });
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token']);
    assert.equal(bff.sessions.size, 1);
  });

  test('givenKeycloakBackAfterTheRetryWindow_whenVerified_thenRefreshTokenRedeemedAndSessionLive', async () => {
    // Given: a failed refresh, then Keycloak answers again (its sessions survive a restart)
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;
    await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-9', method: 'GET' });
    oidc.behaviour.tokenEndpointDown = false;
    clock.advance(REFRESH_RETRY_AFTER_MS);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-10', method: 'GET' });

    // Then
    assert.equal(result.kind, 'live');
    assert.equal(result.kind === 'live' ? result.session.accessToken : '', oidc.issued.accessTokens[1]);
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token', 'refresh_token']);
  });

  test('givenTokenEndpointAnswersServerErrorWithOAuthBody_whenRefreshed_thenUnavailableAndSessionKept', async () => {
    // Given: Keycloak without its database (S-A2) answers the grant with a 5xx, which is no refusal
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenServerError = 500;

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-11', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'unavailable' });
    assert.equal(bff.sessions.size, 1);
  });

  test('givenTokenEndpointSlowerThanTheRefreshDeadline_whenRefreshed_thenUnavailableWithinTheDeadline', async () => {
    // Given: a token endpoint that answers after 3 s, and a refresh deadline of 0.3 s
    bff = testBff(oidc, { clock: clock.now, oidcTimeouts: { refreshTimeoutSeconds: 0.3 } });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenDelayMs = 3_000;
    const started = performance.now();

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-12', method: 'GET' });

    // Then
    const elapsedMs = performance.now() - started;
    assert.deepEqual(result, { kind: 'unavailable' });
    assert.ok(elapsedMs < 2_000, `the refresh took ${Math.round(elapsedMs)} ms`);
    assert.equal(bff.sessions.size, 1);
    await oidc.settled();
  });

  test('givenGrantCompletedByKeycloakAfterTheDeadline_whenRefreshedAfterThePause_thenSessionEnded', async () => {
    // Given: Keycloak rotates the refresh token but answers after the deadline (the accepted cost of
    // a short deadline: the kept refresh token is spent, so the user signs in again through SSO)
    bff = testBff(oidc, { clock: clock.now, oidcTimeouts: { refreshTimeoutSeconds: 0.2 } });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(301_000);
    oidc.behaviour.tokenDelayMs = 600;
    const late = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-13', method: 'GET' });
    await oidc.settled();
    delete oidc.behaviour.tokenDelayMs;
    clock.advance(REFRESH_RETRY_AFTER_MS);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-14', method: 'GET' });

    // Then
    assert.deepEqual(late, { kind: 'unavailable' });
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.equal(bff.sessions.size, 0);
  });

  test('givenRefreshesPausedBySessionA_whenSessionBWithExpiredTokenVerified_thenUnavailableWithoutAGrant', async () => {
    // Given: two sessions with expired access tokens; A's refresh finds Keycloak unreachable
    const first = new CookieJar();
    const second = new CookieJar();
    await signIn(bff, oidc, first);
    await signIn(bff, oidc, second);
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;
    await bff.verifier.verify(first.get(SESSION_COOKIE), { requestId: 'req-15', method: 'GET' });
    const grants = oidc.tokenRequests.length;

    // When
    const result = await bff.verifier.verify(second.get(SESSION_COOKIE), { requestId: 'req-16', method: 'GET' });

    // Then: the pause holds for every session, so B answers at once
    assert.deepEqual(result, { kind: 'unavailable' });
    assert.equal(oidc.tokenRequests.length, grants);
    assert.equal(bff.sessions.size, 2);
  });

  test('givenRefreshesPaused_whenSessionWithValidTokenInsideTheRefreshWindowVerified_thenLiveWithItsTokenWithoutAGrant', async () => {
    // Given: A's token expired; B's has 20 s left (inside the 30 s refresh window); A's refresh fails
    const first = new CookieJar();
    const second = new CookieJar();
    await signIn(bff, oidc, first);
    clock.advance(21_000);
    await signIn(bff, oidc, second);
    clock.advance(280_000);
    oidc.behaviour.tokenEndpointDown = true;
    await bff.verifier.verify(first.get(SESSION_COOKIE), { requestId: 'req-17', method: 'GET' });
    const grants = oidc.tokenRequests.length;

    // When
    const result = await bff.verifier.verify(second.get(SESSION_COOKIE), { requestId: 'req-18', method: 'GET' });

    // Then
    assert.equal(result.kind, 'live');
    assert.equal(result.kind === 'live' ? result.session.accessToken : '', oidc.issued.accessTokens[1]);
    assert.equal(oidc.tokenRequests.length, grants);
  });

  test('givenExpiredRefreshToken_whenVerified_thenSessionEndedWithoutGrant', async () => {
    // Given: idle sessions of 2 hours outlive Keycloak's 30-minute refresh token
    bff = testBff(oidc, { clock: clock.now }, { HOOKRELAY_SESSION_IDLE_SECONDS: '7200' });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(1_800_000);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-4', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.deepEqual(grantTypes(), ['authorization_code']);
  });
});

// ==================== SESSION TIMEOUT TESTS ====================

describe('session timeouts', () => {
  test('givenIdleTimeoutPassed_whenVerified_thenSessionEndedWithoutRefreshGrant', async () => {
    // Given: a 10-minute idle timeout, shorter than the refresh token's 30 minutes, so only the
    // idle timeout can end the session (with the absolute timeout wired in its place, it refreshes)
    bff = testBff(oidc, { clock: clock.now }, { HOOKRELAY_SESSION_IDLE_SECONDS: '600' });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    clock.advance(600_000);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-idle', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.deepEqual(grantTypes(), ['authorization_code']);
    assert.equal(bff.sessions.size, 0);
  });

  test('givenAbsoluteTimeoutPassed_whenVerifiedWhileActive_thenSessionEndedWithoutRefreshGrant', async () => {
    // Given: a one-hour absolute timeout and a two-hour idle timeout; the session is read every 20
    // minutes, each read refreshing the expired access token, so the refresh token stays valid and
    // only the absolute timeout can end the session
    bff = testBff(oidc, { clock: clock.now }, { HOOKRELAY_SESSION_IDLE_SECONDS: '7200', HOOKRELAY_SESSION_ABSOLUTE_SECONDS: '3600' });
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    for (const requestId of ['req-20min', 'req-40min']) {
      clock.advance(1_200_000);
      const read = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId, method: 'GET' });
      assert.equal(read.kind, 'live');
    }
    clock.advance(1_200_000);

    // When
    const result = await bff.verifier.verify(jar.get(SESSION_COOKIE), { requestId: 'req-absolute', method: 'GET' });

    // Then
    assert.deepEqual(result, { kind: 'ended', fresh: false });
    assert.deepEqual(grantTypes(), ['authorization_code', 'refresh_token', 'refresh_token']);
    assert.equal(bff.sessions.size, 0);
  });
});
