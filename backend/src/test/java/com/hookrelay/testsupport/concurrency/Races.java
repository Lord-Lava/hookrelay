package com.hookrelay.testsupport.concurrency;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
 * <p>A {@link CyclicBarrier} sized to the thread count holds every racer until all of them are
 * ready, so no racer starts before the others are at the gate. Each racer's result is collected
 * with a {@value #TIMEOUT_SECONDS}-second bound.
 */
public final class Races {

  public static final long TIMEOUT_SECONDS = 20;

  private static final Duration TIMEOUT = Duration.ofSeconds(TIMEOUT_SECONDS);

  private Races() {}

  /**
   * Races {@code operation} on {@code threads} threads and returns every result in submission
   * order. The first failure propagates (as the {@link ExecutionException} of that racer).
   */
  public static <T> List<T> race(int threads, Callable<T> operation)
      throws InterruptedException, ExecutionException, TimeoutException {
    requireRacers(threads);
    List<T> results = new ArrayList<>(threads);
    try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
      for (Future<T> future : submit(executor, threads, operation)) {
        results.add(future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
      }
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
    requireRacers(threads);
    List<Outcome<T>> outcomes = new ArrayList<>(threads);
    try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
      for (Future<T> future : submit(executor, threads, operation)) {
        try {
          outcomes.add(
              new Outcome.Success<>(future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)));
        } catch (ExecutionException exception) {
          outcomes.add(new Outcome.Failure<>(exception.getCause()));
        }
      }
    }
    return outcomes;
  }

  private static <T> List<Future<T>> submit(
      ExecutorService executor, int threads, Callable<T> operation) {
    CyclicBarrier gate = new CyclicBarrier(threads);
    List<Future<T>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      futures.add(
          executor.submit(() -> {
            gate.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return operation.call();
          }));
    }
    return futures;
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
