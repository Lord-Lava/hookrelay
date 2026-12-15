package com.hookrelay.delivery.application;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.LoopMetrics;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.DeliveryStore.HousekeepingBatch;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.stereotype.Component;
import org.springframework.util.ReflectionUtils;

/**
 * Claims due deliveries and hands them to the bounded delivery worker pool (ADR-017).
 *
 * <p>Execution model (audit H-03). Each {@code @Scheduled} loop has its own scheduler thread
 * ({@code spring.task.scheduling.pool.size}), and no loop performs HTTP: {@link #pollAndDispatch}
 * reserves the free workers ({@code free = min(maxConcurrentClaims, workers - inFlight)}), claims
 * at most that many rows in one fair set-based claim ({@link DeliveryStore#claimBatch}), returns
 * the reservations it did not use and submits each claimed delivery to the worker pool. When every
 * worker is busy the poller claims nothing, so due work waits in PostgreSQL, not in memory.
 *
 * <p>Completion-triggered claims (remediation step R5.4b, finding F2). The scheduled loop is {@link
 * #dispatchRound}: a wait that ends when a worker finished an attempt since the previous claim
 * ({@link ClaimTrigger}) or after {@code pollingInterval - minClaimInterval}, then one claim; the
 * scheduler's fixed delay of {@code minClaimInterval} separates two rounds. A finished attempt
 * frees a worker, its endpoint (one in flight per endpoint) and an admission slot of its project,
 * so the next claim starts as soon as an attempt finishes, at the earliest {@code minClaimInterval}
 * after the previous claim, instead of up to {@code pollingInterval} later; completions in between
 * coalesce into that one claim, which never takes more rows than there are free workers. A project
 * held back by its start rate ends the wait when its admission frees up ({@link
 * DispatchControlService#untilRateAdmission}). With nothing finishing and no project at its rate
 * (idle, or every worker on a slow endpoint) the cadence is {@code pollingInterval} as before. The
 * claim, admission and fencing rules are those of a single poll; only the scheduler thread claims,
 * so {@code saturatedProjects}, the claim and {@code acquire} still never race each other.
 *
 * <p>Fairness and admission (audits H-09, M-12, M-30). The claim takes the head delivery of each
 * endpoint, at most one in flight per endpoint fleet-wide, at most {@code maxConcurrentPerProject}
 * per project per claim, oldest first. Projects that {@link DispatchControlService} reports
 * saturated on this instance (concurrency or start rate) are skipped; these per-project limits are
 * approximate and per instance.
 *
 * <p>A submission the pool rejects (impossible by construction, still handled) hands the claim back
 * with {@link DeliveryStore#releaseClaim} and {@code WORKER_SATURATED}: due again at once, no
 * attempt consumed.
 *
 * <p>Housekeeping (audit M-31). Lease recovery and horizon expiry run on their own scheduler
 * threads in set-based batches ({@link DeliveryStore#recoverExpiredLeases(int)}, {@link
 * DeliveryStore#expireHorizons(int)}): {@code housekeepingBatchSize} rows per statement, repeated
 * while a batch is full, at most {@code maxBatchesPerTick} batches per tick. They take no
 * admission, because they make no network call, and compare times on the database clock only. The
 * lease-recovery tick then reconciles endpoint URL changes and cancels the queued work of deleted
 * endpoints in the same bounded batches ({@link #reconcileEndpointChanges()}, ADR-019).
 *
 * <p>Lifecycle (audit L-25). The dispatcher is a {@link SmartLifecycle} in the web server's
 * graceful-shutdown phase. While it is not running, every loop returns at once. Workers are
 * reserved for a claim under the lock that {@link #stop} takes to clear the flag, so a claim either
 * starts before the stop, and the deliveries it returns run and are drained, or does not start at
 * all. {@link #stop(Runnable)} clears the flag and waits, off the caller's thread, for in-flight
 * attempts to finish, at most {@code spring.lifecycle.timeout-per-shutdown-phase} minus one second;
 * attempts still running then are logged and left to lease recovery.
 *
 * <p>Meters (ADR-022), recorded after each claim or batch committed and outside its transaction:
 * {@code hookrelay.scheduler.loop.*} for the loops {@code dispatch} (the claim, not the wait before
 * it), {@code lease_recovery} (with endpoint reconciliation and the deleted-endpoint sweep) and
 * {@code horizon_expiry}; a tick that hit a failure, even one that was logged and absorbed, counts
 * as failed. {@code hookrelay.dispatcher.claimed} counts claimed deliveries, {@code
 * hookrelay.dispatcher.rejections{reason=WORKER_SATURATED}} the claims the pool refused, {@code
 * hookrelay.delivery.leases.recovered} the recovered leases, and {@code
 * hookrelay.delivery.terminal{status,reason}} the deliveries housekeeping made terminal.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DeliveryDispatcher implements SmartLifecycle, SchedulingConfigurer {

  /** Reason code of a claim handed back because no worker could take it. */
  static final String WORKER_SATURATED = DeliveryErrorCodes.WORKER_SATURATED;

  private static final String LEASE_RECOVERY = "Lease recovery";

  private static final String HORIZON_EXPIRY = "Horizon expiry";

  private static final String ENDPOINT_RECONCILIATION = "Endpoint reconciliation";

  private static final String DELETED_ENDPOINT_SWEEP = "Deleted-endpoint sweep";

  private static final Duration DRAIN_HEADROOM = Duration.ofSeconds(1);

  private final DeliveryStore deliveryStore;
  private final DeliveryWorker deliveryWorker;
  private final DispatchControlService dispatchControl;
  private final DeliveryDispatcherProperties properties;
  private final Executor workerExecutor;
  private final int workerPoolSize;
  private final Duration drainTimeout;
  private final MeterRegistry meterRegistry;
  private final LoopMetrics dispatchLoop;
  private final LoopMetrics leaseRecoveryLoop;
  private final LoopMetrics horizonExpiryLoop;
  private final Counter claimedDeliveries;
  private final Counter workerRejections;
  private final Counter recoveredLeases;

  private final AtomicInteger inFlight = new AtomicInteger();
  private final ClaimTrigger claimTrigger = new ClaimTrigger();
  private final ReentrantLock drainLock = new ReentrantLock();
  private final Condition drained = drainLock.newCondition();
  private volatile boolean running;

  @Autowired
  public DeliveryDispatcher(
      DeliveryStore deliveryStore,
      DeliveryWorker deliveryWorker,
      DispatchControlService dispatchControl,
      DeliveryDispatcherProperties properties,
      @Qualifier(DeliveryDispatcherConfiguration.WORKER_EXECUTOR) ThreadPoolExecutor workerExecutor,
      LifecycleProperties lifecycle,
      MeterRegistry meterRegistry) {
    this(
        deliveryStore,
        deliveryWorker,
        dispatchControl,
        properties,
        workerExecutor,
        workerExecutor.getMaximumPoolSize(),
        drainTimeout(lifecycle.getTimeoutPerShutdownPhase()),
        meterRegistry);
  }

  /** Accepts any executor; unit tests run attempts synchronously or hold them. */
  DeliveryDispatcher(
      DeliveryStore deliveryStore,
      DeliveryWorker deliveryWorker,
      DispatchControlService dispatchControl,
      DeliveryDispatcherProperties properties,
      Executor workerExecutor,
      int workerPoolSize,
      Duration drainTimeout,
      MeterRegistry meterRegistry) {
    this.deliveryStore = deliveryStore;
    this.deliveryWorker = deliveryWorker;
    this.dispatchControl = dispatchControl;
    this.properties = properties;
    this.workerExecutor = workerExecutor;
    this.workerPoolSize = workerPoolSize;
    this.drainTimeout = drainTimeout;
    this.meterRegistry = meterRegistry;
    dispatchLoop = new LoopMetrics(meterRegistry, HookRelayMeters.LOOP_DISPATCH);
    leaseRecoveryLoop = new LoopMetrics(meterRegistry, HookRelayMeters.LOOP_LEASE_RECOVERY);
    horizonExpiryLoop = new LoopMetrics(meterRegistry, HookRelayMeters.LOOP_HORIZON_EXPIRY);
    claimedDeliveries =
        Counter.builder(HookRelayMeters.DISPATCHER_CLAIMED)
            .description("Deliveries claimed by this instance")
            .register(meterRegistry);
    workerRejections =
        Counter.builder(HookRelayMeters.DISPATCHER_REJECTIONS)
            .description("Claimed deliveries the worker pool refused and that were handed back")
            .tag(HookRelayMeters.REASON, WORKER_SATURATED)
            .register(meterRegistry);
    recoveredLeases =
        Counter.builder(HookRelayMeters.DELIVERY_LEASES_RECOVERED)
            .description("Expired delivery leases recovered by the lease-recovery loop")
            .register(meterRegistry);
  }

  /** The shutdown phase budget minus one second of headroom, never negative. */
  static Duration drainTimeout(Duration timeoutPerShutdownPhase) {
    Duration remaining = timeoutPerShutdownPhase.minus(DRAIN_HEADROOM);
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  /**
   * The scheduled dispatch loop: a wait until a worker finished an attempt since the previous
   * claim, at most {@code pollingInterval - minClaimInterval} and no longer than until a project
   * held back by its start rate may start again, then one claim ({@link #pollAndDispatch}); the
   * fixed delay of {@code minClaimInterval} precedes the next round, so two claims start at least
   * that far apart. The first round after {@link #start()} does not wait. The wait is bounded, so
   * the scheduler's own shutdown never waits longer than one polling interval for this loop, and it
   * ends at once when the dispatcher stops. Never performs HTTP itself. Scheduled by {@link
   * #configureTasks}.
   */
  public void dispatchRound() {
    if (!running) {
      return;
    }
    claimTrigger.awaitWorkerFreed(longestWait());
    claimTrigger.claimStarting();
    pollAndDispatch();
  }

  /**
   * Schedules {@link #dispatchRound} with a fixed delay of the bound {@code minClaimInterval}, on
   * the same scheduler as the {@code @Scheduled} loops. Registered here rather than with
   * {@code @Scheduled} so the delay is the record's value, including its default for an omitted
   * setting (25 ms, or {@code pollingInterval} when that is shorter), which a property placeholder
   * cannot compute.
   *
   * <p>The task is the {@link ScheduledMethodRunnable} that {@code @Scheduled} would have created,
   * with the registrar's observation registry read at run time (as {@code
   * ScheduledAnnotationBeanPostProcessor} does), so the round keeps Spring Boot's {@code
   * tasks.scheduled.execution} observation and is listed as {@code
   * DeliveryDispatcher.dispatchRound} by the {@code scheduledtasks} endpoint, whichever configurer
   * sets the registry first.
   */
  @Override
  public void configureTasks(ScheduledTaskRegistrar registrar) {
    Method round =
        Objects.requireNonNull(
            ReflectionUtils.findMethod(DeliveryDispatcher.class, "dispatchRound"));
    registrar.addFixedDelayTask(
        new ScheduledMethodRunnable(this, round, null, registrar::getObservationRegistry),
        properties.minClaimInterval());
  }

  /**
   * The bound of a round's wait: {@code pollingInterval - minClaimInterval}, or less when a project
   * held back by its start rate may start again sooner ({@link
   * DispatchControlService#untilRateAdmission}), so that its next claim does not wait for the
   * polling interval either.
   */
  private Duration longestWait() {
    Duration polling = properties.pollingInterval().minus(properties.minClaimInterval());
    return dispatchControl
        .untilRateAdmission(properties.ratePerProjectPerSecond())
        .filter(untilAdmission -> untilAdmission.compareTo(polling) < 0)
        .orElse(polling);
  }

  /**
   * Claims due deliveries up to the number of free workers in one fair claim and submits each to
   * the worker pool: one claim of {@link #dispatchRound}, also called directly by tests that drive
   * claims one at a time. Never performs HTTP itself. One call is one tick of the {@code dispatch}
   * loop's meters; a failed claim is a failed tick.
   */
  public void pollAndDispatch() {
    if (!running) {
      return;
    }
    try (LogContext _ = LogContext.of(LogContext.LOOP, HookRelayMeters.LOOP_DISPATCH)) {
      long started = System.nanoTime();
      dispatchLoop.record(started, claimAndSubmit());
    }
  }

  /**
   * The claim of {@link #pollAndDispatch}.
   *
   * @return {@code false} when the claim failed, {@code true} otherwise (also when no worker was
   *     free)
   */
  private boolean claimAndSubmit() {
    int free = Math.min(properties.maxConcurrentClaims(), workerPoolSize - inFlight.get());
    if (free <= 0 || !reserveWorkers(free)) {
      return true;
    }
    List<Delivery> claimed;
    try {
      Set<UUID> saturated =
          dispatchControl.saturatedProjects(
              properties.maxConcurrentPerProject(), properties.ratePerProjectPerSecond());
      claimed =
          deliveryStore.claimBatch(
              properties.instanceId(),
              properties.leaseDuration(),
              free,
              properties.maxConcurrentPerProject(),
              saturated,
              properties.maxConcurrentClaims());
    } catch (RuntimeException e) {
      log.warn("Delivery claim failed: {}", e.getMessage(), e);
      returnWorkers(free);
      return false;
    }
    long claimedAt = System.nanoTime();
    returnWorkers(free - claimed.size());
    claimedDeliveries.increment(claimed.size());
    log.atDebug()
        .setMessage("Delivery claim")
        .addKeyValue("claimed", claimed.size())
        .addKeyValue("freeSlots", free)
        .log();
    for (Delivery delivery : claimed) {
      dispatchControl.acquire(delivery.projectId());
      submit(delivery, claimedAt);
    }
    return true;
  }

  /**
   * Heals missing endpoint control rows, recovers expired leases in set-based batches (audit M-31)
   * and then reconciles endpoint changes ({@link #reconcileEndpointChanges()}). A failed heal or
   * recovery batch is logged and does not stop the later steps. No admission is involved: none of
   * them makes a network call.
   */
  @Scheduled(fixedDelayString = "${hookrelay.delivery.dispatcher.recovery-interval:5s}")
  public void recoverExpiredLeases() {
    if (!running) {
      return;
    }
    try (LogContext _ = LogContext.of(LogContext.LOOP, HookRelayMeters.LOOP_LEASE_RECOVERY)) {
      long started = System.nanoTime();
      boolean succeeded = true;
      try {
        int healed = deliveryStore.ensureControlRows();
        if (healed > 0) {
          log.warn("Created {} missing endpoint dispatch control row(s)", healed);
        }
      } catch (RuntimeException e) {
        log.warn("Endpoint dispatch control self-heal failed: {}", e.getMessage(), e);
        succeeded = false;
      }
      succeeded &= runBatches(LEASE_RECOVERY, deliveryStore::recoverExpiredLeases, this::recovered);
      succeeded &= reconcile();
      leaseRecoveryLoop.record(started, succeeded);
    }
  }

  /**
   * Reconciles deliveries with endpoint changes (ADR-019), in the same bounded batches as the other
   * housekeeping jobs: first retargets non-terminal deliveries whose destination URL differs from
   * their endpoint's current URL ({@link DeliveryStore#reconcileStaleDestinations(int)}), then
   * cancels the queued deliveries of endpoints deleted in the last seven days with {@code
   * ENDPOINT_DELETED} ({@link DeliveryStore#cancelQueuedDeliveriesOfDeletedEndpoints(int)}): rows a
   * deletion skipped or left beyond its bound, and rows of a fan-out that raced it. A failed batch
   * of the first job does not stop the second. Queued rows of endpoints deleted longer ago are
   * dead-lettered by horizon expiry at their cycle deadline with the same reason. It is not a loop
   * of its own: the lease-recovery tick runs it after lease recovery, on that tick's thread, so
   * {@code spring.task.scheduling.pool.size} stays one thread per scheduled loop (ruling X-16).
   */
  public void reconcileEndpointChanges() {
    if (!running) {
      return;
    }
    reconcile();
  }

  /** {@link #reconcileEndpointChanges()}; returns {@code false} when a job's batch failed. */
  private boolean reconcile() {
    boolean succeeded =
        runBatches(
            ENDPOINT_RECONCILIATION,
            size -> rows(deliveryStore.reconcileStaleDestinations(size)),
            batch -> {});
    succeeded &=
        runBatches(
            DELETED_ENDPOINT_SWEEP,
            size -> rows(deliveryStore.cancelQueuedDeliveriesOfDeletedEndpoints(size)),
            this::swept);
    return succeeded;
  }

  /**
   * Dead-letters queued deliveries whose cycle deadline has passed, in set-based batches, without
   * admission (audit M-31).
   */
  @Scheduled(fixedDelayString = "${hookrelay.delivery.dispatcher.recovery-interval:5s}")
  public void expireHorizon() {
    if (!running) {
      return;
    }
    try (LogContext _ = LogContext.of(LogContext.LOOP, HookRelayMeters.LOOP_HORIZON_EXPIRY)) {
      long started = System.nanoTime();
      horizonExpiryLoop.record(
          started, runBatches(HORIZON_EXPIRY, deliveryStore::expireHorizons, this::deadLettered));
    }
  }

  // ==================== HOUSEKEEPING ====================

  /**
   * Runs one housekeeping job in batches of {@code housekeepingBatchSize} rows until a batch is
   * short, {@code maxBatchesPerTick} batches have run, or the dispatcher stops. A failed batch is
   * logged and ends the job's tick; the next tick starts again. Lease recovery and horizon expiry
   * each have their own scheduler thread, so a failure or a long tick of one never delays the
   * other; endpoint reconciliation follows lease recovery on its thread. {@code committed} receives
   * each batch after it committed, for the meters.
   *
   * @return {@code false} when a batch failed, {@code true} otherwise
   */
  private boolean runBatches(
      String job, IntFunction<HousekeepingBatch> batch, Consumer<HousekeepingBatch> committed) {
    int batchSize = properties.housekeepingBatchSize();
    int total = 0;
    int batches = 0;
    int processed = batchSize;
    while (processed == batchSize && batches < properties.maxBatchesPerTick() && running) {
      HousekeepingBatch result;
      try {
        result = batch.apply(batchSize);
      } catch (RuntimeException e) {
        log.warn("{} batch failed after {} row(s) this tick: {}", job, total, e.getMessage(), e);
        return false;
      }
      committed.accept(result);
      processed = result.rows();
      batches++;
      total += processed;
      if (processed > 0) {
        log.atInfo()
            .setMessage("Housekeeping batch committed")
            .addKeyValue("job", job)
            .addKeyValue("rows", processed)
            .addKeyValue("deadLettered", new TreeMap<>(result.deadLetteredByReason()).toString())
            .log();
      }
    }
    if (processed == batchSize && total > 0) {
      log.info(
          "{}: {} delivery row(s) in {} batch(es); more remain for the next tick",
          job,
          total,
          batches);
    }
    return true;
  }

  /** A batch of a job that makes no delivery terminal: its row count only. */
  private static HousekeepingBatch rows(int rows) {
    return new HousekeepingBatch(rows, Map.of());
  }

  /** Counts a committed lease-recovery batch: the recovered leases and its dead letters. */
  private void recovered(HousekeepingBatch batch) {
    recoveredLeases.increment(batch.rows());
    deadLettered(batch);
  }

  /** Counts the dead letters of a committed batch by reason. */
  private void deadLettered(HousekeepingBatch batch) {
    batch
        .deadLetteredByReason()
        .forEach((reason, rows) -> terminal(DeliveryStatus.DEAD_LETTERED, reason, rows));
  }

  /** Counts a committed deleted-endpoint sweep batch: every row was cancelled. */
  private void swept(HousekeepingBatch batch) {
    if (batch.rows() > 0) {
      terminal(DeliveryStatus.CANCELLED, DeliveryErrorCodes.ENDPOINT_DELETED, batch.rows());
    }
  }

  private void terminal(DeliveryStatus status, String reason, int rows) {
    meterRegistry
        .counter(
            HookRelayMeters.DELIVERY_TERMINAL,
            HookRelayMeters.STATUS,
            status.name(),
            HookRelayMeters.REASON,
            HookRelayMeters.errorCode(reason))
        .increment(rows);
  }

  // ==================== DISPATCH ====================

  /**
   * Reserves {@code count} workers before claiming. Checking {@code running} under the lock that
   * {@link #stop} takes to clear it means a claim either starts before the stop, and the drain
   * waits for its deliveries, or does not start at all.
   */
  private boolean reserveWorkers(int count) {
    drainLock.lock();
    try {
      if (!running) {
        return false;
      }
      inFlight.addAndGet(count);
      return true;
    } finally {
      drainLock.unlock();
    }
  }

  /**
   * Hands one claimed delivery to the worker pool, or back to PostgreSQL if the pool refuses;
   * {@code claimedAtNanos} is when its claim committed.
   */
  private void submit(Delivery delivery, long claimedAtNanos) {
    AttemptTask task =
        new AttemptTask(
            delivery.projectId(),
            delivery.id(),
            delivery.eventId(),
            delivery.endpointId(),
            delivery.leaseToken(),
            claimedAtNanos);
    try {
      workerExecutor.execute(() -> runAttempt(task));
    } catch (RejectedExecutionException e) {
      handBack(task.projectId(), task.deliveryId(), task.leaseToken());
    }
  }

  /**
   * Runs on a delivery worker thread; always returns the admission and the worker slot. Every line
   * the attempt logs carries its {@code projectId}, {@code deliveryId}, {@code eventId} and {@code
   * endpointId} (ADR-022); the worker adds {@code attempt} and {@code cycle} once the attempt has
   * started. The whole MDC is cleared when the task ends, so nothing leaks to the next task on this
   * pooled thread.
   */
  private void runAttempt(AttemptTask task) {
    try (LogContext _ =
        LogContext.of(LogContext.PROJECT_ID, task.projectId())
            .and(LogContext.DELIVERY_ID, task.deliveryId())
            .and(LogContext.EVENT_ID, task.eventId())
            .and(LogContext.ENDPOINT_ID, task.endpointId())) {
      attempt(task);
    } finally {
      MDC.clear();
      finished(task.projectId());
    }
  }

  /** The attempt of {@link #runAttempt}; a failure is logged inside the task's log context. */
  private void attempt(AttemptTask task) {
    try {
      deliveryWorker.process(
          task.projectId(), task.deliveryId(), task.leaseToken(), task.claimedAtNanos());
    } catch (RuntimeException e) {
      log.warn("Delivery {} processing failed: {}", task.deliveryId(), e.getMessage(), e);
    }
  }

  /**
   * The identifiers a worker task needs, never the destination URL, and when its claim committed
   * ({@link System#nanoTime()}).
   */
  private record AttemptTask(
      UUID projectId,
      UUID deliveryId,
      UUID eventId,
      UUID endpointId,
      UUID leaseToken,
      long claimedAtNanos) {}

  /** The pool refused the attempt: return the claim to PostgreSQL, due now, no attempt used. */
  private void handBack(UUID projectId, UUID deliveryId, UUID leaseToken) {
    workerRejections.increment();
    try {
      boolean released =
          deliveryStore.releaseClaim(projectId, deliveryId, leaseToken, WORKER_SATURATED);
      log.warn(
          "Delivery worker pool rejected a claimed delivery; reason={} projectId={}"
              + " deliveryId={} released={}",
          WORKER_SATURATED,
          projectId,
          deliveryId,
          released);
    } catch (RuntimeException e) {
      // The lease stays; lease recovery reschedules the delivery when it expires.
      log.warn(
          "Handing back a rejected delivery failed; projectId={} deliveryId={}",
          projectId,
          deliveryId,
          e);
    } finally {
      finished(projectId);
    }
  }

  /**
   * One claimed delivery is done: returns its project admission and its worker, and wakes the
   * dispatch loop so that the freed worker is claimed for promptly.
   */
  private void finished(UUID projectId) {
    dispatchControl.release(projectId);
    returnWorkers(1);
    claimTrigger.workerFreed();
  }

  /** Returns {@code count} reserved workers and wakes the drain when none is left. */
  private void returnWorkers(int count) {
    if (count > 0 && inFlight.addAndGet(-count) == 0) {
      drainLock.lock();
      try {
        drained.signalAll();
      } finally {
        drainLock.unlock();
      }
    }
  }

  // ==================== LIFECYCLE ====================

  @Override
  public void start() {
    drainLock.lock();
    try {
      claimTrigger.open();
      running = true;
    } finally {
      drainLock.unlock();
    }
  }

  /** Stops claiming and waits for in-flight attempts on the calling thread. */
  @Override
  public void stop() {
    stopClaiming();
    awaitDrained();
  }

  /**
   * Stops claiming and drains in-flight attempts off the caller's thread, so that the web server
   * shuts down gracefully in the same phase and within the same budget.
   */
  @Override
  public void stop(Runnable callback) {
    stopClaiming();
    Thread.ofPlatform()
        .name("delivery-dispatcher-drain")
        .daemon()
        .start(() -> {
          try {
            awaitDrained();
          } finally {
            callback.run();
          }
        });
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** Drains together with the web server, after the scheduler (phase {@code MAX_VALUE}). */
  @Override
  public int getPhase() {
    return WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE;
  }

  /** Workers reserved for a claim or running an attempt. */
  int inFlight() {
    return inFlight.get();
  }

  private void stopClaiming() {
    drainLock.lock();
    try {
      running = false;
    } finally {
      drainLock.unlock();
    }
    claimTrigger.close();
  }

  private void awaitDrained() {
    long remaining = drainTimeout.toNanos();
    drainLock.lock();
    try {
      while (inFlight.get() > 0 && remaining > 0) {
        remaining = drained.awaitNanos(remaining);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      drainLock.unlock();
    }
    int left = inFlight.get();
    if (left > 0) {
      log.warn(
          "Delivery dispatcher stopped with {} attempt(s) still running after {}; their leases"
              + " are recovered when they expire",
          left,
          drainTimeout);
    } else {
      log.info("Delivery dispatcher stopped; no attempts in flight");
    }
  }
}
