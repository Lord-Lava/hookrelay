import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { handleLogout } from '#server/oidc/handlers.ts';
import { INVITE_COOKIE, LOGIN_COOKIE, SESSION_COOKIE } from '#server/session/cookies.ts';

import { browserRequest, CookieJar, DASHBOARD_ORIGIN, location, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// Sign-out of docs/FRONTEND_PLAN.md F.2 H.6 (`POST /auth/logout`).

let oidc: FakeOidc;
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  bff = testBff(oidc, { clock: new TestClock().now });
});

function logout(jar: CookieJar, headers: Record<string, string> = { origin: DASHBOARD_ORIGIN, 'sec-fetch-site': 'same-origin' }): Response {
  return handleLogout(browserRequest('/auth/logout', jar, { method: 'POST', headers }), bff);
}

function cleared(name: string): string {
  return `${name}=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0`;
}

// ==================== SIGN-OUT TESTS ====================

describe('sign-out', () => {
  test('givenSession_whenLoggedOut_thenSessionLoginAndInviteCookiesClearedAndEndSessionUrlHasPostLogoutSignedOut', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    jar.set(INVITE_COOKIE, 'I'.repeat(43));
    const idToken = oidc.issued.idTokens[0];

    // When
    const response = logout(jar);

    // Then
    assert.equal(response.status, 303);
    assert.deepEqual(response.headers.getSetCookie(), [cleared(SESSION_COOKIE), cleared(LOGIN_COOKIE), cleared(INVITE_COOKIE)]);
    const target = location(response);
    assert.equal(`${target.origin}${target.pathname}`, `${oidc.issuer}/protocol/openid-connect/logout`);
    assert.equal(target.searchParams.get('id_token_hint'), idToken);
    assert.equal(target.searchParams.get('post_logout_redirect_uri'), `${DASHBOARD_ORIGIN}/signed-out`);
    assert.equal(target.searchParams.get('client_id'), 'hookrelay-dashboard');
    assert.equal(bff.sessions.size, 0);
  });

  test('givenNoSession_whenLoggedOut_thenEndSessionUrlWithoutIdTokenHint', () => {
    // Given
    const jar = new CookieJar();

    // When
    const response = logout(jar);

    // Then
    assert.equal(response.status, 303);
    const target = location(response);
    assert.equal(target.searchParams.has('id_token_hint'), false);
    assert.equal(target.searchParams.get('post_logout_redirect_uri'), `${DASHBOARD_ORIGIN}/signed-out`);
  });

  const forgeries: ReadonlyArray<readonly [label: string, headers: Record<string, string>]> = [
    ['no Origin', {}],
    ['Origin null', { origin: 'null' }],
    // https://evil.localhost is not same-site with http://localhost:3001 (another scheme and host);
    // the request only claims to be, so neither header may let it through.
    ['foreign origin claiming Sec-Fetch-Site same-site', { origin: 'https://evil.localhost', 'sec-fetch-site': 'same-site' }],
  ];
  for (const [label, headers] of forgeries) {
    test(`givenForgedLogout_whenHandled_thenForbiddenAndSessionKept (${label})`, async () => {
      // Given
      const jar = new CookieJar();
      await signIn(bff, oidc, jar);

      // When
      const response = logout(jar, headers);

      // Then: the handler repeats the proxy's Origin check
      assert.equal(response.status, 403);
      assert.deepEqual(response.headers.getSetCookie(), []);
      assert.equal(bff.sessions.size, 1);
      assert.ok(jar.get(SESSION_COOKIE));
    });
  }
});
