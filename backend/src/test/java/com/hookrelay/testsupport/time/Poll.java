package com.hookrelay.testsupport.time;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Dependency-free bounded polling for asynchronous test conditions.
 *
 * <p>Every method probes until the condition holds or the timeout elapses, then fails with {@code
 * AssertionError("<what> not satisfied after <elapsed>")}. The pause between probes is the only
 * {@code Thread.sleep} permitted in test code (docs/testing.md); never sleep for a fixed time to
 * "let something happen". Awaitility is available transitively but is not declared by the build, so
 * harness code uses this helper instead.
 */
public final class Poll {

  public static final Duration DEFAULT_INTERVAL = Duration.ofMillis(50);

  private Poll() {}

  /** Polls {@code condition} every {@link #DEFAULT_INTERVAL} until it holds. */
  public static void until(Duration timeout, String what, BooleanSupplier condition) {
    until(timeout, DEFAULT_INTERVAL, what, condition);
  }

  /**
   * Polls {@code condition} until it returns {@code true}.
   *
   * @param timeout maximum time to wait
   * @param interval pause between probes
   * @param what description used in the failure message
   * @param condition the probe
   * @throws AssertionError if the condition does not hold within {@code timeout}
   */
  public static void until(
      Duration timeout, Duration interval, String what, BooleanSupplier condition) {
    Objects.requireNonNull(condition, "condition");
    long start = System.nanoTime();
    long deadline = start + timeout.toNanos();
    while (true) {
      if (condition.getAsBoolean()) {
        return;
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new AssertionError(
            what + " not satisfied after " + Duration.ofNanos(System.nanoTime() - start));
      }
      pause(Math.min(interval.toNanos(), remaining), what);
    }
  }

  /** Polls until {@code probe} returns a present value and returns it. */
  public static <T> T untilPresent(
      Duration timeout, Duration interval, String what, Supplier<Optional<T>> probe) {
    AtomicReference<T> value = new AtomicReference<>();
    until(
        timeout,
        interval,
        what,
        () -> {
          Optional<T> result = probe.get();
          result.ifPresent(value::set);
          return result.isPresent();
        });
    return value.get();
  }

  /** Polls until {@code probe} returns a value equal to {@code expected}. */
  public static <T> void untilEquals(
      Duration timeout, Duration interval, String what, T expected, Supplier<T> probe) {
    AtomicReference<T> last = new AtomicReference<>();
    try {
      until(
          timeout,
          interval,
          what,
          () -> {
            T current = probe.get();
            last.set(current);
            return Objects.equals(expected, current);
          });
    } catch (AssertionError failure) {
      throw new AssertionError(
          failure.getMessage() + " (expected " + expected + ", last observed " + last.get() + ")",
          failure);
    }
  }

  private static void pause(long nanos, String what) {
    try {
      // The single permitted Thread.sleep in test code: the bounded pause between two probes.
      Thread.sleep(Duration.ofNanos(nanos));
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for " + what, exception);
    }
  }
}
