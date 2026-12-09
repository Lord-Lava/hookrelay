import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { createSharedClock } from '#lib/shared-clock.ts';
import type { SharedClockTimers } from '#lib/shared-clock.ts';

// The shared clock of RelativeTime (docs/design/dashboard.md D.13): one interval for every
// timestamp of a page, and no stale time after the page without timestamps that came between.

const MINUTE = 60_000;
const TICK = 30_000;

class FakeTimers implements SharedClockTimers {
  callback: (() => void) | undefined;
  started = 0;
  cleared = 0;

  setInterval = (callback: () => void): unknown => {
    this.callback = callback;
    this.started += 1;
    return this.started;
  };

  clearInterval = (): void => {
    this.callback = undefined;
    this.cleared += 1;
  };

  tick(): void {
    this.callback?.();
  }
}

function fixture(): { clock: ReturnType<typeof createSharedClock>; timers: FakeTimers; advance: (milliseconds: number) => void } {
  let now = Date.UTC(2026, 11, 9, 10, 0, 0);
  const timers = new FakeTimers();
  const clock = createSharedClock(() => now, TICK, timers);
  return { clock, timers, advance: (milliseconds) => (now += milliseconds) };
}

// ==================== TICK TESTS ====================

describe('createSharedClock', () => {
  test('givenTwoListeners_whenTicked_thenOneIntervalAndBothNotifiedWithTheNewTime', () => {
    // Given
    const { clock, timers, advance } = fixture();
    const first = clock.snapshot();
    const notified: number[] = [];
    clock.subscribe(() => notified.push(clock.snapshot()));
    clock.subscribe(() => notified.push(clock.snapshot()));

    // When
    advance(TICK);
    timers.tick();

    // Then
    assert.equal(timers.started, 1);
    assert.deepEqual(notified, [first + TICK, first + TICK]);
  });

  test('givenListener_whenTimeAdvancesWithoutTick_thenSnapshotStable', () => {
    // Given: React reads the snapshot several times per render; it must not change between ticks
    const { clock, advance } = fixture();
    clock.subscribe(() => undefined);
    const first = clock.snapshot();

    // When
    advance(TICK - 1);

    // Then
    assert.equal(clock.snapshot(), first);
  });

  // ==================== IDLE TESTS ====================

  test('givenLastListenerLeft_whenNextPageReadsAfterTwentyMinutes_thenCurrentTime', () => {
    // Given: a page with timestamps, then twenty minutes on a page without any
    const { clock, timers, advance } = fixture();
    const unsubscribe = clock.subscribe(() => undefined);
    const before = clock.snapshot();
    unsubscribe();
    advance(20 * MINUTE);

    // When
    const after = clock.snapshot();

    // Then
    assert.equal(after, before + 20 * MINUTE);
    assert.equal(timers.cleared, 1);
  });

  test('givenLastListenerLeft_whenSubscribedAgain_thenNewIntervalStarted', () => {
    // Given
    const { clock, timers } = fixture();
    clock.subscribe(() => undefined)();

    // When
    clock.subscribe(() => undefined);

    // Then
    assert.equal(timers.started, 2);
    assert.notEqual(timers.callback, undefined);
  });

  test('givenOneOfTwoListenersLeft_whenRead_thenIntervalKeptAndSnapshotUnchanged', () => {
    // Given
    const { clock, timers, advance } = fixture();
    const leave = clock.subscribe(() => undefined);
    clock.subscribe(() => undefined);
    const before = clock.snapshot();

    // When
    leave();
    advance(MINUTE);

    // Then
    assert.equal(timers.cleared, 0);
    assert.equal(clock.snapshot(), before);
  });
});
