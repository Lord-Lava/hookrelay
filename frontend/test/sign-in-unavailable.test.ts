import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { handleSignInUnavailable } from '#server/oidc/handlers.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import { REFRESH_RETRY_AFTER_MS } from '#server/session/verify.ts';

import { browserRequest, CookieJar, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// `/auth/sign-in-unavailable` (game day 2026-12-14, S-A1, defect R9.2-GD2-CONSOLE-REFRESH): where a
// render sends the browser when the access token has expired and Keycloak cannot refresh it. The
// page only explains and offers to try again; it touches no session and no cookie, so the session
// is refreshed as soon as Keycloak answers again.

const RETURN_TO = '/projects/0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41/deliveries?status=DEAD_LETTERED&endpoint=all';
// The same page as the HTML attribute value: every `&` escaped.
const RETURN_TO_HREF = '/projects/0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41/deliveries?status=DEAD_LETTERED&amp;endpoint=all';

let oidc: FakeOidc;
let lines: string[];
let bff: Bff;

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  lines = [];
  bff = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) });
});

function unavailable(query: string, jar: CookieJar): Response {
  return handleSignInUnavailable(browserRequest(`/auth/sign-in-unavailable?${query}`, jar, { headers: { 'x-request-id': 'req-unavailable-1' } }), bff);
}

// ==================== ROUTE HANDLER TESTS ====================

describe('/auth/sign-in-unavailable', () => {
  test('givenSignedInUserDuringOutage_whenPageRequested_then503WithRetryAfterAndTryAgainLinkToReturnTo', async () => {
    // Given
    const jar = new CookieJar();
    await signIn(bff, oidc, jar);

    // When
    const response = unavailable(`returnTo=${encodeURIComponent(RETURN_TO)}`, jar);

    // Then: a defined answer with the wait; no cookie changes and the session stays for the retry
    assert.equal(response.status, 503);
    assert.equal(response.headers.get('retry-after'), String(REFRESH_RETRY_AFTER_MS / 1000));
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.equal(response.headers.get('location'), null);
    assert.deepEqual(response.headers.getSetCookie(), []);
    assert.equal(bff.sessions.size, 1);
    const page = await response.text();
    assert.match(page, /<h1>Sign-in is temporarily unavailable<\/h1>/);
    assert.match(page, /You are still signed in/);
    assert.match(page, /Request ID: req-unavailable-1/);
    assert.ok(page.includes(`<a href="${RETURN_TO_HREF}">Try again</a>`), 'Try again links to the page, its query escaped');
  });

  test('givenNoLiveSession_whenPageRequested_thenPageDoesNotClaimTheUserIsSignedIn', async () => {
    // Given: a crafted link opened without a session, or with a cookie that names none
    const jar = new CookieJar();
    jar.set(SESSION_COOKIE, 'D'.repeat(43));

    // When
    const page = await unavailable(`returnTo=${encodeURIComponent(RETURN_TO)}`, jar).text();

    // Then
    assert.doesNotMatch(page, /still signed in/);
    assert.match(page, /Try again in a few seconds/);
  });

  const foreignTargets: ReadonlyArray<readonly [name: string, query: string]> = [
    ['givenOtherOriginReturnTo_whenPageRequested_thenTryAgainLinksToDefaultPage', 'returnTo=https%3A%2F%2Fevil.example%2F'],
    ['givenProtocolRelativeReturnTo_whenPageRequested_thenTryAgainLinksToDefaultPage', 'returnTo=%2F%2Fevil.example'],
    ['givenNoReturnTo_whenPageRequested_thenTryAgainLinksToDefaultPage', ''],
  ];
  for (const [name, query] of foreignTargets) {
    test(name, async () => {
      // When
      const response = unavailable(query, new CookieJar());

      // Then
      assert.equal(response.status, 503);
      const page = await response.text();
      assert.ok(page.includes('<a href="/organizations">Try again</a>'));
      assert.ok(!page.includes('evil.example'));
    });
  }

  test('givenRequest_whenPageAnswered_thenOneLogLineWithRouteOutcomeAndStatusOnly', () => {
    // When
    unavailable(`returnTo=${encodeURIComponent(RETURN_TO)}`, new CookieJar());

    // Then
    assert.equal(lines.length, 1);
    const entry = JSON.parse(lines[0] ?? '{}') as Record<string, unknown>;
    assert.equal(entry['route'], '/auth/sign-in-unavailable');
    assert.equal(entry['outcome'], 'sign_in_unavailable');
    assert.equal(entry['status'], 503);
    assert.equal(entry['requestId'], 'req-unavailable-1');
    assert.ok(!(lines[0] ?? '').includes('DEAD_LETTERED'), 'no query string in the log');
  });
});
