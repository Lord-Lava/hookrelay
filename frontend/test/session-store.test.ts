import assert from 'node:assert/strict';
import { inspect } from 'node:util';
import { describe, test } from 'node:test';

import { hashId, MAX_SESSIONS_PER_SUBJECT, SessionStore } from '#server/session/store.ts';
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

  test('givenOneSubjectSigningInRepeatedly_whenSessionsCreated_thenOtherSubjectsKept', () => {
    // Given: 50 other users in a store of 100, idle for three minutes
    const clock = new TestClock();
    const sessions = store(clock, 100);
    const others = Array.from({ length: 50 }, (_, index) => sessions.create(newSession(`other-${index}`)));
    clock.advance(3 * MINUTE);

    // When: one account scripts 1,000 sign-ins and never reads a session
    for (let attempt = 0; attempt < 1_000; attempt += 1) {
      sessions.create(newSession('scripted-account'));
    }

    // Then: the account holds its own cap, and every other session is still there
    assert.equal(sessions.size, others.length + MAX_SESSIONS_PER_SUBJECT);
    for (const other of others) {
      assert.ok(sessions.peek(other.session.idHash) !== null);
    }
  });

  test('givenSubjectAtItsCap_whenSessionAdded_thenSubjectsLeastRecentlyUsedEvicted', () => {
    // Given: the subject's cap reached; its first session was read since, so its second is the oldest
    const clock = new TestClock();
    const sessions = store(clock, 100);
    const other = sessions.create(newSession('other-subject'));
    const own = Array.from({ length: MAX_SESSIONS_PER_SUBJECT }, () => sessions.create(newSession('busy-subject')));
    const [first, second] = own;
    assert.ok(first && second);
    sessions.get(first.session.idHash);

    // When
    const added = sessions.create(newSession('busy-subject'));

    // Then
    assert.equal(sessions.size, MAX_SESSIONS_PER_SUBJECT + 1);
    assert.equal(sessions.peek(second.session.idHash), null);
    for (const kept of [other, first, added, ...own.slice(2)]) {
      assert.ok(sessions.peek(kept.session.idHash) !== null);
    }
  });

  test('givenSubjectsSessionsRemovedOrExpired_whenSessionsAdded_thenCapCountsOnlyStoredSessions', () => {
    // Given: a subject at its cap whose sessions are then signed out, expire or are swept
    const clock = new TestClock();
    const sessions = store(clock, 100);
    const own = Array.from({ length: MAX_SESSIONS_PER_SUBJECT }, () => sessions.create(newSession('returning-subject')));
    const [signedOut, expired] = own;
    assert.ok(signedOut && expired);
    sessions.remove(signedOut.session.idHash);
    clock.advance(30 * MINUTE);
    assert.equal(sessions.get(expired.session.idHash), null);
    assert.equal(sessions.sweep(), MAX_SESSIONS_PER_SUBJECT - 2);

    // When
    const fresh = Array.from({ length: MAX_SESSIONS_PER_SUBJECT }, () => sessions.create(newSession('returning-subject')));

    // Then: a full cap of new sessions, none evicting another
    assert.equal(sessions.size, MAX_SESSIONS_PER_SUBJECT);
    for (const kept of fresh) {
      assert.ok(sessions.peek(kept.session.idHash) !== null);
    }
  });

  test('givenManySubjectsBelowTheirCap_whenStoreFull_thenGlobalLeastRecentlyUsedEvicted', () => {
    // Given: a full store of three subjects with one session each
    const clock = new TestClock();
    const sessions = store(clock, 3);
    const first = sessions.create(newSession('subject-1'));
    const second = sessions.create(newSession('subject-2'));
    const third = sessions.create(newSession('subject-3'));

    // When
    const fourth = sessions.create(newSession('subject-4'));

    // Then: the global bound still holds
    assert.equal(sessions.size, 3);
    assert.equal(sessions.peek(first.session.idHash), null);
    for (const kept of [second, third, fourth]) {
      assert.ok(sessions.peek(kept.session.idHash) !== null);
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

  test('givenPeek_whenDeadlineRead_thenLastSeenUnchanged', () => {
    // Given: two sessions; the first is the least recently used
    const clock = new TestClock();
    const sessions = store(clock, 2);
    const first = sessions.create(newSession());
    clock.advance(5 * MINUTE);
    sessions.create(newSession());
    clock.advance(5 * MINUTE);

    // When: the first session's deadline is read, twice
    const deadline = sessions.peekDeadline(first.session.idHash);
    sessions.peekDeadline(first.session.idHash);

    // Then: 20 minutes to its idle deadline; lastSeenAt and the eviction order are unchanged, so the
    // next sign-in still evicts it
    assert.deepEqual(deadline, { remainingMs: 20 * MINUTE, limit: 'idle' });
    assert.equal(first.session.lastSeenAt, first.session.createdAt);
    sessions.create(newSession());
    assert.equal(sessions.peekDeadline(first.session.idHash), null);
  });

  test('givenDeadlineEqualToNow_whenRead_thenSessionEnded', () => {
    // Given: exactly at the idle deadline, then exactly at the absolute deadline of an active session
    const clock = new TestClock();
    const sessions = new SessionStore({ clock: clock.now, maxEntries: 10, idleSeconds: 1_800, absoluteSeconds: 3_600 });
    const idle = sessions.create(newSession());
    clock.advance(30 * MINUTE);
    assert.equal(sessions.peekDeadline(idle.session.idHash), null);
    const active = sessions.create(newSession());
    for (let minute = 25; minute < 60; minute += 25) {
      clock.advance(25 * MINUTE);
      assert.equal(sessions.touch(active.session.idHash), true);
    }
    clock.advance(10 * MINUTE);

    // When / Then: remaining 0 is no remaining time
    assert.equal(sessions.peekDeadline(active.session.idHash), null);
    assert.equal(sessions.peek(active.session.idHash), null);
  });

  test('givenTouchNearAbsoluteDeadline_whenDeadlineRead_thenAbsoluteLimitAndNotPostponed', () => {
    // Given: touched at 25 and 54 minutes of a one-hour absolute timeout
    const clock = new TestClock();
    const sessions = new SessionStore({ clock: clock.now, maxEntries: 10, idleSeconds: 1_800, absoluteSeconds: 3_600 });
    const { session } = sessions.create(newSession());
    clock.advance(25 * MINUTE);
    sessions.touch(session.idHash);
    clock.advance(29 * MINUTE);
    sessions.touch(session.idHash);

    // When
    const deadline = sessions.peekDeadline(session.idHash);

    // Then: the absolute deadline caps it, six minutes away
    assert.deepEqual(deadline, { remainingMs: 6 * MINUTE, limit: 'absolute' });
  });

  test('givenIdleAndAbsoluteDeadlinesEqual_whenDeadlineRead_thenAbsoluteLimit', () => {
    // Given: touched at 25 and 30 minutes of a one-hour absolute timeout, so both deadlines fall at 60
    const clock = new TestClock();
    const sessions = new SessionStore({ clock: clock.now, maxEntries: 10, idleSeconds: 1_800, absoluteSeconds: 3_600 });
    const { session } = sessions.create(newSession());
    clock.advance(25 * MINUTE);
    sessions.touch(session.idHash);
    clock.advance(5 * MINUTE);
    sessions.touch(session.idHash);

    // When
    const deadline = sessions.peekDeadline(session.idHash);

    // Then: a tie is the absolute limit, which no extension can move (the copy offers no "Stay signed in")
    assert.deepEqual(deadline, { remainingMs: 30 * MINUTE, limit: 'absolute' });
  });
});
