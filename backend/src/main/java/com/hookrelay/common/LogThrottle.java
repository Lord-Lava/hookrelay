package com.hookrelay.common;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Lets at most one event per interval through, for a WARN that would otherwise repeat once per
 * delivery or outbox row, and counts the events it held back. Used by the delivery worker's
 * lease-budget hand-backs (PR #26) and the outbox publisher's per-row failures (remediation step
 * R5.4b, finding F5).
 *
 * <p>Thread-safe. Each event reads the clock and updates the state under one lock, so the count is
 * exact: every event that is held back is reported by the next event that passes, and by no other.
 * A lock-free version (a compare-and-set of the next pass time, then a separate reset of the count)
 * let an event held back just after a pass be counted towards that pass (PR #26 review 2, nit 4).
 * The lock is held for a clock read and a few assignments, and events are rare (one per delivery
 * handed back), so it is never contended for long.
 */
public final class LogThrottle {

  /** Returned by {@link #tryPass()} for an event that is held back. */
  public static final long HELD_BACK = -1;

  private final long intervalNanos;
  private final LongSupplier nanoTime;

  /** Earliest {@link #nanoTime} at which the next event passes; guarded by {@code this}. */
  private long nextPassAt;

  /** Events held back since the last event that passed; guarded by {@code this}. */
  private long heldBack;

  /**
   * @param interval shortest time between two events that pass, positive
   * @param nanoTime monotonic clock in nanoseconds ({@code System::nanoTime} outside tests), read
   *     once per event
   */
  public LogThrottle(Duration interval, LongSupplier nanoTime) {
    if (interval.isNegative() || interval.isZero()) {
      throw new IllegalArgumentException("interval must be positive");
    }
    this.intervalNanos = interval.toNanos();
    this.nanoTime = nanoTime;
    this.nextPassAt = nanoTime.getAsLong();
  }

  /**
   * Records one event.
   *
   * @return {@link #HELD_BACK} when the event falls within the interval of the last event that
   *     passed; otherwise the number of events held back since then, which the caller reports
   */
  public synchronized long tryPass() {
    long now = nanoTime.getAsLong();
    // Difference, not comparison, so that a nanoTime wrap-around is handled.
    if (now - nextPassAt < 0) {
      heldBack++;
      return HELD_BACK;
    }
    nextPassAt = now + intervalNanos;
    long reported = heldBack;
    heldBack = 0;
    return reported;
  }
}
