package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.time.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link DispatchControlService}: limits, deterministic rate windows (injected
 * clock) and thread safety under 32 concurrent callers (audit L-11, M-27).
 */
class DispatchControlServiceTest {

  private final DispatchControlService control = new DispatchControlService();

  private final UUID projectA = UUID.randomUUID();
  private final UUID projectB = UUID.randomUUID();
  private final UUID endpointA1 = UUID.randomUUID();
  private final UUID endpointA2 = UUID.randomUUID();
  private final UUID endpointB1 = UUID.randomUUID();

  // ==================== ADMISSION LIMIT TESTS ====================

  @Test
  void givenCapacityLimit_whenAcquiringConcurrently_thenRejectsExcessAcquisitions() {
    assertThat(control.tryAcquire(projectA, endpointA1, 2, 1, 1000, 1000)).isTrue();
    assertThat(control.tryAcquire(projectA, endpointA2, 2, 1, 1000, 1000)).isTrue();
    assertThat(control.tryAcquire(projectA, endpointA1, 2, 1, 1000, 1000))
        .isFalse(); // project at limit
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(2);

    control.release(projectA, endpointA1);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(1);

    // Now project A has room again
    assertThat(control.tryAcquire(projectA, endpointA1, 2, 1, 1000, 1000)).isTrue();
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(2);
  }

  @Test
  void givenEndpointLimit_whenAcquiringConcurrently_thenRejectsExcessAcquisitions() {
    assertThat(control.tryAcquire(projectA, endpointA1, 100, 1, 1000, 1000)).isTrue();
    assertThat(control.tryAcquire(projectA, endpointA1, 100, 1, 1000, 1000))
        .isFalse(); // endpoint at limit
    assertThat(control.tryAcquire(projectA, endpointA2, 100, 1, 1000, 1000))
        .isTrue(); // different endpoint OK
    assertThat(control.tryAcquire(projectB, endpointA1, 100, 1, 1000, 1000))
        .isFalse(); // endpoint at limit across projects
    assertThat(control.tryAcquire(projectB, endpointB1, 100, 1, 1000, 1000))
        .isTrue(); // different endpoint OK
  }

  @Test
  void givenRateLimit_whenAcquiringRapidly_thenTwentyFirstRejected() {
    // Given: a frozen clock, so all acquisitions fall into the same one-second window
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int i = 0; i < 20; i++) {
      assertThat(rateLimited.tryAcquire(projectA, endpointA1, 100, 100, 20, 100)).isTrue();
    }

    // When
    boolean twentyFirst = rateLimited.tryAcquire(projectA, endpointA1, 100, 100, 20, 100);

    // Then: the project rate (20 per second) rejects it and the counters are unchanged
    assertThat(twentyFirst).isFalse();
    assertThat(rateLimited.projectActiveClaims(projectA)).isEqualTo(20);
    assertThat(rateLimited.endpointActiveClaims(endpointA1)).isEqualTo(20);
  }

  @Test
  void givenRateLimitReached_whenWindowSlides_thenAcquisitionAdmittedAgain() {
    // Given
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int i = 0; i < 20; i++) {
      assertThat(rateLimited.tryAcquire(projectA, endpointA1, 100, 100, 20, 100)).isTrue();
    }
    assertThat(rateLimited.tryAcquire(projectA, endpointA1, 100, 100, 20, 100)).isFalse();

    // When: just over one second later every recorded start is outside the window
    clock.advance(Duration.ofMillis(1001));

    // Then
    assertThat(rateLimited.tryAcquire(projectA, endpointA1, 100, 100, 20, 100)).isTrue();
  }

  @Test
  void givenAcquiredCapacity_whenReleased_thenDecrementsCounters() {
    assertThat(control.tryAcquire(projectA, endpointA1, 5, 5, 1000, 1000)).isTrue();
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(1);
    assertThat(control.endpointActiveClaims(endpointA1)).isEqualTo(1);

    control.release(projectA, endpointA1);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(0);
    assertThat(control.endpointActiveClaims(endpointA1)).isEqualTo(0);
  }

  @Test
  void givenReleaseWithoutAcquire_whenReleasing_thenDoesNotGoNegative() {
    control.release(projectA, endpointA1); // release without acquire
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(0);
    assertThat(control.endpointActiveClaims(endpointA1)).isEqualTo(0);
  }

  // ==================== CONCURRENCY TESTS ====================

  private static final int RACERS = 32;
  private static final int ITERATIONS = 200;
  private static final int PROJECT_LIMIT = 4;

  @Test
  void givenThirtyTwoThreads_whenAcquiringConcurrentlyWithLimitFour_thenNeverMoreThanFourActive()
      throws Exception {
    // Given: 32 racers per iteration, each on its own endpoint, so only the project limit binds
    List<String> excesses = new ArrayList<>();
    try (ExecutorService racers = Executors.newFixedThreadPool(RACERS)) {
      for (int iteration = 0; iteration < ITERATIONS; iteration++) {
        DispatchControlService fresh = new DispatchControlService();
        UUID project = UUID.randomUUID();

        // When: every racer is parked on the start barrier, then all acquire at once
        int granted =
            race(
                racers,
                () ->
                    fresh.tryAcquire(
                        project, UUID.randomUUID(), PROJECT_LIMIT, 1, 100_000, 100_000));

        // Then (collected): no iteration grants more than the project limit
        int active = fresh.projectActiveClaims(project);
        if (granted > PROJECT_LIMIT || active > PROJECT_LIMIT) {
          excesses.add("iteration " + iteration + ": granted=" + granted + " active=" + active);
        }
      }
    }
    assertThat(excesses)
        .as("iterations exceeding the limit (failed %d of %d)", excesses.size(), ITERATIONS)
        .isEmpty();
  }

  @Test
  void givenConcurrentAcquireReleaseCycles_whenRacing_thenNoExceptionAndCountersReturnToZero()
      throws Exception {
    // Given: every racer repeatedly acquires and releases on one shared project and endpoint
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    AtomicInteger cycles = new AtomicInteger();

    // When
    try (ExecutorService racers = Executors.newFixedThreadPool(RACERS)) {
      for (int iteration = 0; iteration < ITERATIONS; iteration++) {
        race(
            racers,
            () -> {
              try {
                if (control.tryAcquire(project, endpoint, RACERS, RACERS, 1_000_000, 1_000_000)) {
                  cycles.incrementAndGet();
                  control.release(project, endpoint);
                }
              } catch (RuntimeException failure) {
                failures.add(failure);
              }
              return false;
            });
      }
    }

    // Then
    assertThat(failures).as("exceptions thrown by tryAcquire/release").isEmpty();
    assertThat(cycles.get()).isPositive();
    assertThat(control.projectActiveClaims(project)).isZero();
    assertThat(control.endpointActiveClaims(endpoint)).isZero();
  }

  /** Releases {@value #RACERS} racers together and returns how many returned {@code true}. */
  private static int race(ExecutorService racers, Callable<Boolean> attempt) throws Exception {
    CountDownLatch ready = new CountDownLatch(RACERS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> results = new ArrayList<>(RACERS);
    for (int racer = 0; racer < RACERS; racer++) {
      results.add(
          racers.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) {
              throw new IllegalStateException("start barrier not released");
            }
            return attempt.call();
          }));
    }
    assertThat(ready.await(10, TimeUnit.SECONDS)).as("all racers parked").isTrue();
    start.countDown();
    int granted = 0;
    for (Future<Boolean> result : results) {
      if (result.get(10, TimeUnit.SECONDS)) {
        granted++;
      }
    }
    return granted;
  }
}
