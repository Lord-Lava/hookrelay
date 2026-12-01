package com.hookrelay.delivery.application;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Lets at most one event per interval through, for a WARN that would otherwise repeat once per
 * delivery, and counts the events it held back. Thread-safe and lock-free.
 */
final class LogThrottle {

  /** Returned by {@link #tryPass()} for an event that is held back. */
  static final long HELD_BACK = -1;

  private final long intervalNanos;
  private final LongSupplier nanoTime;
  private final AtomicLong nextPassAt;
  private final AtomicLong heldBack = new AtomicLong();

  /**
   * @param interval shortest time between two events that pass, positive
   * @param nanoTime monotonic clock in nanoseconds ({@code System::nanoTime} outside tests)
   */
  LogThrottle(Duration interval, LongSupplier nanoTime) {
    if (interval.isNegative() || interval.isZero()) {
      throw new IllegalArgumentException("interval must be positive");
    }
    this.intervalNanos = interval.toNanos();
    this.nanoTime = nanoTime;
    this.nextPassAt = new AtomicLong(nanoTime.getAsLong());
  }

  /**
   * Records one event.
   *
   * @return {@link #HELD_BACK} when the event falls within the interval of the last event that
   *     passed; otherwise the number of events held back since then, which the caller reports
   */
  long tryPass() {
    long now = nanoTime.getAsLong();
    long passAt = nextPassAt.get();
    if (now - passAt < 0 || !nextPassAt.compareAndSet(passAt, now + intervalNanos)) {
      heldBack.incrementAndGet();
      return HELD_BACK;
    }
    return heldBack.getAndSet(0);
  }
}
