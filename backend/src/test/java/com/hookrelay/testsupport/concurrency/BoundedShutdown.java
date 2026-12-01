package com.hookrelay.testsupport.concurrency;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Bounded teardown of a test's executor: cancel its tasks, interrupt its threads and wait a bounded
 * time for them to end.
 *
 * <p>{@link ExecutorService#close()} waits for every task without a bound, so one task blocked
 * where an interrupt does not reach (a socket read, a lock wait in the database) would turn a
 * failing test into a hung build. These methods never wait longer than the bound; a thread that
 * outlives it is reported, never waited for.
 */
public final class BoundedShutdown {

  private BoundedShutdown() {}

  /**
   * Cancels every unfinished task with an interrupt ({@code null} entries are skipped), shuts the
   * executor down with {@link ExecutorService#shutdownNow()} and waits at most {@code bound} for
   * its threads to end. An interrupt of the calling thread ends the wait early; its interrupt flag
   * is restored.
   *
   * @return whether every thread of the executor ended within {@code bound}
   */
  public static boolean stop(
      ExecutorService executor, Duration bound, Collection<? extends Future<?>> tasks) {
    tasks.stream().filter(Objects::nonNull).forEach(task -> task.cancel(true));
    executor.shutdownNow();
    try {
      return executor.awaitTermination(bound.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** {@link #stop(ExecutorService, Duration, Collection)} for tasks given one by one. */
  public static boolean stop(ExecutorService executor, Duration bound, Future<?>... tasks) {
    return stop(executor, bound, Arrays.asList(tasks));
  }

  /**
   * {@link #stop(ExecutorService, Duration, Collection)}, failing the test with an {@link
   * AssertionError} when a thread is still running after {@code bound}.
   */
  public static void stopOrFail(
      ExecutorService executor, Duration bound, Collection<? extends Future<?>> tasks) {
    if (!stop(executor, bound, tasks)) {
      throw new AssertionError("Test threads still running " + bound + " after shutdownNow");
    }
  }

  /** {@link #stopOrFail(ExecutorService, Duration, Collection)} for tasks given one by one. */
  public static void stopOrFail(ExecutorService executor, Duration bound, Future<?>... tasks) {
    stopOrFail(executor, bound, Arrays.asList(tasks));
  }
}
