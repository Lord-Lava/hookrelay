package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.time.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Pure unit tests for {@link DispatchControlService}: per-project limits, the saturated-project
 * view the claim uses, deterministic rate windows (injected clock) and thread safety under 32
 * concurrent callers (audit L-11, M-27). Per-endpoint exclusion is enforced by the claim in
 * PostgreSQL and tested in {@code DeliveryStoreIntegrationTest}.
 */
class DispatchControlServiceTest {

  private final DispatchControlService control = new DispatchControlService();

  private final UUID projectA = UUID.randomUUID();
  private final UUID projectB = UUID.randomUUID();

  // ==================== ADMISSION LIMIT TESTS ====================

  @Test
  void givenCapacityLimit_whenAcquiringConcurrently_thenRejectsExcessAcquisitions() {
    assertThat(control.tryAcquire(projectA, 2, 1000)).isTrue();
    assertThat(control.tryAcquire(projectA, 2, 1000)).isTrue();
    assertThat(control.tryAcquire(projectA, 2, 1000)).isFalse(); // project at limit
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(2);

    control.release(projectA);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(1);

    // Now project A has room again
    assertThat(control.tryAcquire(projectA, 2, 1000)).isTrue();
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(2);
  }

  @Test
  void givenOneProjectAtLimit_whenOtherProjectAcquires_thenAdmitted() {
    // Given
    assertThat(control.tryAcquire(projectA, 1, 1000)).isTrue();

    // When
    boolean otherProject = control.tryAcquire(projectB, 1, 1000);

    // Then: limits are per project
    assertThat(otherProject).isTrue();
    assertThat(control.tryAcquire(projectA, 1, 1000)).isFalse();
  }

  @Test
  void givenRateLimit_whenAcquiringRapidly_thenTwentyFirstRejected() {
    // Given: a frozen clock, so all acquisitions fall into the same one-second window
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int i = 0; i < 20; i++) {
      assertThat(rateLimited.tryAcquire(projectA, 100, 20)).isTrue();
    }

    // When
    boolean twentyFirst = rateLimited.tryAcquire(projectA, 100, 20);

    // Then: the project rate (20 per second) rejects it and the counter is unchanged
    assertThat(twentyFirst).isFalse();
    assertThat(rateLimited.projectActiveClaims(projectA)).isEqualTo(20);
  }

  @Test
  void givenRateLimitReached_whenWindowSlides_thenAcquisitionAdmittedAgain() {
    // Given
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int i = 0; i < 20; i++) {
      assertThat(rateLimited.tryAcquire(projectA, 100, 20)).isTrue();
    }
    assertThat(rateLimited.tryAcquire(projectA, 100, 20)).isFalse();

    // When: just over one second later every recorded start is outside the window
    clock.advance(Duration.ofMillis(1001));

    // Then
    assertThat(rateLimited.tryAcquire(projectA, 100, 20)).isTrue();
  }

  @Test
  void givenAcquiredCapacity_whenReleased_thenDecrementsCounters() {
    assertThat(control.tryAcquire(projectA, 5, 1000)).isTrue();
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(1);

    control.release(projectA);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(0);
  }

  @Test
  void givenReleaseWithoutAcquire_whenReleasing_thenDoesNotGoNegative() {
    control.release(projectA); // release without acquire
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(0);
  }

  // ==================== SATURATED PROJECT TESTS ====================

  @Test
  void givenNoActivity_whenSaturatedProjects_thenEmpty() {
    // When
    Set<UUID> saturated = control.saturatedProjects(4, 20);

    // Then
    assertThat(saturated).isEmpty();
  }

  @ParameterizedTest(name = "{0} acquisitions, limit 4 -> saturated={1}")
  @CsvSource({"3, false", "4, true", "5, true"})
  void givenActiveClaims_whenSaturatedProjects_thenSaturatedAtConcurrencyLimit(
      int acquisitions, boolean expectedSaturated) {
    // Given: acquisitions count unconditionally; the rate limit is far away
    for (int i = 0; i < acquisitions; i++) {
      control.acquire(projectA);
    }
    control.acquire(projectB);

    // When
    Set<UUID> saturated = control.saturatedProjects(4, 1000);

    // Then: only project A can reach the limit
    assertThat(saturated.contains(projectA)).isEqualTo(expectedSaturated);
    assertThat(saturated).doesNotContain(projectB);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(acquisitions);
  }

  @Test
  void givenSaturatedByConcurrency_whenOneReleased_thenNoLongerSaturated() {
    // Given
    for (int i = 0; i < 4; i++) {
      control.acquire(projectA);
    }
    assertThat(control.saturatedProjects(4, 1000)).containsExactly(projectA);

    // When
    control.release(projectA);

    // Then
    assertThat(control.saturatedProjects(4, 1000)).isEmpty();
  }

  @Test
  void givenStartsAtRateLimit_whenSaturatedProjects_thenSaturatedUntilWindowSlides() {
    // Given: twenty starts in the same instant, all released again
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int i = 0; i < 20; i++) {
      rateLimited.acquire(projectA);
      rateLimited.release(projectA);
    }

    // When
    Set<UUID> withinWindow = rateLimited.saturatedProjects(4, 20);
    clock.advance(Duration.ofMillis(1001));
    Set<UUID> afterWindow = rateLimited.saturatedProjects(4, 20);

    // Then: saturated by rate alone (nothing in flight), free once the starts age out
    assertThat(rateLimited.projectActiveClaims(projectA)).isZero();
    assertThat(withinWindow).containsExactly(projectA);
    assertThat(afterWindow).isEmpty();
  }

  @Test
  void givenSaturatedProjectsSnapshot_whenStateChanges_thenSnapshotUnchanged() {
    // Given
    control.acquire(projectA);
    Set<UUID> snapshot = control.saturatedProjects(1, 1000);

    // When
    control.release(projectA);
    control.acquire(projectB);

    // Then
    assertThat(snapshot).containsExactly(projectA);
  }

  // ==================== CONCURRENCY TESTS ====================

  private static final int RACERS = 32;
  private static final int ITERATIONS = 200;
  private static final int PROJECT_LIMIT = 4;

  @Test
  void givenThirtyTwoThreads_whenAcquiringConcurrentlyWithLimitFour_thenNeverMoreThanFourActive()
      throws Exception {
    // Given: 32 racers per iteration on one project
    List<String> excesses = new ArrayList<>();
    try (ExecutorService racers = Executors.newFixedThreadPool(RACERS)) {
      for (int iteration = 0; iteration < ITERATIONS; iteration++) {
        DispatchControlService fresh = new DispatchControlService();
        UUID project = UUID.randomUUID();

        // When: every racer is parked on the start barrier, then all acquire at once
        int granted = race(racers, () -> fresh.tryAcquire(project, PROJECT_LIMIT, 100_000));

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
    // Given: every racer repeatedly acquires and releases on one shared project
    UUID project = UUID.randomUUID();
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    AtomicInteger cycles = new AtomicInteger();

    // When
    try (ExecutorService racers = Executors.newFixedThreadPool(RACERS)) {
      for (int iteration = 0; iteration < ITERATIONS; iteration++) {
        race(
            racers,
            () -> {
              try {
                if (control.tryAcquire(project, RACERS, 1_000_000)) {
                  cycles.incrementAndGet();
                  control.release(project);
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
