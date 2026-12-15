package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.time.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Pure unit tests for {@link DispatchControlService}: the counters, the saturated-project view the
 * claim uses, deterministic rate windows (injected clock), thread safety under 32 concurrent
 * callers (audit L-11, M-27) and the production admission path through the real {@link
 * DeliveryDispatcher} ({@code saturatedProjects}, then the claim, then {@code acquire} per claimed
 * row, with releases from worker threads), including ADR-017's approximate per-instance bound.
 * Every executor is torn down with a bounded wait. Per-endpoint exclusion is enforced by the claim
 * in PostgreSQL and tested in {@code DeliveryStoreIntegrationTest}.
 */
class DispatchControlServiceTest {

  private final DispatchControlService control = new DispatchControlService();

  private final UUID projectA = UUID.randomUUID();
  private final UUID projectB = UUID.randomUUID();

  // ==================== COUNTER TESTS ====================

  @Test
  void givenAcquiredCapacity_whenReleased_thenDecrementsCounters() {
    // Given
    control.acquire(projectA);
    control.acquire(projectA);
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(2);

    // When
    control.release(projectA);

    // Then
    assertThat(control.projectActiveClaims(projectA)).isEqualTo(1);
    assertThat(control.projectActiveClaims(projectB)).isZero();
  }

  @Test
  void givenReleaseWithoutAcquire_whenReleasing_thenDoesNotGoNegative() {
    // When
    control.release(projectA);

    // Then
    assertThat(control.projectActiveClaims(projectA)).isZero();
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

  // ==================== RATE ADMISSION TESTS ====================

  @Test
  void givenNoProjectAtItsStartRate_whenUntilRateAdmission_thenEmpty() {
    // Given: two starts below a rate of three, and a project at its concurrency limit only
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    rateLimited.acquire(projectA);
    rateLimited.acquire(projectA);

    // When
    var until = rateLimited.untilRateAdmission(3);

    // Then: concurrency saturation is released by a finished attempt, not by the clock
    assertThat(until).isEmpty();
  }

  /**
   * Starts 100 ms apart from 0 ms and "now" 100 ms after the last one. With three starts and a rate
   * of three, the start at 0 ms leaves the window at 1,000 ms; with five starts (an overshoot) and
   * a rate of three, the third oldest (200 ms) must leave first, at 1,200 ms.
   */
  @ParameterizedTest(name = "starts={0} rate={1} -> {2} ms")
  @CsvSource({"3, 3, 700", "5, 3, 700", "5, 4, 600", "5, 5, 500"})
  void givenProjectAtItsStartRate_whenUntilRateAdmission_thenTimeUntilEnoughStartsLeaveTheWindow(
      int starts, int rate, long expectedMillis) {
    // Given
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    for (int index = 0; index < starts; index++) {
      if (index > 0) {
        clock.advance(Duration.ofMillis(100));
      }
      rateLimited.acquire(projectA);
      rateLimited.release(projectA);
    }
    clock.advance(Duration.ofMillis(100));

    // When
    var until = rateLimited.untilRateAdmission(rate);

    // Then
    assertThat(until).contains(Duration.ofMillis(expectedMillis));
  }

  @Test
  void givenTwoProjectsAtTheirStartRate_whenUntilRateAdmission_thenTheEarlierAdmission() {
    // Given: project A's two starts at 0 ms, project B's two at 400 ms; now 500 ms
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    rateLimited.acquire(projectA);
    rateLimited.acquire(projectA);
    clock.advance(Duration.ofMillis(400));
    rateLimited.acquire(projectB);
    rateLimited.acquire(projectB);
    clock.advance(Duration.ofMillis(100));

    // When
    var until = rateLimited.untilRateAdmission(2);

    // Then: A may start again at 1,000 ms
    assertThat(until).contains(Duration.ofMillis(500));
  }

  @Test
  void givenStartsOlderThanTheWindow_whenUntilRateAdmission_thenEmptyAndNeverNegative() {
    // Given: two starts at 0 ms with a rate of two, then exactly one window later
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    DispatchControlService rateLimited = new DispatchControlService(clock);
    rateLimited.acquire(projectA);
    rateLimited.acquire(projectA);
    clock.advance(Duration.ofSeconds(1));

    // When: at the window's edge the starts still count, and admission is due at once
    var atEdge = rateLimited.untilRateAdmission(2);
    clock.advance(Duration.ofMillis(1));
    var afterEdge = rateLimited.untilRateAdmission(2);

    // Then
    assertThat(atEdge).contains(Duration.ZERO);
    assertThat(afterEdge).isEmpty();
  }

  @Test
  void givenNonPositiveRate_whenUntilRateAdmission_thenRejected() {
    // When / Then
    assertThatThrownBy(() -> control.untilRateAdmission(0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== PRODUCTION ADMISSION PATH TESTS ====================

  private static final int PROJECT_LIMIT = 4;
  private static final int WORKERS = 32;
  private static final int POLLS = 2_000;
  private static final int RACERS = 32;
  private static final int ITERATIONS = 200;
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String INSTANCE_ID = "admission-node";

  /**
   * ADR-017's documented bound, per instance: the claim skips a saturated project, but a project
   * just below its limit can be claimed one full per-project batch ({@code
   * maxConcurrentPerProject}) more, so at most {@code 2 x limit - 1} of its attempts are in flight
   * on one instance.
   */
  private static final int APPROXIMATE_BOUND = 2 * PROJECT_LIMIT - 1;

  @Test
  void givenProjectJustBelowItsLimit_whenDispatcherPolls_thenOvershootIsAtMostOneProjectBatch() {
    // Given: the real dispatcher's admission path (saturatedProjects -> claim -> acquire); the
    // claim returns as many rows of the project as it may, and attempts are held by the executor
    RecordingControl admission = new RecordingControl();
    UUID project = UUID.randomUUID();
    List<Runnable> held = new ArrayList<>();
    DeliveryDispatcher dispatcher =
        dispatcher(
            admission, claimingUpToTheBatch(project, new AtomicInteger()), held::add, WORKERS);
    dispatcher.start();
    dispatcher.pollAndDispatch();
    assertThat(admission.projectActiveClaims(project)).isEqualTo(PROJECT_LIMIT);
    dispatcher.pollAndDispatch();
    assertThat(admission.projectActiveClaims(project))
        .as("saturated: skipped")
        .isEqualTo(PROJECT_LIMIT);

    // When: one attempt ends, so the project is one below its limit at the next poll
    held.removeFirst().run();
    dispatcher.pollAndDispatch();

    // Then: the claim took one whole per-project batch, the documented overshoot, and no more
    assertThat(admission.projectActiveClaims(project)).isEqualTo(APPROXIMATE_BOUND);
    dispatcher.pollAndDispatch();
    assertThat(admission.projectActiveClaims(project)).isEqualTo(APPROXIMATE_BOUND);
    held.forEach(Runnable::run);
    assertThat(admission.projectActiveClaims(project)).isZero();
  }

  @Test
  void
      givenWorkerThreadsReleasingWhileDispatcherPolls_whenRacing_thenBoundHoldsAndCountersReturnToZero()
          throws Exception {
    // Given: 32 worker threads finish attempts (and release admission) while the poller thread
    // reads saturatedProjects, claims and acquires, as in production
    RecordingControl admission = new RecordingControl();
    UUID project = UUID.randomUUID();
    AtomicInteger claimedRows = new AtomicInteger();
    ThreadPoolExecutor workers = daemonPool(WORKERS);
    DeliveryWorker worker = mock(DeliveryWorker.class);
    when(worker.process(any(), any(), any(), anyLong()))
        .thenAnswer(invocation -> {
          spinMicros(ThreadLocalRandom.current().nextInt(50));
          return DeliveryStatus.DELIVERED;
        });
    DeliveryDispatcher dispatcher =
        dispatcher(admission, claimingUpToTheBatch(project, claimedRows), worker, workers, WORKERS);
    dispatcher.start();
    try {
      // When
      for (int poll = 0; poll < POLLS; poll++) {
        dispatcher.pollAndDispatch();
      }
      dispatcher.stop();

      // Then: never more than one batch over the limit (the deterministic test above shows the
      // bound is reached); every claimed row was acquired once and released once
      assertThat(dispatcher.inFlight()).isZero();
      assertThat(admission.peak(project))
          .as("peak in flight (limit %d)", PROJECT_LIMIT)
          .isPositive()
          .isLessThanOrEqualTo(APPROXIMATE_BOUND);
      assertThat(claimedRows.get()).isPositive();
      assertThat(admission.acquisitions()).isEqualTo(claimedRows.get());
      assertThat(admission.releases()).isEqualTo(claimedRows.get());
      assertThat(admission.projectActiveClaims(project)).isZero();
      assertThat(admission.failures()).as("exceptions in acquire or release").isEmpty();
    } finally {
      BoundedShutdown.stopOrFail(workers, BOUND, List.of());
    }
  }

  @Test
  void givenConcurrentAcquireReleaseCycles_whenRacing_thenNoExceptionAndCountersReturnToZero()
      throws Exception {
    // Given: every racer acquires and then releases on one shared project
    UUID project = UUID.randomUUID();
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    AtomicInteger cycles = new AtomicInteger();
    ThreadPoolExecutor racers = daemonPool(RACERS);
    List<Future<Boolean>> pending = new ArrayList<>();
    try {
      // When
      for (int iteration = 0; iteration < ITERATIONS; iteration++) {
        race(
            racers,
            pending,
            () -> {
              try {
                control.acquire(project);
                cycles.incrementAndGet();
                control.release(project);
              } catch (RuntimeException failure) {
                failures.add(failure);
              }
              return true;
            });
      }
    } finally {
      BoundedShutdown.stopOrFail(racers, BOUND, pending);
    }

    // Then
    assertThat(failures).as("exceptions thrown by acquire/release").isEmpty();
    assertThat(cycles.get()).isEqualTo(RACERS * ITERATIONS);
    assertThat(control.projectActiveClaims(project)).isZero();
  }

  // ==================== HELPERS ====================

  /** A dispatcher over {@code store}'s claim with per-project limit {@value #PROJECT_LIMIT}. */
  private static DeliveryDispatcher dispatcher(
      DispatchControlService admission, DeliveryStore store, Executor executor, int workers) {
    return dispatcher(admission, store, mock(DeliveryWorker.class), executor, workers);
  }

  private static DeliveryDispatcher dispatcher(
      DispatchControlService admission,
      DeliveryStore store,
      DeliveryWorker worker,
      Executor executor,
      int workers) {
    return new DeliveryDispatcher(
        store,
        worker,
        admission,
        new DeliveryDispatcherProperties(
            true, null, workers, LEASE, null, PROJECT_LIMIT, 100_000, INSTANCE_ID, 0, 0, null),
        executor,
        workers,
        BOUND,
        new SimpleMeterRegistry());
  }

  /**
   * A store whose claim behaves like {@code claimBatch} for one project with unlimited due work:
   * nothing when the project is in the saturated set, otherwise {@code min(free, perProjectBatch)}
   * fresh {@code IN_PROGRESS} rows, counted in {@code claimedRows}.
   */
  private static DeliveryStore claimingUpToTheBatch(UUID project, AtomicInteger claimedRows) {
    DeliveryStore store = mock(DeliveryStore.class);
    when(store.claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt()))
        .thenAnswer(invocation -> {
          int free = invocation.getArgument(2);
          int perProjectBatch = invocation.getArgument(3);
          Collection<?> saturated = invocation.getArgument(4);
          if (saturated.contains(project)) return List.of();
          List<Delivery> claimed = new ArrayList<>();
          for (int row = 0; row < Math.min(free, perProjectBatch); row++) {
            claimed.add(
                Delivery.builder()
                    .id(UUID.randomUUID())
                    .projectId(project)
                    .endpointId(UUID.randomUUID())
                    .status(DeliveryStatus.IN_PROGRESS)
                    .leaseOwner(INSTANCE_ID)
                    .leaseToken(UUID.randomUUID())
                    .build());
          }
          claimedRows.addAndGet(claimed.size());
          return claimed;
        });
    return store;
  }

  /** Busy-waits {@code micros} microseconds: simulated attempt work, not synchronisation. */
  private static void spinMicros(long micros) {
    long until = System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(micros);
    while (System.nanoTime() < until) {
      Thread.onSpinWait();
    }
  }

  private static ThreadPoolExecutor daemonPool(int threads) {
    return new ThreadPoolExecutor(
        threads,
        threads,
        0,
        TimeUnit.MILLISECONDS,
        new LinkedBlockingQueue<>(),
        Thread.ofPlatform().daemon().name("admission-test-", 0).factory());
  }

  /**
   * Releases {@value #RACERS} racers together and waits for them; their futures are added to {@code
   * pending} first, so the caller's bounded shutdown can cancel any that hang.
   */
  private static void race(
      ExecutorService racers, List<Future<Boolean>> pending, Callable<Boolean> attempt)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(RACERS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> results = new ArrayList<>(RACERS);
    for (int racer = 0; racer < RACERS; racer++) {
      results.add(
          racers.submit(() -> {
            ready.countDown();
            if (!start.await(BOUND.toSeconds(), TimeUnit.SECONDS)) {
              throw new IllegalStateException("start barrier not released");
            }
            return attempt.call();
          }));
    }
    pending.addAll(results);
    assertThat(ready.await(BOUND.toSeconds(), TimeUnit.SECONDS)).as("all racers parked").isTrue();
    start.countDown();
    for (Future<Boolean> result : results) {
      assertThat(result.get(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    }
    pending.removeAll(results);
  }

  /**
   * The production service, recording each project's peak in-flight count right after every
   * acquisition and any exception from acquire or release.
   */
  private static final class RecordingControl extends DispatchControlService {

    private final Map<UUID, Integer> peaks = new ConcurrentHashMap<>();
    private final AtomicInteger acquisitions = new AtomicInteger();
    private final AtomicInteger releases = new AtomicInteger();
    private final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();

    @Override
    public void acquire(UUID projectId) {
      try {
        super.acquire(projectId);
        acquisitions.incrementAndGet();
        peaks.merge(projectId, projectActiveClaims(projectId), Math::max);
      } catch (RuntimeException failure) {
        failures.add(failure);
        throw failure;
      }
    }

    @Override
    public void release(UUID projectId) {
      try {
        super.release(projectId);
        releases.incrementAndGet();
      } catch (RuntimeException failure) {
        failures.add(failure);
        throw failure;
      }
    }

    int peak(UUID projectId) {
      return peaks.getOrDefault(projectId, 0);
    }

    int acquisitions() {
      return acquisitions.get();
    }

    int releases() {
      return releases.get();
    }

    List<Throwable> failures() {
      return List.copyOf(failures);
    }
  }
}
