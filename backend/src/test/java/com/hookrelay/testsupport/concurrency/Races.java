package com.hookrelay.testsupport.concurrency;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one operation on several threads that are released together.
 *
 * <p>A {@link CyclicBarrier} shared by the racers and the caller holds every racer until all of
 * them are ready, so no racer starts before the others are at the gate and execution timing starts
 * only after the gate opens. The gate uses at least {@value #MIN_GATE_TIMEOUT_SECONDS} seconds so
 * short test timeouts do not starve thread startup; each racer's result is then collected with a
 * {@value #TIMEOUT_SECONDS}-second bound.
 *
 * <p>Teardown is bounded as well: whatever the outcome, unfinished racers are cancelled with an
 * interrupt, the pool is shut down with {@link ExecutorService#shutdownNow()} and its termination
 * awaited for at most {@value #TERMINATION_SECONDS} seconds. A racer that survives that (for
 * example one blocked in a socket read, which an interrupt does not wake) is reported, never waited
 * for: as an {@link IllegalStateException} suppressed by the race's own failure, or thrown when the
 * race itself succeeded. The racer threads are daemon threads, so such a racer cannot keep the test
 * JVM alive either. {@link ExecutorService#close()} would instead wait for every racer without a
 * bound, so a hung racer would turn a 20-second failure into a hung build.
 */
public final class Races {

  public static final long TIMEOUT_SECONDS = 20;

  static final long MIN_GATE_TIMEOUT_SECONDS = 3;

  static final long TERMINATION_SECONDS = 5;

  private static final Duration TIMEOUT = Duration.ofSeconds(TIMEOUT_SECONDS);
  private static final Duration MIN_GATE_TIMEOUT = Duration.ofSeconds(MIN_GATE_TIMEOUT_SECONDS);
  private static final Duration TERMINATION_BOUND = Duration.ofSeconds(TERMINATION_SECONDS);

  private Races() {}

  /**
   * Races {@code operation} on {@code threads} threads and returns every result in submission
   * order. The first failure propagates (as the {@link ExecutionException} of that racer).
   */
  public static <T> List<T> race(int threads, Callable<T> operation)
      throws InterruptedException, ExecutionException, TimeoutException {
    return race(threads, operation, TIMEOUT, TERMINATION_BOUND);
  }

  /**
   * {@link #race(int, Callable)} with explicit bounds, for the tests of this class: {@code timeout}
   * bounds each result once the start gate opens, {@code terminationBound} the teardown.
   */
  static <T> List<T> race(
      int threads, Callable<T> operation, Duration timeout, Duration terminationBound)
      throws InterruptedException, ExecutionException, TimeoutException {
    requireRacers(threads);
    Duration gateTimeout = gateTimeoutFor(timeout);
    ExecutorService executor = newRacerPool(threads);
    CyclicBarrier gate = new CyclicBarrier(threads + 1);
    List<Future<T>> futures = submit(executor, threads, operation, gate, gateTimeout);
    List<T> results = new ArrayList<>(threads);
    try {
      awaitGate(gate, gateTimeout);
      for (Future<T> future : futures) {
        results.add(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
      }
    } catch (Throwable failure) {
      // Rethrown unchanged once the racers are stopped; only the teardown outcome is added.
      if (!stop(executor, futures, terminationBound)) {
        failure.addSuppressed(stillRunning(terminationBound));
      }
      throw failure;
    }
    if (!stop(executor, futures, terminationBound)) {
      throw stillRunning(terminationBound);
    }
    return results;
  }

  /**
   * Races {@code operation} on {@code threads} threads and returns every racer's outcome; failures
   * are captured instead of thrown, so a test can assert "exactly one success and n-1 specific
   * failures".
   */
  public static <T> List<Outcome<T>> raceOutcomes(int threads, Callable<T> operation)
      throws InterruptedException, TimeoutException {
    return raceOutcomes(threads, operation, TIMEOUT, TERMINATION_BOUND);
  }

  /**
   * {@link #raceOutcomes(int, Callable)} with explicit bounds, for the tests of this class: {@code
   * timeout} bounds each result once the start gate opens, {@code terminationBound} the teardown.
   */
  static <T> List<Outcome<T>> raceOutcomes(
      int threads, Callable<T> operation, Duration timeout, Duration terminationBound)
      throws InterruptedException, TimeoutException {
    requireRacers(threads);
    Duration gateTimeout = gateTimeoutFor(timeout);
    ExecutorService executor = newRacerPool(threads);
    CyclicBarrier gate = new CyclicBarrier(threads + 1);
    List<Future<T>> futures = submit(executor, threads, operation, gate, gateTimeout);
    List<Outcome<T>> outcomes = new ArrayList<>(threads);
    try {
      awaitGate(gate, gateTimeout);
      for (Future<T> future : futures) {
        try {
          outcomes.add(
              new Outcome.Success<>(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS)));
        } catch (ExecutionException exception) {
          outcomes.add(new Outcome.Failure<>(exception.getCause()));
        }
      }
    } catch (Throwable failure) {
      // Rethrown unchanged once the racers are stopped; only the teardown outcome is added.
      if (!stop(executor, futures, terminationBound)) {
        failure.addSuppressed(stillRunning(terminationBound));
      }
      throw failure;
    }
    if (!stop(executor, futures, terminationBound)) {
      throw stillRunning(terminationBound);
    }
    return outcomes;
  }

  private static ExecutorService newRacerPool(int threads) {
    return Executors.newFixedThreadPool(
        threads, Thread.ofPlatform().daemon().name("racer-", 0).factory());
  }

  private static Duration gateTimeoutFor(Duration executionTimeout) {
    return executionTimeout.compareTo(MIN_GATE_TIMEOUT) > 0 ? executionTimeout : MIN_GATE_TIMEOUT;
  }

  private static void awaitGate(CyclicBarrier gate, Duration gateTimeout)
      throws InterruptedException, TimeoutException {
    try {
      gate.await(gateTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (BrokenBarrierException failure) {
      TimeoutException timeout =
          new TimeoutException(
              "Racers did not reach start gate within " + gateTimeout.toMillis() + " ms");
      timeout.initCause(failure);
      throw timeout;
    }
  }

  private static <T> List<Future<T>> submit(
      ExecutorService executor,
      int threads,
      Callable<T> operation,
      CyclicBarrier gate,
      Duration gateTimeout) {
    List<Future<T>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      futures.add(
          executor.submit(() -> {
            gate.await(gateTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return operation.call();
          }));
    }
    return futures;
  }

  /**
   * Cancels every unfinished racer with an interrupt, shuts the pool down and waits at most {@code
   * terminationBound} for it to terminate.
   *
   * @return whether every racer thread has ended
   */
  private static boolean stop(
      ExecutorService executor, List<? extends Future<?>> futures, Duration terminationBound) {
    return BoundedShutdown.stop(executor, terminationBound, futures);
  }

  private static IllegalStateException stillRunning(Duration terminationBound) {
    return new IllegalStateException(
        "Racers still running " + terminationBound.toMillis() + " ms after cancellation");
  }

  private static void requireRacers(int threads) {
    if (threads < 2) {
      throw new IllegalArgumentException("A race needs at least two threads");
    }
  }

  /** The result of one racer. */
  public sealed interface Outcome<T> {

    /** The racer returned {@code value}. */
    record Success<T>(T value) implements Outcome<T> {}

    /** The racer threw {@code error}. */
    record Failure<T>(Throwable error) implements Outcome<T> {}
  }
}
