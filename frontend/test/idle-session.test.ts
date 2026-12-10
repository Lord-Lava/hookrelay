import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import {
  DRIFT_THRESHOLD_MS,
  IdleMonitor,
  MINIMUM_RECHECK_MS,
  sessionEndedUrl,
  WARNING_WINDOW_MS,
  WATCHDOG_INTERVAL_MS,
  warningMinutes,
} from '#lib/idle-session.ts';
import type { IdleDeadline, IdleTimers, IdleView } from '#lib/idle-session.ts';

// The idle warning's timing (docs/FRONTEND_PLAN.md F.9 H and J; design D.20) with a browser whose
// monotonic clock (performance.now) and wall clock (Date.now) the test moves independently, timers
// that fire on the monotonic clock, and Server Actions whose answers the test holds and releases.

const MINUTE = 60_000;
const IDLE_MS = 30 * MINUTE;

function live(remainingMs: number, limit: 'idle' | 'absolute' = 'idle'): IdleDeadline {
  return { session: 'live', remainingMs, limit };
}
const ENDED: IdleDeadline = { session: 'ended' };

interface Timer {
  readonly id: number;
  at: number;
  readonly every: number | null;
  readonly callback: () => void;
}

/** A browser: two clocks the test moves apart, and timers on the monotonic one. */
class Browser implements IdleTimers {
  monotonic = 1_000;
  /** Starts an hour off the real time on purpose: nothing may compare it with a server time. */
  wall = Date.UTC(2026, 11, 10, 9, 0, 0) + 60 * MINUTE;
  visible = true;
  readonly #timers = new Map<number, Timer>();
  #nextId = 1;

  readonly setTimeout = (callback: () => void, milliseconds: number): unknown => this.#add(callback, milliseconds, null);
  readonly clearTimeout = (handle: unknown): void => void this.#timers.delete(handle as number);
  readonly setInterval = (callback: () => void, milliseconds: number): unknown => this.#add(callback, milliseconds, milliseconds);
  readonly clearInterval = (handle: unknown): void => void this.#timers.delete(handle as number);

  #add(callback: () => void, milliseconds: number, every: number | null): number {
    const id = this.#nextId++;
    this.#timers.set(id, { id, at: this.monotonic + milliseconds, every, callback });
    return id;
  }

  /** The countdown's own timer (not the watchdog's interval): when it fires, on the monotonic clock. */
  countdownDueAt(): number | null {
    const due = [...this.#timers.values()].filter((timer) => timer.every === null).map((timer) => timer.at);
    return due.length === 0 ? null : Math.min(...due);
  }

  /** Time passes normally: both clocks advance together and due timers fire in order. */
  async advance(milliseconds: number): Promise<void> {
    const end = this.monotonic + milliseconds;
    for (;;) {
      const next = [...this.#timers.values()].filter((timer) => timer.at <= end).sort((a, b) => a.at - b.at || a.id - b.id)[0];
      if (next === undefined) {
        break;
      }
      this.wall += next.at - this.monotonic;
      this.monotonic = next.at;
      if (next.every === null) {
        this.#timers.delete(next.id);
      } else {
        next.at += next.every;
      }
      next.callback();
      await flush();
    }
    this.wall += end - this.monotonic;
    this.monotonic = end;
    await flush();
  }

  /** A device sleep: the wall clock moves on, the monotonic clock and its timers do not (macOS, Linux). */
  sleep(milliseconds: number): void {
    this.wall += milliseconds;
  }
}

async function flush(): Promise<void> {
  for (let round = 0; round < 5; round += 1) {
    await new Promise((resolve) => setImmediate(resolve));
  }
}

interface Pending {
  readonly kind: 'read' | 'extend';
  readonly resolve: (answer: IdleDeadline) => void;
  readonly reject: (error: Error) => void;
}

/** The two Server Actions: every call waits until the test answers it. */
class Server {
  readonly pending: Pending[] = [];
  reads = 0;
  extends = 0;

  readonly readDeadline = (): Promise<IdleDeadline> => {
    this.reads += 1;
    return new Promise((resolve, reject) => this.pending.push({ kind: 'read', resolve, reject }));
  };

  readonly extend = (): Promise<IdleDeadline> => {
    this.extends += 1;
    return new Promise((resolve, reject) => this.pending.push({ kind: 'extend', resolve, reject }));
  };

  /** Answers the oldest unanswered call, which must be of `kind`. */
  async answer(kind: 'read' | 'extend', answer: IdleDeadline | Error): Promise<void> {
    const call = this.pending.shift();
    assert.ok(call, `no ${kind} call is waiting`);
    assert.equal(call.kind, kind);
    if (answer instanceof Error) {
      call.reject(answer);
    } else {
      call.resolve(answer);
    }
    await flush();
  }

  /** Takes the oldest unanswered call out of the queue, to answer it later. */
  hold(): Pending {
    const call = this.pending.shift();
    assert.ok(call, 'no call is waiting');
    return call;
  }
}

function fixture(initial: IdleDeadline = live(IDLE_MS)): {
  browser: Browser;
  server: Server;
  monitor: IdleMonitor;
  views: IdleView[];
  ended: () => number;
  view: () => IdleView;
} {
  const browser = new Browser();
  const server = new Server();
  const views: IdleView[] = [];
  let ended = 0;
  const monitor = new IdleMonitor({
    monotonicNow: () => browser.monotonic,
    wallNow: () => browser.wall,
    isVisible: () => browser.visible,
    timers: browser,
    readDeadline: server.readDeadline,
    extend: server.extend,
    render: (view) => views.push(view),
    sessionEnded: () => {
      ended += 1;
    },
  });
  monitor.start(initial);
  return { browser, server, monitor, views, ended: () => ended, view: () => views.at(-1) ?? { kind: 'hidden' } };
}

// ==================== HYDRATION AND TRANSIT ====================

describe('hydration', () => {
  test('givenLayoutValue_whenHydrated_thenServerAskedAtOnceAndRoundTripSubtracted', async () => {
    // Given / When: the layout said 30 minutes; the first read starts at once and takes 4 seconds
    const { browser, server, view } = fixture();
    assert.equal(server.reads, 1);
    const sentAt = browser.monotonic;
    await browser.advance(4_000);
    await server.answer('read', live(25 * MINUTE));

    // Then: the countdown counts from the request's start (conservative), so the next check is due
    // two minutes before sentAt + 25 minutes, and nothing is shown
    assert.equal(browser.countdownDueAt(), sentAt + 25 * MINUTE - WARNING_WINDOW_MS);
    assert.equal(view().kind, 'hidden');
  });

  test('givenLayoutSaysEnded_whenServerConfirms_thenSessionEnded', async () => {
    // Given
    const { server, ended } = fixture(ENDED);

    // When
    await server.answer('read', ENDED);

    // Then
    assert.equal(ended(), 1);
  });
});

// ==================== WARNING WINDOW ====================

describe('warning window', () => {
  test('givenDeadlineMovedButStillWithinWarningWindow_whenRead_thenDialogShown', async () => {
    // Given: the check two minutes before the end finds that activity moved the deadline by 30
    // seconds only, so it is still inside the window
    const { browser, server, view } = fixture();
    await server.answer('read', live(10 * MINUTE));
    await browser.advance(8 * MINUTE);
    assert.equal(server.pending.length, 1);

    // When
    await server.answer('read', live(WARNING_WINDOW_MS - 10_000));

    // Then: the dialog with the server's minutes, the idle copy
    assert.deepEqual(view(), { kind: 'warning', limit: 'idle', minutes: 2, pending: false, failed: false });
  });

  test('givenDeadlineMovedOutsideWarningWindow_whenWarningDue_thenNoDialogAndRearmed', async () => {
    // Given: soft navigations moved the server's deadline (the countdown cannot see them)
    const { browser, server, views } = fixture();
    await server.answer('read', live(10 * MINUTE));
    await browser.advance(8 * MINUTE);

    // When: the server says 29 minutes at the check
    const checkedAt = browser.monotonic;
    await server.answer('read', live(29 * MINUTE));

    // Then: never a dialog; the next check is two minutes before the new end
    assert.ok(views.every((view) => view.kind === 'hidden'));
    assert.equal(browser.countdownDueAt(), checkedAt + 29 * MINUTE - WARNING_WINDOW_MS);
  });

  test('givenWarningShown_whenMinutesPass_thenTextNotUpdatedLive', async () => {
    // Given
    const { browser, server, view } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS));
    assert.equal(view().kind, 'warning');
    const shown = view();

    // When: a minute passes without any answer
    await browser.advance(MINUTE);

    // Then
    assert.deepEqual(view(), shown);
  });

  test('givenRemainingTimes_whenRoundedToMinutes_thenUpAndAtLeastOne', () => {
    assert.deepEqual([warningMinutes(120_000), warningMinutes(61_000), warningMinutes(60_000), warningMinutes(1), warningMinutes(-5)], [2, 2, 1, 1, 1]);
  });
});

// ==================== EXPIRY ====================

describe('expiry', () => {
  test('givenLocalCountdownZeroAndPositiveServerDuration_whenRechecked_thenRearmedWithoutRedirect', async () => {
    // Given: the warning is open and the local countdown reaches zero
    const { browser, server, view, ended } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 1_000));
    await browser.advance(WARNING_WINDOW_MS);
    assert.equal(server.pending.length, 1, 'the zero recheck');

    // When: the server says the session was extended elsewhere
    await server.answer('read', live(20 * MINUTE));

    // Then: no redirect, the dialog closed, the countdown re-armed
    assert.equal(ended(), 0);
    assert.equal(view().kind, 'hidden');
    assert.ok((browser.countdownDueAt() ?? 0) > browser.monotonic);
  });

  test('givenLocalCountdownZero_whenServerSaysEnded_thenSessionEnded', async () => {
    // Given
    const { browser, server, ended } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 1_000));
    await browser.advance(WARNING_WINDOW_MS);

    // When
    await server.answer('read', ENDED);

    // Then
    assert.equal(ended(), 1);
    assert.equal(browser.countdownDueAt(), null);
  });

  test('givenLocalCountdownZero_whenServerUnreachable_thenRetryShownAndNotEnded', async () => {
    // Given
    const { browser, server, monitor, view, ended } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 1_000));
    await browser.advance(WARNING_WINDOW_MS);

    // When: the recheck fails, then "Try again" reaches the server
    await server.answer('read', new Error('network'));
    assert.deepEqual(view(), { kind: 'unconfirmed', pending: false });
    assert.equal(ended(), 0);
    assert.equal(browser.countdownDueAt(), null, 'no automatic redirect is pending');
    monitor.retry();
    assert.deepEqual(view(), { kind: 'unconfirmed', pending: true });
    await server.answer('read', ENDED);

    // Then: only the server's answer ends the session
    assert.equal(ended(), 1);
  });

  test('givenWarningCheckUnreachable_whenLocalEstimateStands_thenWarningFromEstimate', async () => {
    // Given
    const { browser, server, view, ended } = fixture();
    await server.answer('read', live(10 * MINUTE));
    await browser.advance(8 * MINUTE);

    // When: the check two minutes before the end fails
    await server.answer('read', new Error('network'));

    // Then: the warning opens from the last answer's estimate, and the zero recheck is scheduled
    assert.equal(view().kind, 'warning');
    assert.equal(ended(), 0);
    assert.ok((browser.countdownDueAt() ?? 0) > browser.monotonic);
  });

  test('givenAnswerAtTheEstimatedEnd_whenScheduled_thenRecheckNotSoonerThanMinimum', async () => {
    // Given / When: a positive answer that the round trip has already used up
    const { browser, server } = fixture();
    await browser.advance(3_000);
    await server.answer('read', live(2_000));

    // Then
    assert.equal(browser.countdownDueAt(), browser.monotonic + MINIMUM_RECHECK_MS);
  });
});

// ==================== EXTENSION ====================

describe('stay signed in', () => {
  test('givenIdleWarning_whenStayedSignedInAndServerExtends_thenDialogClosedAndRearmed', async () => {
    // Given
    const { browser, server, monitor, view } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 30_000));

    // When
    const extending = monitor.extend();
    assert.deepEqual(view(), { kind: 'warning', limit: 'idle', minutes: 2, pending: true, failed: false });
    await server.answer('extend', live(IDLE_MS));
    await extending;

    // Then
    assert.equal(server.extends, 1);
    assert.equal(view().kind, 'hidden');
    assert.ok((browser.countdownDueAt() ?? 0) > browser.monotonic + 27 * MINUTE);
  });

  test('givenIdleDeadlineBeyondAbsoluteExpiry_whenExtended_thenAbsoluteWarningStaysOpen', async () => {
    // Given: the idle warning is open; the absolute limit is 100 seconds away
    const { server, monitor, view } = fixture();
    await server.answer('read', live(90_000));

    // When: "Stay signed in" touches the session, which cannot pass the absolute limit
    const extending = monitor.extend();
    await server.answer('extend', live(100_000, 'absolute'));
    await extending;

    // Then: the dialog stays, with the absolute copy
    assert.deepEqual(view(), { kind: 'warning', limit: 'absolute', minutes: 2, pending: false, failed: false });
  });

  test('givenAbsoluteWarningClosed_whenRecheckedInsideWindow_thenStaysClosedUntilServerEndsIt', async () => {
    // Given: the absolute warning, closed by the user
    const { browser, server, monitor, view, ended } = fixture();
    await server.answer('read', live(110_000, 'absolute'));
    monitor.dismissAbsolute();
    assert.equal(view().kind, 'hidden');

    // When: the zero recheck, after a resume in between that finds the same limit
    monitor.resume();
    await server.answer('read', live(100_000, 'absolute'));
    assert.equal(view().kind, 'hidden');
    await browser.advance(100_000);
    await server.answer('read', ENDED);

    // Then
    assert.equal(ended(), 1);
  });

  test('givenStaySignedInFails_whenNetworkDown_thenErrorShownAndSessionNotEnded', async () => {
    // Given
    const { server, monitor, view, ended } = fixture();
    await server.answer('read', live(90_000));

    // When
    const extending = monitor.extend();
    await server.answer('extend', new Error('network'));
    await extending;

    // Then
    assert.deepEqual(view(), { kind: 'warning', limit: 'idle', minutes: 2, pending: false, failed: true });
    assert.equal(ended(), 0);
  });

  test('givenExtendAnswersEnded_whenStayedSignedIn_thenSessionEnded', async () => {
    // Given
    const { server, monitor, ended } = fixture();
    await server.answer('read', live(90_000));

    // When: the absolute limit was reached meanwhile
    const extending = monitor.extend();
    await server.answer('extend', ENDED);
    await extending;

    // Then
    assert.equal(ended(), 1);
  });
});

// ==================== CLOCK SKEW ====================

describe('browser clock skew', () => {
  for (const [name, offset] of [
    ['givenBrowserClockOneHourAhead_whenSessionActive_thenNoRedirectLoopAndWarningOnServerDuration', 60 * MINUTE],
    ['givenBrowserClockOneHourBehind_whenSessionExpires_thenWarningAndServerConfirmedRedirect', -60 * MINUTE],
  ] as const) {
    test(name, async () => {
      // Given: the browser's wall clock an hour off (set before the monitor started, so it is no wake)
      const browser = new Browser();
      browser.wall += offset;
      const server = new Server();
      const views: IdleView[] = [];
      let ended = 0;
      const monitor = new IdleMonitor({
        monotonicNow: () => browser.monotonic,
        wallNow: () => browser.wall,
        isVisible: () => true,
        timers: browser,
        readDeadline: server.readDeadline,
        extend: server.extend,
        render: (view) => views.push(view),
        sessionEnded: () => {
          ended += 1;
        },
      });
      monitor.start(live(IDLE_MS));

      // When: the session runs out by the server's durations alone
      await server.answer('read', live(IDLE_MS));
      await browser.advance(IDLE_MS - WARNING_WINDOW_MS);
      assert.equal(server.reads, 2, 'one check two minutes before the end, not a loop');
      await server.answer('read', live(WARNING_WINDOW_MS));

      // Then: the warning on the server's duration, then the server-confirmed end
      assert.equal(views.at(-1)?.kind, 'warning');
      assert.equal(ended, 0);
      await browser.advance(WARNING_WINDOW_MS);
      await server.answer('read', ENDED);
      assert.equal(ended, 1);
      assert.equal(server.reads, 3);
      monitor.stop();
    });
  }
});

// ==================== RESUME AFTER SLEEP ====================

describe('resume', () => {
  test('givenFrozenPerformanceNowAcrossSimulatedSleep_whenVisibilityChangesToVisible_thenDialogHiddenUntilPostResumeDeadlineAndExpiredRedirects', async () => {
    // Given: the warning is open and its zero recheck is in flight when the device sleeps an hour;
    // performance.now() does not move
    const { browser, server, monitor, view, ended } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 1_000));
    await browser.advance(WARNING_WINDOW_MS);
    const preResume = server.hold();
    browser.sleep(60 * MINUTE);

    // When: the tab becomes visible
    monitor.resume();

    // Then: the countdown stopped, the dialog is hidden, the post-resume read is out; the pre-resume
    // answer arriving now (inside the window) is discarded
    assert.equal(view().kind, 'hidden');
    assert.equal(browser.countdownDueAt(), null);
    preResume.resolve(live(60_000));
    await flush();
    assert.equal(view().kind, 'hidden');
    assert.equal(ended(), 0);
    // the post-resume answer decides: ended
    await server.answer('read', ENDED);
    assert.equal(ended(), 1);
  });

  test('givenFrozenPerformanceNowAcrossSimulatedSleep_whenPostResumeInsideWindow_thenWarningWithServerDuration', async () => {
    // Given
    const { browser, server, monitor, view } = fixture();
    await server.answer('read', live(10 * MINUTE));
    browser.sleep(9 * MINUTE);

    // When
    monitor.resume();
    assert.equal(view().kind, 'hidden');
    await server.answer('read', live(50_000));

    // Then: the minutes are the server's, not the stale countdown's
    assert.deepEqual(view(), { kind: 'warning', limit: 'idle', minutes: 1, pending: false, failed: false });
  });

  test('givenBfcacheRestore_whenPageshowPersistedFires_thenStaleDeadlineDiscardedAndFreshDeadlineChecked', async () => {
    // Given: a read in flight when the page went into the back-forward cache
    const { browser, server, monitor, view } = fixture();
    await server.answer('read', live(10 * MINUTE));
    await browser.advance(8 * MINUTE);
    const stale = server.hold();

    // When: restored (pageshow with persisted), the stale answer then arrives first
    monitor.resume();
    stale.resolve(live(30_000));
    await flush();

    // Then: discarded; the fresh answer applies
    assert.equal(view().kind, 'hidden');
    await server.answer('read', live(25 * MINUTE));
    assert.equal(view().kind, 'hidden');
    assert.equal(browser.countdownDueAt(), browser.monotonic + 25 * MINUTE - WARNING_WINDOW_MS);
  });

  test('givenVisibleTabSleepWithoutVisibilityOrPageshowEvents_whenWallClockJumpsPastDeadline_thenWatchdogDetectsWakeHidesDialogAndRedirectsOnExpiredCheck', async () => {
    // Given: the warning is open, a stay-signed-in request in flight; then the device sleeps past the
    // server's expiry with the tab visible and no event; performance.now() is frozen meanwhile
    const { browser, server, monitor, view, ended } = fixture();
    await server.answer('read', live(WARNING_WINDOW_MS - 1_000));
    assert.equal(view().kind, 'warning');
    void monitor.extend();
    const preWake = server.hold();
    browser.sleep(45 * MINUTE);

    // When: the watchdog's next tick (one period of both clocks after the sleep)
    await browser.advance(WATCHDOG_INTERVAL_MS);

    // Then: the wake was detected: countdown stopped, dialog hidden, the post-wake read is out, the
    // pre-wake answer is discarded, and the expired answer redirects
    assert.equal(view().kind, 'hidden');
    assert.equal(server.pending.length, 1);
    assert.equal(server.pending[0]?.kind, 'read');
    preWake.resolve(live(IDLE_MS));
    await flush();
    assert.equal(view().kind, 'hidden');
    await server.answer('read', ENDED);
    assert.equal(ended(), 1);
  });

  test('givenVisibleTabSleep_whenPostWakeDurationPositive_thenRearmedOrWarnedWithServerDuration', async () => {
    // Given
    const { browser, server, view } = fixture();
    await server.answer('read', live(IDLE_MS));
    browser.sleep(20 * MINUTE);
    await browser.advance(WATCHDOG_INTERVAL_MS);

    // When: activity in another tab kept the session, then a later wake finds 90 seconds
    await server.answer('read', live(IDLE_MS));
    assert.equal(view().kind, 'hidden');
    browser.sleep(10 * MINUTE);
    await browser.advance(WATCHDOG_INTERVAL_MS);
    await server.answer('read', live(90_000));

    // Then
    assert.deepEqual(view(), { kind: 'warning', limit: 'idle', minutes: 2, pending: false, failed: false });
  });

  test('givenWatchdog_whenClocksAdvanceTogether_thenNoWake', async () => {
    // Given
    const { browser, server } = fixture();
    await server.answer('read', live(IDLE_MS));

    // When: ten minutes pass normally
    await browser.advance(10 * MINUTE);

    // Then: no read beyond the first
    assert.equal(server.reads, 1);
  });

  test('givenWallClockSetBack_whenWatchdogTicks_thenWake', async () => {
    // Given
    const { browser, server } = fixture();
    await server.answer('read', live(IDLE_MS));

    // When
    browser.wall -= MINUTE;
    await browser.advance(WATCHDOG_INTERVAL_MS);

    // Then
    assert.equal(server.reads, 2);
  });

  test('givenWallClockAheadByLessThanThreshold_whenWatchdogTicks_thenNoWake', async () => {
    // Given
    const { browser, server } = fixture();
    await server.answer('read', live(IDLE_MS));

    // When
    browser.sleep(DRIFT_THRESHOLD_MS - 1);
    await browser.advance(WATCHDOG_INTERVAL_MS);

    // Then
    assert.equal(server.reads, 1);
  });

  test('givenHiddenTab_whenTimersThrottled_thenNoWakeUntilVisible', async () => {
    // Given: a hidden tab whose interval fires late (the wall clock moves a minute between ticks)
    const { browser, server, monitor } = fixture();
    await server.answer('read', live(IDLE_MS));
    browser.visible = false;

    // When
    browser.sleep(MINUTE);
    await browser.advance(WATCHDOG_INTERVAL_MS);

    // Then: not a wake while hidden; becoming visible is
    assert.equal(server.reads, 1);
    browser.visible = true;
    monitor.resume();
    assert.equal(server.reads, 2);
  });

  test('givenResumeCheckUnreachable_whenFailed_thenRetryShownWithoutStaleEstimate', async () => {
    // Given
    const { browser, server, monitor, view, ended } = fixture();
    await server.answer('read', live(IDLE_MS));
    browser.sleep(40 * MINUTE);

    // When
    monitor.resume();
    await server.answer('read', new Error('network'));

    // Then: the monotonic estimate is not trusted after a sleep
    assert.deepEqual(view(), { kind: 'unconfirmed', pending: false });
    assert.equal(browser.countdownDueAt(), null);
    assert.equal(ended(), 0);
  });

  test('givenStoppedMonitor_whenAnswerArrives_thenIgnored', async () => {
    // Given
    const { server, monitor, views, ended } = fixture();
    const count = views.length;

    // When
    monitor.stop();
    await server.answer('read', ENDED);

    // Then
    assert.equal(ended(), 0);
    assert.equal(views.length, count);
  });
});

// ==================== URLS ====================

describe('session ended URL', () => {
  test('givenPageWithQuery_whenSessionEnds_thenReturnToEncoded', () => {
    assert.equal(sessionEndedUrl('/projects/abc/deliveries?limit=20&status=DEAD_LETTERED'), '/auth/session-ended?returnTo=%2Fprojects%2Fabc%2Fdeliveries%3Flimit%3D20%26status%3DDEAD_LETTERED');
  });
});
