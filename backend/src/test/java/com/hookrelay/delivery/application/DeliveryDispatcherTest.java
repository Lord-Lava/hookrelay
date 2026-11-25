package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/**
 * Pure unit tests for {@link DeliveryDispatcher}: the claim budget, the hand-off to the worker
 * pool, the {@code WORKER_SATURATED} hand-back and the stop flag. The executor is a stub: {@link
 * #held} keeps submitted attempts until a test runs them, {@link Runnable#run} runs them inline.
 * Real threads, PostgreSQL and TLS are covered by {@code DeliveryExecutionIsolationIntegrationTest}
 * and {@code DeliveryDispatcherLifecycleIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryDispatcherTest {

  private static final String INSTANCE_ID = "unit-node-1";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);

  @Mock private DeliveryStore deliveryStore;
  @Mock private DeliveryWorker deliveryWorker;
  @Mock private DispatchControlService dispatchControl;

  private final DeliveryDispatcherProperties properties =
      new DeliveryDispatcherProperties(
          true, null, 4, LEASE, null, 0, 0, 0, 0, 0, 0, null, INSTANCE_ID);
  private final List<Runnable> held = new ArrayList<>();
  private final Executor holding = held::add;
  private final UUID projectId = UUID.randomUUID();

  @BeforeEach
  void resetHeldAttempts() {
    held.clear();
  }

  // ==================== CLAIM BUDGET TESTS ====================

  @Test
  void givenSomeWorkersBusy_whenPoll_thenListsOnlyFreeWorkers() {
    // Given: four workers, three already running held attempts
    DeliveryDispatcher dispatcher = started(holding, 4);
    List<Delivery> first = dueDeliveries(3);
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(first);
    admitAll();
    claimAll(first);
    dispatcher.pollAndDispatch();
    assertThat(dispatcher.inFlight()).isEqualTo(3);
    when(deliveryStore.listDue(any(Instant.class), eq(1))).thenReturn(List.of());

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(deliveryStore).listDue(any(Instant.class), eq(1));
    assertThat(held).hasSize(3);
  }

  @Test
  void givenPoolFull_whenPoll_thenNoClaimAttempted() {
    // Given: both workers busy
    DeliveryDispatcher dispatcher = started(holding, 2);
    List<Delivery> due = dueDeliveries(2);
    when(deliveryStore.listDue(any(Instant.class), eq(2))).thenReturn(due);
    admitAll();
    claimAll(due);
    dispatcher.pollAndDispatch();

    // When
    dispatcher.pollAndDispatch();

    // Then: the second poll neither lists nor claims
    verify(deliveryStore, times(1)).listDue(any(Instant.class), anyInt());
    verify(deliveryStore, times(2)).claim(any(), any(), eq(INSTANCE_ID), eq(LEASE));
    verifyNoMoreInteractions(deliveryStore);
    assertThat(dispatcher.inFlight()).isEqualTo(2);
  }

  @Test
  void givenHeldAttemptFinishes_whenItRuns_thenAdmissionAndWorkerReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    UUID token = claimAll(List.of(due)).getFirst();
    dispatcher.pollAndDispatch();

    // When: the worker runs the attempt
    held.getFirst().run();

    // Then
    verify(deliveryWorker).process(projectId, due.id(), token);
    verify(dispatchControl).release(projectId, due.endpointId());
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenAttemptThrows_whenItRuns_thenAdmissionAndWorkerStillReturned() {
    // Given
    DeliveryDispatcher dispatcher = started(Runnable::run, 4);
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    UUID token = claimAll(List.of(due)).getFirst();
    when(deliveryWorker.process(projectId, due.id(), token))
        .thenThrow(new IllegalStateException("finish failed"));

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(dispatchControl).release(projectId, due.endpointId());
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenAdmissionRefused_whenPoll_thenDeliveryNotClaimed() {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(dueDeliveries(1));
    when(dispatchControl.tryAcquire(any(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
        .thenReturn(false);

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(deliveryStore, never()).claim(any(), any(), any(), any());
    verify(dispatchControl, never()).release(any(), any());
    assertThat(dispatcher.inFlight()).isZero();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failedClaims")
  void givenClaimNotObtained_whenPoll_thenAdmissionAndWorkerReturned(
      String scenario, boolean claimThrows) {
    // Given
    DeliveryDispatcher dispatcher = started(holding, 4);
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    if (claimThrows) {
      when(deliveryStore.claim(projectId, due.id(), INSTANCE_ID, LEASE))
          .thenThrow(new IllegalStateException("database unavailable"));
    } else {
      when(deliveryStore.claim(projectId, due.id(), INSTANCE_ID, LEASE))
          .thenReturn(Optional.empty());
    }

    // When
    dispatcher.pollAndDispatch();

    // Then
    verify(dispatchControl).release(projectId, due.endpointId());
    assertThat(held).isEmpty();
    assertThat(dispatcher.inFlight()).isZero();
  }

  static Stream<Arguments> failedClaims() {
    return Stream.of(
        Arguments.of("claim lost to another instance", false), Arguments.of("claim threw", true));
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
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    UUID token = claimAll(List.of(due)).getFirst();
    when(deliveryStore.releaseClaim(projectId, due.id(), token, "WORKER_SATURATED"))
        .thenReturn(true);

    // When
    dispatcher.pollAndDispatch();

    // Then: the claim goes back to PostgreSQL, no attempt runs, nothing stays reserved
    verify(deliveryStore).releaseClaim(projectId, due.id(), token, "WORKER_SATURATED");
    verify(dispatchControl, times(1)).release(projectId, due.endpointId());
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
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    UUID token = claimAll(List.of(due)).getFirst();
    doThrow(new IllegalStateException("database unavailable"))
        .when(deliveryStore)
        .releaseClaim(projectId, due.id(), token, "WORKER_SATURATED");

    // When
    dispatcher.pollAndDispatch();

    // Then: the lease is left to recovery; the in-memory reservations are returned
    verify(dispatchControl, times(1)).release(projectId, due.endpointId());
    assertThat(dispatcher.inFlight()).isZero();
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
            "expireHorizon", (Consumer<DeliveryDispatcher>) DeliveryDispatcher::expireHorizon));
  }

  @Test
  void givenStopRequestedMidBatch_whenPolling_thenRemainingRowsNotClaimed() throws Exception {
    // Given: three due rows; stop is requested while the first one is being claimed
    DeliveryDispatcher dispatcher = started(Runnable::run, 4);
    List<Delivery> due = dueDeliveries(3);
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(due);
    admitAll();
    CountDownLatch drained = new CountDownLatch(1);
    UUID token = UUID.randomUUID();
    when(deliveryStore.claim(projectId, due.getFirst().id(), INSTANCE_ID, LEASE))
        .thenAnswer(invocation -> {
          dispatcher.stop(drained::countDown);
          return Optional.of(claimed(due.getFirst(), token));
        });

    // When
    dispatcher.pollAndDispatch();

    // Then: the claimed row still runs; the other two are never claimed
    verify(deliveryWorker).process(projectId, due.getFirst().id(), token);
    verify(deliveryStore, times(1)).claim(any(), any(), any(), any());
    assertThat(drained.await(5, TimeUnit.SECONDS)).as("drain callback").isTrue();
    assertThat(dispatcher.isRunning()).isFalse();
    assertThat(dispatcher.inFlight()).isZero();
  }

  @Test
  void givenInFlightAttempt_whenStopWithCallback_thenCallbackRunsOnlyAfterAttemptFinishes()
      throws Exception {
    // Given: one attempt held by its worker
    DeliveryDispatcher dispatcher = started(holding, 4);
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    claimAll(List.of(due));
    dispatcher.pollAndDispatch();
    CountDownLatch drained = new CountDownLatch(1);

    // When
    dispatcher.stop(drained::countDown);

    // Then: stop returns at once; the callback waits for the attempt
    assertThat(dispatcher.isRunning()).isFalse();
    assertThat(drained.getCount()).isEqualTo(1);
    dispatcher.pollAndDispatch();
    verify(deliveryStore, times(1)).listDue(any(Instant.class), anyInt());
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
    Delivery due = dueDeliveries(1).getFirst();
    when(deliveryStore.listDue(any(Instant.class), eq(4))).thenReturn(List.of(due));
    admitAll();
    claimAll(List.of(due));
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

  private List<Delivery> dueDeliveries(int count) {
    List<Delivery> due = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      due.add(
          Delivery.builder()
              .id(UUID.randomUUID())
              .projectId(projectId)
              .endpointId(UUID.randomUUID())
              .status(DeliveryStatus.PENDING)
              .build());
    }
    return due;
  }

  private void admitAll() {
    when(dispatchControl.tryAcquire(any(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
        .thenReturn(true);
  }

  /** Every delivery is claimed with a fresh lease token; returns the tokens in order. */
  private List<UUID> claimAll(List<Delivery> due) {
    List<UUID> tokens = new ArrayList<>();
    for (Delivery delivery : due) {
      UUID token = UUID.randomUUID();
      tokens.add(token);
      when(deliveryStore.claim(projectId, delivery.id(), INSTANCE_ID, LEASE))
          .thenReturn(Optional.of(claimed(delivery, token)));
    }
    return tokens;
  }

  private static Delivery claimed(Delivery delivery, UUID token) {
    return Delivery.builder()
        .id(delivery.id())
        .projectId(delivery.projectId())
        .endpointId(delivery.endpointId())
        .status(DeliveryStatus.IN_PROGRESS)
        .leaseOwner(INSTANCE_ID)
        .leaseToken(token)
        .build();
  }
}
