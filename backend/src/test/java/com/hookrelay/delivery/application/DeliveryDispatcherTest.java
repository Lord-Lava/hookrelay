package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.DeliveryStore.HousekeepingBatch;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Pure unit tests for {@link DeliveryDispatcher}: the claim budget, the per-project admission
 * around the batch claim, the hand-off to the worker pool, the {@code WORKER_SATURATED} hand-back,
 * the completion-triggered dispatch round (remediation step R5.4b, finding F2), the control-row
 * self-heal and endpoint reconciliation on the recovery tick, the bounded housekeeping batches
 * (which take no admission) and the stop flag. The executor is a stub: {@link #held} keeps
 * submitted attempts until a test runs them, {@link Runnable#run} runs them inline. Real threads,
 * PostgreSQL and TLS are covered by {@code DeliveryExecutionIsolationIntegrationTest} and {@code
 * DeliveryDispatcherLifecycleIntegrationTest}; claim fairness and exclusivity by {@code
 * DeliveryStoreIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryDispatcherTest {

  private static final String INSTANCE_ID = "unit-node-1";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);
  private static final int PER_PROJECT = 4;

  /** The dispatchers' {@code max-concurrent-claims}, passed to every claim as its widest claim. */
  private static final int WIDEST_CLAIM = 4;

  private static final int RATE_PER_PROJECT = 20;
  private static final int DEFAULT_BATCH = 500;
  private static final int SMALL_BATCH = 10;
  private static final int MAX_BATCHES = 3;

  @Mock private DeliveryStore deliveryStore;
  @Mock private DeliveryWorker deliveryWorker;
  @Mock private DispatchControlService dispatchControl;

  private final DeliveryDispatcherProperties properties =
      new DeliveryDispatcherProperties(true, null, 4, LEASE, null, 0, 0, INSTANCE_ID, 0, 0, null);
  private final List<Runnable> held = new ArrayList<>();
  private final Executor holding = held::add;
  private final UUID projectId = UUID.randomUUID();
  private SimpleMeterRegistry meters;

  @BeforeEach
  void resetHeldAttempts() {
    held.clear();
    meters = new SimpleMeterRegistry();
    // The store's typed housekeeping batches (an unstubbed mock would return null): nothing found
    lenient()
        .when(deliveryStore.recoverExpiredLeases(anyInt()))
        .thenReturn(HousekeepingBatch.EMPTY);
    lenient().when(deliveryStore.expireHorizons(anyInt())).thenReturn(HousekeepingBatch.EMPTY);
  }

  // ==================== CLAIM BUDGET TESTS ====================

  @Test
  void givenSomeWorkersBusy_whenPoll_thenClaimsOnlyFreeWorkers() {
    // Given: four workers, three already running held attempts
    DeliveryDispatcher dispatcher = started(holding, 4);
    claimReturns(4, claimed(3));
    dispatcher.pollAndDispatch();
    assertThat(dispatcher.inFlight()).isEqualTo(3);
    claimReturns(1, List.of());

    // When
    dispatcher.pollAndDispatch();

    // Then: the second claim asks for the one free worker
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 1, PER_PROJECT, Set.of(), WIDEST_CLAIM);
    assertThat(held).hasSize(3);
  }

  @Test
  void givenPoolFull_whenPoll_thenNoClaimAttempted() {
    // Given: both workers busy
    DeliveryDispatcher dispatcher = started(holding, 2);
    claimReturns(2, claimed(2));
    dispatcher.pollAndDispatch();

    // When
    dispatcher.pollAndDispatch();

    // Then: the second poll neither asks for admission nor claims
    verify(deliveryStore, times(1))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    verify(dispatchControl, times(1)).saturatedProjects(anyInt(), anyInt());
    verifyNoMoreInteractions(deliveryStore);
    assertThat(dispatcher.inFlight()).isEqualTo(2);
  }

  @Test
  void givenFewerDueThanFree_whenPoll_thenUnusedReservationsReturned() {
    // Given: four free workers, one claimable delivery
    DeliveryDispatcher dispatcher = started(holding, 4);
    claimReturns(4, claimed(1));

    // When
    dispatcher.pollAndDispatch();

    // Then
    assertThat(held).hasSize(1);
    assertThat(dispatcher.inFlight()).isEqualTo(1);
  }

  @Test
  void givenNothingDue_whenPoll_thenAllReservationsReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);

    // When: the mocked claim returns no rows
    dispatcher.pollAndDispatch();

    // Then
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM);
    verify(dispatchControl, never()).acquire(any());
    assertThat(dispatcher.inFlight()).isZero();
  }

  // ==================== ADMISSION TESTS ====================

  @Test
  void givenSaturatedProjects_whenPoll_thenClaimSkipsThem() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    UUID saturatedProject = UUID.randomUUID();
    when(dispatchControl.saturatedProjects(PER_PROJECT, RATE_PER_PROJECT))
        .thenReturn(Set.of(saturatedProject));

    // When
    dispatcher.pollAndDispatch();

    // Then: the per-project limits reach the claim as projects to skip and as the batch cap
    verify(deliveryStore)
        .claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(saturatedProject), WIDEST_CLAIM);
  }

  @Test
  void givenClaimedDeliveries_whenPoll_thenEachCountedAgainstItsProject() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    claimReturns(4, claimed(2));

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(dispatchControl, times(2)).acquire(projectId);
    verify(dispatchControl, never()).release(any());
  }

  @Test
  void givenHeldAttemptFinishes_whenItRuns_thenAdmissionAndWorkerReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    Delivery due = claimed(1).getFirst();
    claimReturns(4, List.of(due));
    dispatcher.pollAndDispatch();

    // When: the worker runs the attempt
    held.getFirst().run();

    // Then
    verify(deliveryWorker).process(eq(projectId), eq(due.id()), eq(due.leaseToken()), anyLong());
    verify(dispatchControl).release(projectId);
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenClaimCommitted_whenAttemptRuns_thenWorkerGetsTheClaimTimeForClaimToStart() {
    // Given: a claim that returns one delivery, its attempt held until the test runs it; the
    // claim records when it returned, that is, after its transaction committed
    DeliveryDispatcher dispatcher = started(holding, 4);
    Delivery due = claimed(1).getFirst();
    AtomicLong claimReturned = new AtomicLong();
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenAnswer(invocation -> {
          claimReturned.set(System.nanoTime());
          return List.of(due);
        });
    dispatcher.pollAndDispatch();
    long afterPoll = System.nanoTime();

    // When: the worker thread runs the attempt later
    held.getFirst().run();

    // Then: the worker is told when the claim committed, not when it started (R9.2-GD2-ISOLATION)
    ArgumentCaptor<Long> claimedAt = ArgumentCaptor.forClass(Long.class);
    verify(deliveryWorker)
        .process(eq(projectId), eq(due.id()), eq(due.leaseToken()), claimedAt.capture());
    assertThat(claimedAt.getValue()).isBetween(claimReturned.get(), afterPoll);
  }

  @Test
  void givenAttemptThrows_whenItRuns_thenAdmissionAndWorkerStillReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(Runnable::run, 4);
    Delivery due = claimed(1).getFirst();
    claimReturns(4, List.of(due));
    when(deliveryWorker.process(eq(projectId), eq(due.id()), eq(due.leaseToken()), anyLong()))
        .thenThrow(new IllegalStateException("finish failed"));

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(dispatchControl).release(projectId);
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenClaimThrows_whenPoll_thenWorkersReturnedAndNothingSubmitted() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    dispatcher.pollAndDispatch();

    // Then
    assertThat(held).isEmpty();
    verify(dispatchControl, never()).acquire(any());
    assertThat(dispatcher.inFlight()).isZero();
  }

  // ==================== COMPLETION TRIGGER TESTS ====================

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void
      givenStartedDispatcher_whenFirstDispatchRound_thenClaimsWithoutWaitingForThePollingInterval() {
    // Given: a polling interval of one hour; the test times out long before it
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofHours(1));

    // When
    dispatcher.dispatchRound();

    // Then: the first round after start claims for every free worker at once
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM);
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void givenAttemptsFinishedSinceTheLastClaim_whenDispatchRound_thenOneClaimTakesEveryFreeWorker() {
    // Given: a polling interval of one hour; four held attempts, three of which then finish
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofHours(1));
    claimReturns(4, claimed(4));
    dispatcher.dispatchRound();
    held.subList(0, 3).forEach(Runnable::run);

    // When
    dispatcher.dispatchRound();

    // Then: the three completions coalesced into one prompt claim for exactly the free workers
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 3, PER_PROJECT, Set.of(), WIDEST_CLAIM);
    verify(deliveryStore, times(2))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    assertThat(dispatcher.inFlight()).isEqualTo(1);
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void givenWorkerFinishesWhileARoundClaims_whenNextDispatchRound_thenClaimsWithoutWaiting() {
    // Given: a polling interval of one hour and two held attempts; one finishes, so the next
    // round claims at once, and the other finishes while that round's claim runs
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofHours(1));
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenReturn(claimed(2))
        .thenReturn(List.of());
    dispatcher.dispatchRound();
    held.getFirst().run();
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 3, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenAnswer(invocation -> {
          held.get(1).run();
          return List.of();
        });
    dispatcher.dispatchRound();

    // When: this round would wait an hour if the completion during the claim had been lost
    dispatcher.dispatchRound();

    // Then: the third claim followed at once, for all four workers
    verify(deliveryStore, times(2))
        .claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM);
    verify(deliveryStore, times(3))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenNoAttemptFinishes_whenDispatchRound_thenWaitsPollingMinusMinimumIntervalThenClaims() {
    // Given: polling interval 40 ms and the default minimum of 25 ms, so the wait is 15 ms; the
    // first round after start has claimed
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofMillis(40));
    dispatcher.dispatchRound();

    // When
    long start = System.nanoTime();
    dispatcher.dispatchRound();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then: the bounded wait, then one more claim
    verify(deliveryStore, times(2))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    assertThat(elapsed)
        .isGreaterThanOrEqualTo(Duration.ofMillis(15))
        .isLessThan(Duration.ofSeconds(2));
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS)
  void givenProjectHeldBackByItsStartRate_whenDispatchRound_thenWaitsOnlyUntilItsAdmissionFrees() {
    // Given: a polling interval of one hour, the first round has claimed, and a project at its
    // start rate may start again in 30 ms
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofHours(1));
    dispatcher.dispatchRound();
    when(dispatchControl.untilRateAdmission(RATE_PER_PROJECT))
        .thenReturn(Optional.of(Duration.ofMillis(30)));

    // When
    long start = System.nanoTime();
    dispatcher.dispatchRound();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then: the round claimed again once the admission freed, not after the polling interval
    verify(deliveryStore, times(2))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    assertThat(elapsed).isGreaterThanOrEqualTo(Duration.ofMillis(30));
  }

  @Test
  void givenRoundWaitingForAFinishedAttempt_whenDispatcherStops_thenRoundEndsWithoutClaiming()
      throws Exception {
    // Given: a polling interval of one hour; on the loop thread the first round claims, then the
    // second waits for a finished attempt
    DeliveryDispatcher dispatcher = startedWithPolling(Duration.ofHours(1));
    CountDownLatch claimed = new CountDownLatch(1);
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenAnswer(invocation -> {
          claimed.countDown();
          return List.of();
        });
    ExecutorService loop = Executors.newSingleThreadExecutor();
    Future<?> rounds = null;
    try {
      rounds =
          loop.submit(() -> {
            dispatcher.dispatchRound();
            dispatcher.dispatchRound();
          });
      assertThat(claimed.await(5, TimeUnit.SECONDS)).as("the first round claimed").isTrue();

      // When
      dispatcher.stop();

      // Then: the second round ends with the stop, not after the polling interval, and claims
      // nothing whether it was already waiting or not
      rounds.get(5, TimeUnit.SECONDS);
      assertThat(dispatcher.isRunning()).isFalse();
      verify(deliveryStore, times(1))
          .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    } finally {
      BoundedShutdown.stopOrFail(loop, Duration.ofSeconds(5), rounds);
    }
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "null",
      value = {"PT0.25S, null, PT0.025S", "PT0.01S, null, PT0.01S", "PT0.25S, PT0.04S, PT0.04S"})
  void givenClaimIntervals_whenConfigureTasks_thenDispatchRoundRunsWithTheBoundMinimumAsFixedDelay(
      Duration pollingInterval, Duration minClaimInterval, Duration expectedDelay) {
    // Given: an omitted minimum defaults to the shorter of 25 ms and the polling interval
    DeliveryDispatcher dispatcher =
        new DeliveryDispatcher(
            deliveryStore,
            deliveryWorker,
            dispatchControl,
            new DeliveryDispatcherProperties(
                true, pollingInterval, 4, LEASE, null, 0, 0, INSTANCE_ID, 0, 0, minClaimInterval),
            holding,
            4,
            DRAIN_TIMEOUT,
            meters);
    ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();

    // When
    dispatcher.configureTasks(registrar);

    // Then: the scheduler's delay is the record's value, not a placeholder default
    assertThat(registrar.getFixedDelayTaskList())
        .singleElement()
        .satisfies(task -> {
          assertThat(task.getIntervalDuration()).isEqualTo(expectedDelay);
          assertThat(task.getInitialDelayDuration()).isZero();
        });
  }

  @Test
  void givenObservationRegistry_whenRegisteredDispatchRoundRuns_thenObservedAsScheduledMethod() {
    // Given: the registry Spring Boot's scheduling configurer sets, here after configureTasks ran
    DeliveryDispatcher dispatcher = dispatcher(holding, 4);
    ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();
    dispatcher.configureTasks(registrar);
    List<String> observed = new ArrayList<>();
    ObservationRegistry observations = ObservationRegistry.create();
    observations
        .observationConfig()
        .observationHandler(
            new ObservationHandler<>() {
              @Override
              public void onStart(Observation.Context context) {
                observed.add(context.getName());
              }

              @Override
              public boolean supportsContext(Observation.Context context) {
                return true;
              }
            });
    registrar.setObservationRegistry(observations);
    Runnable round = registrar.getFixedDelayTaskList().getFirst().getRunnable();

    // When: the stopped dispatcher's round returns at once
    round.run();

    // Then: the method name and observation an @Scheduled method gets (the task wraps the
    // ScheduledMethodRunnable to track its outcome and delegates toString to it)
    assertThat(round.toString()).endsWith("DeliveryDispatcher.dispatchRound");
    assertThat(observed).containsExactly("tasks.scheduled.execution");
    verifyNoInteractions(deliveryStore);
  }

  // ==================== REJECTION TESTS ====================

  @Test
  void givenExecutorRejects_whenDispatch_thenClaimReleasedWithWorkerSaturated() {
    // Given: a pool that refuses every attempt
    Executor rejecting =
        task -> {
          throw new RejectedExecutionException("worker pool saturated");
        };
    DeliveryDispatcher dispatcher = started(rejecting, 4);
    Delivery due = claimed(1).getFirst();
    claimReturns(4, List.of(due));
    when(deliveryStore.releaseClaim(projectId, due.id(), due.leaseToken(), "WORKER_SATURATED"))
        .thenReturn(true);

    // When
    dispatcher.pollAndDispatch();

    // Then: the claim goes back to PostgreSQL, no attempt runs, nothing stays reserved
    verify(deliveryStore).releaseClaim(projectId, due.id(), due.leaseToken(), "WORKER_SATURATED");
    verify(dispatchControl, times(1)).release(projectId);
    verifyNoInteractions(deliveryWorker);
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenExecutorRejectsAndHandBackFails_whenDispatch_thenAdmissionAndWorkerStillReturned() {
    // Given
    Executor rejecting =
        task -> {
          throw new RejectedExecutionException("worker pool saturated");
        };
    DeliveryDispatcher dispatcher = started(rejecting, 4);
    Delivery due = claimed(1).getFirst();
    claimReturns(4, List.of(due));
    doThrow(new IllegalStateException("database unavailable"))
        .when(deliveryStore)
        .releaseClaim(projectId, due.id(), due.leaseToken(), "WORKER_SATURATED");

    // When
    dispatcher.pollAndDispatch();

    // Then: the lease is left to recovery; the in-memory reservations are returned
    verify(dispatchControl, times(1)).release(projectId);
    assertThat(dispatcher.inFlight()).isZero();
  }

  // ==================== RECOVERY TESTS ====================

  @Test
  void givenRecoveryTick_whenRun_thenControlRowsHealedBeforeLeaseRecovery() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.ensureControlRows()).thenReturn(2);

    // When
    dispatcher.recoverExpiredLeases();

    // Then
    InOrder order = inOrder(deliveryStore);
    order.verify(deliveryStore).ensureControlRows();
    order.verify(deliveryStore).recoverExpiredLeases(DEFAULT_BATCH);
  }

  @Test
  void givenControlRowHealFails_whenRecoveryTick_thenExpiredLeaseStillRecovered() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.ensureControlRows())
        .thenThrow(new IllegalStateException("database unavailable"));
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH)).thenReturn(rows(1));

    // When
    dispatcher.recoverExpiredLeases();

    // Then: the batch ran, without any admission
    verify(deliveryStore).recoverExpiredLeases(DEFAULT_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @Test
  void givenRecoveryTick_whenRun_thenEndpointReconciliationRunsAfterLeaseRecovery() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH)).thenReturn(rows(3));
    when(deliveryStore.reconcileStaleDestinations(DEFAULT_BATCH)).thenReturn(2);

    // When
    dispatcher.recoverExpiredLeases();

    // Then: heal, recovery, then reconciliation, on the same tick and without admission
    InOrder order = inOrder(deliveryStore);
    order.verify(deliveryStore).ensureControlRows();
    order.verify(deliveryStore).recoverExpiredLeases(DEFAULT_BATCH);
    order.verify(deliveryStore).reconcileStaleDestinations(DEFAULT_BATCH);
    order.verify(deliveryStore).cancelQueuedDeliveriesOfDeletedEndpoints(DEFAULT_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @Test
  void
      givenReconciliationBatchFails_whenReconcileEndpointChanges_thenDeletedEndpointSweepStillRuns() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.reconcileStaleDestinations(DEFAULT_BATCH))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    dispatcher.reconcileEndpointChanges();

    // Then
    verify(deliveryStore).cancelQueuedDeliveriesOfDeletedEndpoints(DEFAULT_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @Test
  void givenLeaseRecoveryBatchFails_whenRecoveryTick_thenEndpointReconciliationStillRuns() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    dispatcher.recoverExpiredLeases();

    // Then
    verify(deliveryStore).reconcileStaleDestinations(DEFAULT_BATCH);
  }

  // ==================== HOUSEKEEPING BATCH TESTS ====================

  /**
   * The housekeeping jobs: the tick that runs them, the store batch it repeats, and how a batch of
   * {@code n} rows is returned by the store (lease recovery and horizon expiry return a {@link
   * HousekeepingBatch}, the endpoint jobs a row count).
   */
  enum Housekeeping {
    LEASE_RECOVERY(
        DeliveryDispatcher::recoverExpiredLeases,
        DeliveryStore::recoverExpiredLeases,
        DeliveryDispatcherTest::rows),
    HORIZON_EXPIRY(
        DeliveryDispatcher::expireHorizon,
        DeliveryStore::expireHorizons,
        DeliveryDispatcherTest::rows),
    ENDPOINT_RECONCILIATION(
        DeliveryDispatcher::reconcileEndpointChanges,
        DeliveryStore::reconcileStaleDestinations,
        Integer::valueOf),
    DELETED_ENDPOINT_SWEEP(
        DeliveryDispatcher::reconcileEndpointChanges,
        DeliveryStore::cancelQueuedDeliveriesOfDeletedEndpoints,
        Integer::valueOf);

    private final Consumer<DeliveryDispatcher> tick;
    private final BiFunction<DeliveryStore, Integer, Object> batch;
    private final IntFunction<Object> result;

    Housekeeping(
        Consumer<DeliveryDispatcher> tick,
        BiFunction<DeliveryStore, Integer, Object> batch,
        IntFunction<Object> result) {
      this.tick = tick;
      this.batch = batch;
      this.result = result;
    }
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenFullBatches_whenHousekeepingTick_thenStopsAtMaxBatchesPerTick(Housekeeping job) {
    // Given: every batch is full; at most three batches per tick
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.apply(deliveryStore, SMALL_BATCH)).thenReturn(job.result.apply(SMALL_BATCH));

    // When
    job.tick.accept(dispatcher);

    // Then
    job.batch.apply(verify(deliveryStore, times(MAX_BATCHES)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenShortBatch_whenHousekeepingTick_thenStopsAfterIt(Housekeeping job) {
    // Given: one full batch, then a short one
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.apply(deliveryStore, SMALL_BATCH))
        .thenReturn(job.result.apply(SMALL_BATCH), job.result.apply(4));

    // When
    job.tick.accept(dispatcher);

    // Then
    job.batch.apply(verify(deliveryStore, times(2)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenStopRequested_whenHousekeepingTick_thenReturnsEarly(Housekeeping job) {
    // Given: the dispatcher is stopped while the first (full) batch runs
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.apply(deliveryStore, SMALL_BATCH))
        .thenAnswer(invocation -> {
          dispatcher.stop();
          return job.result.apply(SMALL_BATCH);
        });

    // When
    job.tick.accept(dispatcher);

    // Then: no further batch after the stop
    job.batch.apply(verify(deliveryStore, times(1)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenBatchFails_whenHousekeepingTick_thenTickEndsAndNextTickRetries(Housekeeping job) {
    // Given: the first batch fails, the retry finds nothing left
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.apply(deliveryStore, SMALL_BATCH))
        .thenThrow(new IllegalStateException("database unavailable"))
        .thenReturn(job.result.apply(0));

    // When
    job.tick.accept(dispatcher);
    job.batch.apply(verify(deliveryStore, times(1)), SMALL_BATCH);
    job.tick.accept(dispatcher);

    // Then
    job.batch.apply(verify(deliveryStore, times(2)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  // ==================== METRICS TESTS (R6.1) ====================

  @Test
  void givenClaimedDeliveries_whenPoll_thenClaimedCounterAndDispatchLoopSuccessRecorded() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    claimReturns(4, claimed(3));

    // When
    dispatcher.pollAndDispatch();

    // Then
    assertThat(counter("hookrelay.dispatcher.claimed")).isEqualTo(3.0);
    assertThat(loopTicks("dispatch")).isEqualTo(1);
    assertThat(loopFailures("dispatch")).isZero();
    assertThat(loopLastSuccess("dispatch")).isPositive();
  }

  @Test
  void givenClaimThrows_whenPoll_thenDispatchLoopFailureCountedAndLastSuccessUnset() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    dispatcher.pollAndDispatch();

    // Then: the absorbed failure is a failed tick
    assertThat(loopFailures("dispatch")).isEqualTo(1.0);
    assertThat(loopLastSuccess("dispatch")).isZero();
    assertThat(counter("hookrelay.dispatcher.claimed")).isZero();
  }

  @Test
  void givenRegisteredDispatchRound_whenRun_thenDispatchLoopTickRecordedWithLoopInMdc() {
    // Given: the task configureTasks registers (PR #32 X1) on a started dispatcher, whose claim
    // records the MDC it runs under
    DeliveryDispatcher dispatcher = started(holding, 4);
    ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();
    dispatcher.configureTasks(registrar);
    registrar.setObservationRegistry(ObservationRegistry.NOOP);
    Runnable round = registrar.getFixedDelayTaskList().getFirst().getRunnable();
    List<String> loopDuringClaim = new ArrayList<>();
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenAnswer(invocation -> {
          loopDuringClaim.add(MDC.get(LogContext.LOOP));
          return claimed(2);
        });

    // When: the scheduler runs the round (the first round after start does not wait)
    round.run();

    // Then: the round is one tick of the dispatch loop's meters, logged under loop=dispatch, and
    // the scheduler thread's MDC is restored afterwards
    assertThat(loopDuringClaim).containsExactly(HookRelayMeters.LOOP_DISPATCH);
    assertThat(MDC.get(LogContext.LOOP)).isNull();
    assertThat(loopTicks("dispatch")).isEqualTo(1);
    assertThat(loopFailures("dispatch")).isZero();
    assertThat(loopLastSuccess("dispatch")).isPositive();
    assertThat(counter("hookrelay.dispatcher.claimed")).isEqualTo(2.0);
  }

  @Test
  void givenExecutorRejects_whenDispatch_thenWorkerSaturatedRejectionCounted() {
    // Given: a pool that refuses every attempt
    Executor rejecting =
        task -> {
          throw new RejectedExecutionException("worker pool saturated");
        };
    DeliveryDispatcher dispatcher = started(rejecting, 4);
    claimReturns(4, claimed(2));

    // When
    dispatcher.pollAndDispatch();

    // Then
    assertThat(counter("hookrelay.dispatcher.rejections", "reason", "WORKER_SATURATED"))
        .isEqualTo(2.0);
  }

  @Test
  void givenRecoveryBatchWithDeadLetters_whenRecoveryTick_thenLeasesAndTerminalReasonsCounted() {
    // Given: 5 recovered leases, 2 of them dead-lettered with their budget used, 1 past horizon
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH))
        .thenReturn(
            new HousekeepingBatch(5, Map.of("RETRY_EXHAUSTED", 2, "RETRY_HORIZON_EXPIRED", 1)));

    // When
    dispatcher.recoverExpiredLeases();

    // Then
    assertThat(counter("hookrelay.delivery.leases.recovered")).isEqualTo(5.0);
    assertThat(
            counter(
                "hookrelay.delivery.terminal",
                "status",
                "DEAD_LETTERED",
                "reason",
                "RETRY_EXHAUSTED"))
        .isEqualTo(2.0);
    assertThat(
            counter(
                "hookrelay.delivery.terminal",
                "status",
                "DEAD_LETTERED",
                "reason",
                "RETRY_HORIZON_EXPIRED"))
        .isEqualTo(1.0);
    assertThat(loopFailures("lease_recovery")).isZero();
    assertThat(loopLastSuccess("lease_recovery")).isPositive();
  }

  @Test
  void givenHorizonBatchWithReasons_whenExpiryTick_thenTerminalCountedPerReason() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.expireHorizons(DEFAULT_BATCH))
        .thenReturn(
            new HousekeepingBatch(
                4, Map.of("ENDPOINT_DISABLED_HORIZON_EXPIRED", 3, "RETRY_HORIZON_EXPIRED", 1)));

    // When
    dispatcher.expireHorizon();

    // Then
    assertThat(
            counter(
                "hookrelay.delivery.terminal",
                "status",
                "DEAD_LETTERED",
                "reason",
                "ENDPOINT_DISABLED_HORIZON_EXPIRED"))
        .isEqualTo(3.0);
    assertThat(
            counter(
                "hookrelay.delivery.terminal",
                "status",
                "DEAD_LETTERED",
                "reason",
                "RETRY_HORIZON_EXPIRED"))
        .isEqualTo(1.0);
    assertThat(loopTicks("horizon_expiry")).isEqualTo(1);
  }

  @Test
  void givenSweepCancelsRows_whenReconcileEndpointChanges_thenCancelledTerminalCounted() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(DEFAULT_BATCH)).thenReturn(7);

    // When
    dispatcher.reconcileEndpointChanges();

    // Then
    assertThat(
            counter(
                "hookrelay.delivery.terminal", "status", "CANCELLED", "reason", "ENDPOINT_DELETED"))
        .isEqualTo(7.0);
  }

  @ParameterizedTest
  @CsvSource({"LEASE_RECOVERY, lease_recovery", "HORIZON_EXPIRY, horizon_expiry"})
  void givenHousekeepingBatchFails_whenTick_thenLoopFailureCountedAndLastSuccessUnset(
      Housekeeping job, String loop) {
    // Given
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.apply(deliveryStore, SMALL_BATCH))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    job.tick.accept(dispatcher);

    // Then
    assertThat(loopFailures(loop)).isEqualTo(1.0);
    assertThat(loopLastSuccess(loop)).isZero();
  }

  // ==================== LIFECYCLE TESTS ====================

  @ParameterizedTest(name = "{0}")
  @MethodSource("scheduledLoops")
  void givenStopped_whenPoll_thenReturnsWithoutClaiming(
      String loop, Consumer<DeliveryDispatcher> invocation) {
    // Given: never started, then started and stopped
    DeliveryDispatcher neverStarted = dispatcher(holding, 4);
    DeliveryDispatcher stopped = started(holding, 4);
    stopped.stop();

    // When
    invocation.accept(neverStarted);
    invocation.accept(stopped);

    // Then
    verifyNoInteractions(deliveryStore, dispatchControl, deliveryWorker);
  }

  static Stream<Arguments> scheduledLoops() {
    return Stream.of(
        Arguments.of(
            "pollAndDispatch", (Consumer<DeliveryDispatcher>) DeliveryDispatcher::pollAndDispatch),
        Arguments.of(
            "dispatchRound", (Consumer<DeliveryDispatcher>) DeliveryDispatcher::dispatchRound),
        Arguments.of(
            "recoverExpiredLeases",
            (Consumer<DeliveryDispatcher>) DeliveryDispatcher::recoverExpiredLeases),
        Arguments.of(
            "expireHorizon", (Consumer<DeliveryDispatcher>) DeliveryDispatcher::expireHorizon),
        Arguments.of(
            "reconcileEndpointChanges",
            (Consumer<DeliveryDispatcher>) DeliveryDispatcher::reconcileEndpointChanges));
  }

  @Test
  void givenStopRequestedDuringClaim_whenPolling_thenClaimedDeliveriesRunAndNoFurtherClaim()
      throws Exception {
    // Given: stop is requested while the batch claim runs
    DeliveryDispatcher dispatcher = started(Runnable::run, 4);
    List<Delivery> due = claimed(2);
    CountDownLatch drained = new CountDownLatch(1);
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenAnswer(invocation -> {
          dispatcher.stop(drained::countDown);
          return due;
        });

    // When
    dispatcher.pollAndDispatch();
    dispatcher.pollAndDispatch();

    // Then: the claim started before the stop, so its rows run and are drained; nothing more
    for (Delivery delivery : due) {
      verify(deliveryWorker)
          .process(eq(projectId), eq(delivery.id()), eq(delivery.leaseToken()), anyLong());
    }
    verify(deliveryStore, times(1))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    assertThat(drained.await(5, TimeUnit.SECONDS)).as("drain callback").isTrue();
    assertThat(dispatcher.isRunning()).isFalse();
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenInFlightAttempt_whenStopWithCallback_thenCallbackRunsOnlyAfterAttemptFinishes()
      throws Exception {
    // Given: one attempt held by its worker
    DeliveryDispatcher dispatcher = started(holding, 4);
    claimReturns(4, claimed(1));
    dispatcher.pollAndDispatch();
    CountDownLatch drained = new CountDownLatch(1);

    // When
    dispatcher.stop(drained::countDown);

    // Then: stop returns at once; the callback waits for the attempt
    assertThat(dispatcher.isRunning()).isFalse();
    assertThat(drained.getCount()).isEqualTo(1);
    dispatcher.pollAndDispatch();
    verify(deliveryStore, times(1))
        .claimBatch(any(), any(), anyInt(), anyInt(), anyCollection(), anyInt());
    held.getFirst().run();
    assertThat(drained.await(5, TimeUnit.SECONDS)).as("drain callback").isTrue();
  }

  @Test
  void givenAttemptOutlivesDrainTimeout_whenStop_thenReturnsAfterDrainTimeout() {
    // Given: a 100 ms drain budget and an attempt that never finishes
    DeliveryDispatcher dispatcher =
        new DeliveryDispatcher(
            deliveryStore,
            deliveryWorker,
            dispatchControl,
            properties,
            holding,
            4,
            Duration.ofMillis(100),
            meters);
    dispatcher.start();
    claimReturns(4, claimed(1));
    dispatcher.pollAndDispatch();

    // When
    long start = System.nanoTime();
    dispatcher.stop();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then
    assertThat(elapsed)
        .isGreaterThanOrEqualTo(Duration.ofMillis(90))
        .isLessThan(Duration.ofSeconds(2));
    assertThat(dispatcher.inFlight()).isEqualTo(1);
    assertThat(dispatcher.isRunning()).isFalse();
  }

  @Test
  void givenDispatcher_whenStartedAndStopped_thenRunsInTheGracefulShutdownPhase() {
    // Given
    DeliveryDispatcher dispatcher = dispatcher(holding, 4);

    // When
    dispatcher.start();
    boolean runningAfterStart = dispatcher.isRunning();
    dispatcher.stop();

    // Then
    assertThat(runningAfterStart).isTrue();
    assertThat(dispatcher.isRunning()).isFalse();
    assertThat(dispatcher.isAutoStartup()).isTrue();
    assertThat(dispatcher.getPhase())
        .isEqualTo(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE)
        .isEqualTo(Integer.MAX_VALUE - 1024);
  }

  @ParameterizedTest(name = "phase timeout {0} -> drain {1}")
  @CsvSource({"PT20S, PT19S", "PT1S, PT0S", "PT0.5S, PT0S"})
  void givenShutdownPhaseTimeout_whenDrainTimeoutDerived_thenOneSecondHeadroomNeverNegative(
      String phaseTimeout, String expectedDrain) {
    // When / Then
    assertThat(DeliveryDispatcher.drainTimeout(Duration.parse(phaseTimeout)))
        .isEqualTo(Duration.parse(expectedDrain));
  }

  // ==================== HELPERS ====================

  private DeliveryDispatcher dispatcher(Executor executor, int poolSize) {
    return new DeliveryDispatcher(
        deliveryStore,
        deliveryWorker,
        dispatchControl,
        properties,
        executor,
        poolSize,
        DRAIN_TIMEOUT,
        meters);
  }

  private DeliveryDispatcher started(Executor executor, int poolSize) {
    DeliveryDispatcher dispatcher = dispatcher(executor, poolSize);
    dispatcher.start();
    return dispatcher;
  }

  /**
   * A started dispatcher over the holding executor with four workers, {@code pollingInterval} and
   * the default {@code min-claim-interval} (25 ms, or the polling interval when that is shorter).
   */
  private DeliveryDispatcher startedWithPolling(Duration pollingInterval) {
    Duration minimum =
        pollingInterval.compareTo(Duration.ofMillis(25)) < 0
            ? pollingInterval
            : Duration.ofMillis(25);
    DeliveryDispatcher dispatcher =
        new DeliveryDispatcher(
            deliveryStore,
            deliveryWorker,
            dispatchControl,
            new DeliveryDispatcherProperties(
                true, pollingInterval, 4, LEASE, null, 0, 0, INSTANCE_ID, 0, 0, minimum),
            holding,
            4,
            DRAIN_TIMEOUT,
            meters);
    dispatcher.start();
    return dispatcher;
  }

  /** A started dispatcher with batches of {@value #SMALL_BATCH}, {@value #MAX_BATCHES} per tick. */
  private DeliveryDispatcher startedHousekeeping() {
    DeliveryDispatcher dispatcher =
        new DeliveryDispatcher(
            deliveryStore,
            deliveryWorker,
            dispatchControl,
            new DeliveryDispatcherProperties(
                true, null, 4, LEASE, null, 0, 0, INSTANCE_ID, SMALL_BATCH, MAX_BATCHES, null),
            holding,
            4,
            DRAIN_TIMEOUT,
            meters);
    dispatcher.start();
    return dispatcher;
  }

  /** A housekeeping batch of {@code rows} rows without dead letters. */
  private static HousekeepingBatch rows(int rows) {
    return new HousekeepingBatch(rows, Map.of());
  }

  private double counter(String name, String... tags) {
    Counter counter = meters.find(name).tags(tags).counter();
    return counter == null ? 0.0 : counter.count();
  }

  private double loopFailures(String loop) {
    return counter("hookrelay.scheduler.loop.failures", "loop", loop);
  }

  private double loopLastSuccess(String loop) {
    return meters.get("hookrelay.scheduler.loop.last_success").tag("loop", loop).gauge().value();
  }

  private long loopTicks(String loop) {
    return meters.get("hookrelay.scheduler.loop.duration").tag("loop", loop).timer().count();
  }

  /** The claim for {@code free} rows (no saturated project) returns {@code claimed}. */
  private void claimReturns(int free, List<Delivery> claimed) {
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, free, PER_PROJECT, Set.of(), WIDEST_CLAIM))
        .thenReturn(claimed);
  }

  /** {@code count} claimed deliveries of {@link #projectId}, each with a fresh lease token. */
  private List<Delivery> claimed(int count) {
    List<Delivery> claimed = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      claimed.add(
          Delivery.builder()
              .id(UUID.randomUUID())
              .projectId(projectId)
              .endpointId(UUID.randomUUID())
              .status(DeliveryStatus.IN_PROGRESS)
              .leaseOwner(INSTANCE_ID)
              .leaseToken(UUID.randomUUID())
              .build());
    }
    return claimed;
  }
}
