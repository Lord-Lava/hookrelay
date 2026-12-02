package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ToIntBiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/**
 * Pure unit tests for {@link DeliveryDispatcher}: the claim budget, the per-project admission
 * around the batch claim, the hand-off to the worker pool, the {@code WORKER_SATURATED} hand-back,
 * the control-row self-heal and endpoint reconciliation on the recovery tick, the bounded
 * housekeeping batches (which take no admission) and the stop flag. The executor is a stub: {@link
 * #held} keeps submitted attempts until a test runs them, {@link Runnable#run} runs them inline.
 * Real threads, PostgreSQL and TLS are covered by {@code DeliveryExecutionIsolationIntegrationTest}
 * and {@code DeliveryDispatcherLifecycleIntegrationTest}; claim fairness and exclusivity by {@code
 * DeliveryStoreIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryDispatcherTest {

  private static final String INSTANCE_ID = "unit-node-1";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);
  private static final int PER_PROJECT = 4;
  private static final int RATE_PER_PROJECT = 20;
  private static final int DEFAULT_BATCH = 500;
  private static final int SMALL_BATCH = 10;
  private static final int MAX_BATCHES = 3;

  @Mock private DeliveryStore deliveryStore;
  @Mock private DeliveryWorker deliveryWorker;
  @Mock private DispatchControlService dispatchControl;

  private final DeliveryDispatcherProperties properties =
      new DeliveryDispatcherProperties(true, null, 4, LEASE, null, 0, 0, INSTANCE_ID, 0, 0);
  private final List<Runnable> held = new ArrayList<>();
  private final Executor holding = held::add;
  private final UUID projectId = UUID.randomUUID();

  @BeforeEach
  void resetHeldAttempts() {
    held.clear();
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
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 1, PER_PROJECT, Set.of());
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
    verify(deliveryStore, times(1)).claimBatch(any(), any(), anyInt(), anyInt(), anyCollection());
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
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of());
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
    verify(deliveryStore).claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of(saturatedProject));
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
    verify(deliveryWorker).process(projectId, due.id(), due.leaseToken());
    verify(dispatchControl).release(projectId);
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenAttemptThrows_whenItRuns_thenAdmissionAndWorkerStillReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(Runnable::run, 4);
    Delivery due = claimed(1).getFirst();
    claimReturns(4, List.of(due));
    when(deliveryWorker.process(projectId, due.id(), due.leaseToken()))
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
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of()))
        .thenThrow(new IllegalStateException("database unavailable"));

    // When
    dispatcher.pollAndDispatch();

    // Then
    assertThat(held).isEmpty();
    verify(dispatchControl, never()).acquire(any());
    assertThat(dispatcher.inFlight()).isZero();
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
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH)).thenReturn(1);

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
    when(deliveryStore.recoverExpiredLeases(DEFAULT_BATCH)).thenReturn(3);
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

  /** The housekeeping jobs: the tick that runs them and the store batch it repeats. */
  enum Housekeeping {
    LEASE_RECOVERY(DeliveryDispatcher::recoverExpiredLeases, DeliveryStore::recoverExpiredLeases),
    HORIZON_EXPIRY(DeliveryDispatcher::expireHorizon, DeliveryStore::expireHorizons),
    ENDPOINT_RECONCILIATION(
        DeliveryDispatcher::reconcileEndpointChanges, DeliveryStore::reconcileStaleDestinations),
    DELETED_ENDPOINT_SWEEP(
        DeliveryDispatcher::reconcileEndpointChanges,
        DeliveryStore::cancelQueuedDeliveriesOfDeletedEndpoints);

    private final Consumer<DeliveryDispatcher> tick;
    private final ToIntBiFunction<DeliveryStore, Integer> batch;

    Housekeeping(Consumer<DeliveryDispatcher> tick, ToIntBiFunction<DeliveryStore, Integer> batch) {
      this.tick = tick;
      this.batch = batch;
    }
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenFullBatches_whenHousekeepingTick_thenStopsAtMaxBatchesPerTick(Housekeeping job) {
    // Given: every batch is full; at most three batches per tick
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.applyAsInt(deliveryStore, SMALL_BATCH)).thenReturn(SMALL_BATCH);

    // When
    job.tick.accept(dispatcher);

    // Then
    job.batch.applyAsInt(verify(deliveryStore, times(MAX_BATCHES)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenShortBatch_whenHousekeepingTick_thenStopsAfterIt(Housekeeping job) {
    // Given: one full batch, then a short one
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.applyAsInt(deliveryStore, SMALL_BATCH)).thenReturn(SMALL_BATCH, 4);

    // When
    job.tick.accept(dispatcher);

    // Then
    job.batch.applyAsInt(verify(deliveryStore, times(2)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenStopRequested_whenHousekeepingTick_thenReturnsEarly(Housekeeping job) {
    // Given: the dispatcher is stopped while the first (full) batch runs
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.applyAsInt(deliveryStore, SMALL_BATCH))
        .thenAnswer(invocation -> {
          dispatcher.stop();
          return SMALL_BATCH;
        });

    // When
    job.tick.accept(dispatcher);

    // Then: no further batch after the stop
    job.batch.applyAsInt(verify(deliveryStore, times(1)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
  }

  @ParameterizedTest
  @EnumSource(Housekeeping.class)
  void givenBatchFails_whenHousekeepingTick_thenTickEndsAndNextTickRetries(Housekeeping job) {
    // Given: the first batch fails, the retry finds nothing left
    DeliveryDispatcher dispatcher = startedHousekeeping();
    when(job.batch.applyAsInt(deliveryStore, SMALL_BATCH))
        .thenThrow(new IllegalStateException("database unavailable"))
        .thenReturn(0);

    // When
    job.tick.accept(dispatcher);
    job.batch.applyAsInt(verify(deliveryStore, times(1)), SMALL_BATCH);
    job.tick.accept(dispatcher);

    // Then
    job.batch.applyAsInt(verify(deliveryStore, times(2)), SMALL_BATCH);
    verifyNoInteractions(dispatchControl);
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
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, 4, PER_PROJECT, Set.of()))
        .thenAnswer(invocation -> {
          dispatcher.stop(drained::countDown);
          return due;
        });

    // When
    dispatcher.pollAndDispatch();
    dispatcher.pollAndDispatch();

    // Then: the claim started before the stop, so its rows run and are drained; nothing more
    for (Delivery delivery : due) {
      verify(deliveryWorker).process(projectId, delivery.id(), delivery.leaseToken());
    }
    verify(deliveryStore, times(1)).claimBatch(any(), any(), anyInt(), anyInt(), anyCollection());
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
    verify(deliveryStore, times(1)).claimBatch(any(), any(), anyInt(), anyInt(), anyCollection());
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
            Duration.ofMillis(100));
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
        DRAIN_TIMEOUT);
  }

  private DeliveryDispatcher started(Executor executor, int poolSize) {
    DeliveryDispatcher dispatcher = dispatcher(executor, poolSize);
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
                true, null, 4, LEASE, null, 0, 0, INSTANCE_ID, SMALL_BATCH, MAX_BATCHES),
            holding,
            4,
            DRAIN_TIMEOUT);
    dispatcher.start();
    return dispatcher;
  }

  /** The claim for {@code free} rows (no saturated project) returns {@code claimed}. */
  private void claimReturns(int free, List<Delivery> claimed) {
    when(deliveryStore.claimBatch(INSTANCE_ID, LEASE, free, PER_PROJECT, Set.of()))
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
