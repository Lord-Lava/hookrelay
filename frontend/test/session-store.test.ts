import assert from 'node:assert/strict';
import { inspect } from 'node:util';
import { describe, test } from 'node:test';

import { hashId, SessionStore } from '#server/session/store.ts';
import type { NewSession } from '#server/session/store.ts';

import { TestClock } from './support/bff.ts';

// The bounded in-memory session store of docs/FRONTEND_PLAN.md F.2 H.4.

const MINUTE = 60_000;

function newSession(subject = 'f3b9c1d2-5e6a-4b7c-8d9e-0a1b2c3d4e5f'): NewSession {
  return {
    subject,
    accessToken: 'access-token-value',
    accessTokenExpiresAt: Number.MAX_SAFE_INTEGER,
    refreshToken: 'refresh-token-value',
    refreshTokenExpiresAt: Number.MAX_SAFE_INTEGER,
    idToken: 'id-token-value',
  };
}

function store(clock: TestClock, maxEntries = 100): SessionStore {
  return new SessionStore({ clock: clock.now, maxEntries, idleSeconds: 1_800, absoluteSeconds: 43_200 });
}

// ==================== BOUND AND EVICTION TESTS ====================

describe('bound', () => {
  test('givenMaxEntriesReached_whenSessionAdded_thenOldestEvicted', () => {
    // Given: three sessions in a store of three; the first is read, so the second is the oldest
    const clock = new TestClock();
    const sessions = store(clock, 3);
    const first = sessions.create(newSession());
    const second = sessions.create(newSession());
    const third = sessions.create(newSession());
    sessions.get(first.session.idHash);

    // When
    const fourth = sessions.create(newSession());

    // Then
    assert.equal(sessions.size, 3);
    assert.equal(sessions.get(second.session.idHash), null);
    for (const kept of [first, third, fourth]) {
      assert.ok(sessions.get(kept.session.idHash));
    }
  });

  test('givenCreatedSession_whenInspected_thenKeyedByHashAndTokensHidden', () => {
    // Given
    const sessions = store(new TestClock());

    // When
    const { id, session } = sessions.create(newSession());

    // Then
    assert.match(id, /^[A-Za-z0-9_-]{43}$/);
    assert.equal(session.idHash, hashId(id));
    assert.notEqual(session.idHash, id);
    for (const rendering of [JSON.stringify(session), JSON.stringify({ ...session }), inspect(session), String(session)]) {
      assert.doesNotMatch(rendering, /token-value/);
      assert.ok(!rendering.includes(id));
    }
  });
});

// ==================== TIMEOUT TESTS ====================

describe('timeouts', () => {
  test('givenIdleTimeoutPassed_whenRead_thenSessionGone', () => {
    // Given
    const clock = new TestClock();
    const sessions = store(clock);
    const { session } = sessions.create(newSession());
    clock.advance(1_800_000);

    // When
    const read = sessions.get(session.idHash);

    // Then
    assert.equal(read, null);
    assert.equal(sessions.size, 0);
  });

  test('givenAbsoluteTimeoutPassed_whenRead_thenSessionGone', () => {
    // Given: read every 20 minutes, so the idle timeout never fires
    const clock = new TestClock();
    const sessions = store(clock);
    const { session } = sessions.create(newSession());
    for (let elapsed = 0; elapsed < 43_200_000 - 20 * MINUTE; elapsed += 20 * MINUTE) {
      clock.advance(20 * MINUTE);
      assert.ok(sessions.get(session.idHash));
    }
    clock.advance(20 * MINUTE);

    // When
    const read = sessions.get(session.idHash);

    // Then
    assert.equal(read, null);
  });

  test('givenExpiredSessions_whenSwept_thenOnlyExpiredRemoved', () => {
    // Given
    const clock = new TestClock();
    const sessions = store(clock);
    const old = sessions.create(newSession());
    clock.advance(29 * MINUTE);
    const recent = sessions.create(newSession());
    clock.advance(MINUTE);

    // When
    const removed = sessions.sweep();

    // Then
    assert.equal(removed, 1);
    assert.equal(sessions.peek(old.session.idHash), null);
    assert.ok(sessions.get(recent.session.idHash));
  });
});

// ==================== LAST-SEEN TESTS ====================

describe('last seen', () => {
  test('givenSessionRead_whenWithinMinute_thenLastSeenNotRewritten', () => {
    // Given
    const clock = new TestClock();
    const sessions = store(clock);
    const { session } = sessions.create(newSession());
    const created = session.lastSeenAt;
    clock.advance(59_000);

    // When
    sessions.get(session.idHash);

    // Then
    assert.equal(session.lastSeenAt, created);
    clock.advance(1_000);
    sessions.get(session.idHash);
    assert.equal(session.lastSeenAt, created + MINUTE);
  });

  test('givenTouch_whenWithinMinute_thenLastSeenRewritten', () => {
    // Given
    const clock = new TestClock();
    const sessions = store(clock);
    const { session } = sessions.create(newSession());
    clock.advance(10_000);

    // When
    const touched = sessions.touch(session.idHash);

    // Then
    assert.equal(touched, true);
    assert.equal(session.lastSeenAt, clock.current);
  });

  test('givenPeek_whenRead_thenRemainingToEarlierDeadlineAndLastSeenUnchanged', () => {
    // Given: idle deadline in 30 minutes, absolute deadline in 12 hours
    const clock = new TestClock();
    const sessions = store(clock);
    const { session } = sessions.create(newSession());
    clock.advance(10 * MINUTE);

    // When
    const remaining = sessions.peek(session.idHash);

    // Then
    assert.equal(remaining, 20 * MINUTE);
    assert.equal(session.lastSeenAt, session.createdAt);
    clock.advance(20 * MINUTE);
    assert.equal(sessions.peek(session.idHash), null);
    assert.equal(sessions.peek('unknown'), null);
  });
});
