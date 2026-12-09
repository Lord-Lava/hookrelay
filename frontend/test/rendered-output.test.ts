import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { consoleMeSchema } from '#server/backend/schemas.ts';
import type { Bff } from '#server/bff.ts';
import { toCurrentUser } from '#server/dal/current-user.ts';
import { handleCallback, handleLogin, handleSessionEnded } from '#server/oidc/handlers.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import { hashId } from '#server/session/store.ts';

import { browserRequest, CookieJar, location, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// Token isolation (docs/FRONTEND_PLAN.md section 5.4, F.2 M.2): no token, secret or session ID in
// any page the BFF renders itself, and only display fields in the DTO that pages receive.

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

function secretsOf(jar: CookieJar): string[] {
  return [
    oidc.clientSecret,
    ...oidc.issued.accessTokens,
    ...oidc.issued.refreshTokens,
    ...oidc.issued.idTokens,
    ...oidc.issued.codes,
    jar.get(SESSION_COOKIE) ?? 'no-session-cookie',
  ];
}

function assertFree(html: string, secrets: readonly string[]): void {
  for (const secret of secrets) {
    assert.ok(!html.includes(secret), `the page contains ${secret.slice(0, 6)}…`);
  }
  assert.doesNotMatch(html, /eyJ[A-Za-z0-9_-]+\.eyJ/, 'a JWT');
  assert.doesNotMatch(html, /<script|<style|\sstyle=|\son[a-z]+=/i, 'script, style or event handler');
}

// ==================== ROUTE HANDLER PAGES ====================

describe('pages rendered by the BFF', () => {
  test('givenSignedInUser_whenEveryBffPageRendered_thenNoTokenSecretOrSessionIdInHtml', async () => {
    // Given: a session, then every HTML answer of the route handlers
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);
    const pages: Response[] = [];
    pages.push(await handleCallback(browserRequest('/auth/callback?code=x&state=y', jar), bff));
    const other = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', other), bff);
    other.apply(login);
    const keycloakError = await oidc.authorize(location(login));
    keycloakError.searchParams.set('error', 'access_denied');
    pages.push(await handleCallback(browserRequest(keycloakError.pathname + keycloakError.search, other), bff));
    const loopJar = new CookieJar();
    loopJar.set(SESSION_COOKIE, jar.get(SESSION_COOKIE) ?? '');
    bff.sessions.remove(hashId(jar.get(SESSION_COOKIE) ?? ''));
    pages.push(handleSessionEnded(browserRequest('/auth/session-ended?returnTo=%2Forganizations&fresh=1', loopJar), bff));

    // When
    const html = await Promise.all(pages.map((page) => page.text()));

    // Then
    assert.deepEqual(
      pages.map((page) => [page.status, page.headers.get('content-type'), page.headers.get('cache-control')]),
      [
        [400, 'text/html; charset=utf-8', 'no-store'],
        [400, 'text/html; charset=utf-8', 'no-store'],
        [200, 'text/html; charset=utf-8', 'no-store'],
      ],
    );
    assert.match(html[1] ?? '', /error code access_denied/);
    for (const page of html) {
      assertFree(page, secretsOf(jar));
    }
  });

  test('givenHtmlInKeycloakErrorParameter_whenCallbackRendered_thenCodeReplacedNotEchoed', async () => {
    // Given: a crafted callback carrying markup in the error parameter
    const jar = new CookieJar();
    const login = await handleLogin(browserRequest('/auth/login', jar), bff);
    jar.apply(login);
    const callbackUrl = await oidc.authorize(location(login));
    callbackUrl.searchParams.set('error', '<img src=x onerror=alert(1)>');

    // When
    const html = await (await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff)).text();

    // Then
    assert.match(html, /error code unknown_error/);
    assert.doesNotMatch(html, /<img|onerror/);
  });
});

// ==================== DTO TESTS ====================

describe('display DTO', () => {
  test('givenConsoleMeWithExtraFields_whenMappedToCurrentUser_thenOnlyDisplayFields', () => {
    // Given: a backend answer with a field the contract does not have
    const me = consoleMeSchema.parse({
      id: 'f3b9c1d2-5e6a-4b7c-8d9e-0a1b2c3d4e5f',
      email: 'ada@example.in',
      emailVerified: true,
      displayName: 'Ada',
      memberships: [{ organizationId: '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41', organizationName: 'Acme', role: 'admin', extra: 1 }],
      accessToken: 'eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.sig',
    });

    // When
    const user = toCurrentUser(me);

    // Then
    assert.deepEqual(JSON.parse(JSON.stringify(user)), {
      id: 'f3b9c1d2-5e6a-4b7c-8d9e-0a1b2c3d4e5f',
      email: 'ada@example.in',
      emailVerified: true,
      displayName: 'Ada',
      memberships: [{ organizationId: '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41', organizationName: 'Acme', role: 'admin' }],
    });
  });
});
