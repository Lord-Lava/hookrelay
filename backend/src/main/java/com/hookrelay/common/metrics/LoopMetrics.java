package com.hookrelay.common.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The three meters of one scheduled loop (ADR-022): {@value
 * HookRelayMeters#SCHEDULER_LOOP_DURATION} (one tick), {@value
 * HookRelayMeters#SCHEDULER_LOOP_FAILURES} (ticks that hit a failure) and {@value
 * HookRelayMeters#SCHEDULER_LOOP_LAST_SUCCESS} (the end of the last tick without a failure, in
 * epoch seconds; 0 before the first), all tagged {@code loop}. A stalled or starved loop shows as a
 * last-success time that stops advancing.
 *
 * <p>Recording happens after the tick's own work, outside any database transaction, and touches
 * only in-memory meters.
 */
public final class LoopMetrics {

  private final Timer duration;
  private final Counter failures;
  private final AtomicLong lastSuccessEpochSeconds = new AtomicLong();
  private final Clock clock;

  /**
   * Registers the meters of {@code loop}.
   *
   * @param loop one of the {@code HookRelayMeters.LOOP_*} values
   */
  public LoopMetrics(MeterRegistry registry, String loop, Clock clock) {
    this.clock = clock;
    duration =
        Timer.builder(HookRelayMeters.SCHEDULER_LOOP_DURATION)
            .description("One tick of a scheduled loop")
            .tag(HookRelayMeters.LOOP, loop)
            .register(registry);
    failures =
        Counter.builder(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
            .description("Ticks of a scheduled loop that hit a failure")
            .tag(HookRelayMeters.LOOP, loop)
            .register(registry);
    Gauge.builder(
            HookRelayMeters.SCHEDULER_LOOP_LAST_SUCCESS,
            lastSuccessEpochSeconds,
            AtomicLong::doubleValue)
        .description("End of the last tick without a failure, epoch seconds (0 before the first)")
        .baseUnit("seconds")
        .tag(HookRelayMeters.LOOP, loop)
        .register(registry);
  }

  /** The meters of {@code loop} on the system clock. */
  public LoopMetrics(MeterRegistry registry, String loop) {
    this(registry, loop, Clock.systemUTC());
  }

  /**
   * Records one tick that started at {@code startedNanos} ({@link System#nanoTime()}).
   *
   * @param succeeded {@code false} when the tick hit a failure, whether it was absorbed or not
   */
  public void record(long startedNanos, boolean succeeded) {
    duration.record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
    if (succeeded) {
      lastSuccessEpochSeconds.set(clock.instant().getEpochSecond());
    } else {
      failures.increment();
    }
  }
}
