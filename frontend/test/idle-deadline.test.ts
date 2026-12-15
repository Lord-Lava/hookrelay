import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';
import { extendIdleDeadline, readIdleDeadline } from '#server/session/idle.ts';
import { hashId } from '#server/session/store.ts';

import { CookieJar, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The server half of the idle warning (docs/FRONTEND_PLAN.md F.9 H, I and M.3): getIdleDeadline()
// reads without touching or refreshing, extendSession() touches without the throttle, and neither
// can move the absolute deadline. A real Bff over the fake realm with a clock the test moves.

const MINUTE = 60_000;
const CONTEXT = { requestId: 'req-idle-1', method: 'POST' };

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
  // The shortest absolute timeout the configuration admits, with the default 30-minute idle timeout.
  bff = testBff(oidc, { clock: clock.now }, { HOOKRELAY_SESSION_ABSOLUTE_SECONDS: '3600' });
});

async function signedIn(): Promise<string> {
  const jar = new CookieJar();
  await signIn(bff, oidc, jar);
  const cookie = jar.get(SESSION_COOKIE);
  assert.ok(cookie);
  return cookie;
}

function grantCount(): number {
  return oidc.tokenRequests.length;
}

// ==================== READ TESTS ====================

describe('getIdleDeadline', () => {
  test('givenLiveSession_whenDeadlineRead_thenServerDurationAndNoTouchOrRefresh', async () => {
    // Given: ten minutes after sign-in, with the access token expired (it lives five minutes)
    const cookie = await signedIn();
    const session = bff.sessions.get(hashId(cookie));
    clock.advance(10 * MINUTE);
    const grants = grantCount();

    // When
    const deadline = readIdleDeadline(bff.sessions, cookie);

    // Then: 20 minutes of the idle timeout remain; nothing was touched or refreshed
    assert.deepEqual(deadline, { session: 'live', remainingMs: 20 * MINUTE, limit: 'idle' });
    assert.equal(session?.lastSeenAt, session?.createdAt);
    assert.equal(grantCount(), grants);
    assert.deepEqual(readIdleDeadline(bff.sessions, cookie), deadline);
  });

  test('givenMissingMalformedOrUnknownCookie_whenDeadlineRead_thenEnded', () => {
    for (const cookie of [undefined, '', 'not-an-issued-id', 'A'.repeat(43)]) {
      assert.deepEqual(readIdleDeadline(bff.sessions, cookie), { session: 'ended' }, String(cookie));
    }
  });

  test('givenIdleTimeoutReached_whenDeadlineRead_thenEnded', async () => {
    // Given
    const cookie = await signedIn();
    clock.advance(30 * MINUTE);

    // When / Then
    assert.deepEqual(readIdleDeadline(bff.sessions, cookie), { session: 'ended' });
  });
});

// ==================== EXTEND TESTS ====================

describe('extendSession', () => {
  test('givenIdleSession_whenExtended_thenTouchedWithoutThrottleAndFullIdleRemains', async () => {
    // Given: 20 seconds after sign-in (inside the 60-second throttle of an ordinary read)
    const cookie = await signedIn();
    const session = bff.sessions.get(hashId(cookie));
    clock.advance(20_000);

    // When
    const { deadline, subject } = await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);

    // Then
    assert.deepEqual(deadline, { session: 'live', remainingMs: 30 * MINUTE, limit: 'idle' });
    assert.equal(subject, session?.subject);
    assert.equal(session?.lastSeenAt, clock.current);
  });

  test('givenAccessTokenDue_whenExtended_thenSessionVerifiedWithARefreshGrant', async () => {
    // Given: ten minutes after sign-in, past the five-minute access token
    const cookie = await signedIn();
    clock.advance(10 * MINUTE);
    const grants = grantCount();

    // When
    const { deadline } = await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);

    // Then: the extension verified the session as every request does, refreshing the token once
    assert.equal(grantCount(), grants + 1);
    assert.deepEqual(deadline, { session: 'live', remainingMs: 30 * MINUTE, limit: 'idle' });
  });

  test('givenKeycloakUnreachableWithExpiredAccessToken_whenExtended_thenSessionKeptTouchedAndLive', async () => {
    // Given: ten minutes after sign-in, Keycloak stopped (S-A1); the BFF keeps the session for when it is back
    const cookie = await signedIn();
    const subject = bff.sessions.get(hashId(cookie))?.subject;
    clock.advance(10 * MINUTE);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const extended = await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);

    // Then: "Stay signed in" still answers, without an unhandled error
    assert.deepEqual(extended, { deadline: { session: 'live', remainingMs: 30 * MINUTE, limit: 'idle' }, subject });
    assert.equal(bff.sessions.size, 1);
  });

  test('givenIdleDeadlineBeyondAbsoluteExpiry_whenExtended_thenAbsoluteDeadlineNotPostponed', async () => {
    // Given: extended at 25 minutes (refreshing the expired access token); at 54 minutes the idle
    // deadline after another extension (84 minutes) lies beyond the absolute one (60 minutes)
    const cookie = await signedIn();
    clock.advance(25 * MINUTE);
    assert.equal((await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT)).deadline.session, 'live');
    clock.advance(29 * MINUTE);

    // When
    const { deadline } = await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);

    // Then: six minutes, at the absolute limit, and a read agrees
    assert.deepEqual(deadline, { session: 'live', remainingMs: 6 * MINUTE, limit: 'absolute' });
    assert.deepEqual(readIdleDeadline(bff.sessions, cookie), deadline);
  });

  test('givenAbsoluteTimeoutReached_whenExtended_thenEndedAndSessionGone', async () => {
    // Given
    const cookie = await signedIn();
    for (let step = 0; step < 2; step += 1) {
      clock.advance(25 * MINUTE);
      await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);
    }
    clock.advance(10 * MINUTE);

    // When
    const { deadline, subject } = await extendIdleDeadline(bff.verifier, bff.sessions, cookie, CONTEXT);

    // Then
    assert.deepEqual(deadline, { session: 'ended' });
    assert.equal(subject, undefined);
    assert.equal(bff.sessions.size, 0);
  });

  test('givenNoSessionCookie_whenExtended_thenEndedWithoutGrant', async () => {
    // Given
    const grants = grantCount();

    // When
    const { deadline } = await extendIdleDeadline(bff.verifier, bff.sessions, undefined, CONTEXT);

    // Then
    assert.deepEqual(deadline, { session: 'ended' });
    assert.equal(grantCount(), grants);
  });
});
