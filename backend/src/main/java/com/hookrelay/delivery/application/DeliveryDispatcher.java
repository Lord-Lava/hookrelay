package com.hookrelay.delivery.application;

import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Claims due deliveries and hands them to the bounded delivery worker pool (ADR-017).
 *
 * <p>Execution model (audit H-03). Each {@code @Scheduled} loop has its own scheduler thread
 * ({@code spring.task.scheduling.pool.size}), and no loop performs HTTP: {@link #pollAndDispatch}
 * claims at most as many rows as there are free workers ({@code free = min(maxConcurrentClaims,
 * workers - inFlight)}), reserves a worker before each claim and submits each claimed delivery to
 * the worker pool. When every worker is busy the poller claims nothing, so due work waits in
 * PostgreSQL, not in memory.
 *
 * <p>A submission the pool rejects (impossible by construction, still handled) hands the claim back
 * with {@link DeliveryStore#releaseClaim} and {@code WORKER_SATURATED}: due again at once, no
 * attempt consumed.
 *
 * <p>Lifecycle (audit L-25). The dispatcher is a {@link SmartLifecycle} in the web server's
 * graceful-shutdown phase. While it is not running, every loop returns at once, and a poll that is
 * claiming re-checks the flag before each further claim. {@link #stop(Runnable)} clears the flag
 * and waits, off the caller's thread, for in-flight attempts to finish, at most {@code
 * spring.lifecycle.timeout-per-shutdown-phase} minus one second; attempts still running then are
 * logged and left to lease recovery.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DeliveryDispatcher implements SmartLifecycle {

  /** Reason code of a claim handed back because no worker could take it. */
  static final String WORKER_SATURATED = "WORKER_SATURATED";

  private static final Duration DRAIN_HEADROOM = Duration.ofSeconds(1);

  private final DeliveryStore deliveryStore;
  private final DeliveryWorker deliveryWorker;
  private final DispatchControlService dispatchControl;
  private final DeliveryDispatcherProperties properties;
  private final Executor workerExecutor;
  private final int workerPoolSize;
  private final Duration drainTimeout;

  private final AtomicInteger inFlight = new AtomicInteger();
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
      LifecycleProperties lifecycle) {
    this(
        deliveryStore,
        deliveryWorker,
        dispatchControl,
        properties,
        workerExecutor,
        workerExecutor.getMaximumPoolSize(),
        drainTimeout(lifecycle.getTimeoutPerShutdownPhase()));
  }

  /** Accepts any executor; unit tests run attempts synchronously or hold them. */
  DeliveryDispatcher(
      DeliveryStore deliveryStore,
      DeliveryWorker deliveryWorker,
      DispatchControlService dispatchControl,
      DeliveryDispatcherProperties properties,
      Executor workerExecutor,
      int workerPoolSize,
      Duration drainTimeout) {
    this.deliveryStore = deliveryStore;
    this.deliveryWorker = deliveryWorker;
    this.dispatchControl = dispatchControl;
    this.properties = properties;
    this.workerExecutor = workerExecutor;
    this.workerPoolSize = workerPoolSize;
    this.drainTimeout = drainTimeout;
  }

  /** The shutdown phase budget minus one second of headroom, never negative. */
  static Duration drainTimeout(Duration timeoutPerShutdownPhase) {
    Duration remaining = timeoutPerShutdownPhase.minus(DRAIN_HEADROOM);
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  /**
   * Claims due deliveries up to the number of free workers and submits each to the worker pool.
   * Called on a fixed delay; never performs HTTP itself.
   */
  @Scheduled(fixedDelayString = "${hookrelay.delivery.dispatcher.polling-interval:250ms}")
  public void pollAndDispatch() {
    if (!running) {
      return;
    }
    int free = Math.min(properties.maxConcurrentClaims(), workerPoolSize - inFlight.get());
    if (free <= 0) {
      return;
    }
    List<Delivery> due = deliveryStore.listDue(Instant.now(), free);
    for (Delivery delivery : due) {
      if (!running) {
        return;
      }
      dispatch(delivery);
    }
  }

  /** Recovers expired leases and retries them. */
  @Scheduled(fixedDelayString = "${hookrelay.delivery.dispatcher.recovery-interval:5s}")
  public void recoverExpiredLeases() {
    if (!running) {
      return;
    }

    Instant now = Instant.now();
    List<Delivery> expired = deliveryStore.listExpiredLeases(now, properties.maxConcurrentClaims());

    for (Delivery delivery : expired) {
      if (!running) {
        return;
      }
      if (!tryAcquire(delivery)) {
        continue;
      }

      try {
        deliveryStore.recoverExpired(delivery.projectId(), delivery.id(), delivery.leaseToken());
        dispatchControl.release(delivery.projectId(), delivery.endpointId());
      } catch (Exception e) {
        log.warn("Lease recovery for delivery {} failed: {}", delivery.id(), e.getMessage(), e);
        dispatchControl.release(delivery.projectId(), delivery.endpointId());
      }
    }
  }

  /** Expires queued deliveries whose cycle deadline has passed. */
  @Scheduled(fixedDelayString = "${hookrelay.delivery.dispatcher.recovery-interval:5s}")
  public void expireHorizon() {
    if (!running) {
      return;
    }
    Instant now = Instant.now();
    List<Delivery> expired =
        deliveryStore.listExpiredDeliveries(now, properties.maxConcurrentClaims());

    for (Delivery delivery : expired) {
      if (!running) {
        return;
      }
      if (delivery.status() != DeliveryStatus.PENDING
          && delivery.status() != DeliveryStatus.RETRY_SCHEDULED) {
        continue;
      }

      if (!tryAcquire(delivery)) {
        continue;
      }

      try {
        deliveryStore.expireHorizon(delivery.projectId(), delivery.id());
        dispatchControl.release(delivery.projectId(), delivery.endpointId());
      } catch (Exception e) {
        log.warn("Expiration for delivery {} failed: {}", delivery.id(), e.getMessage(), e);
        dispatchControl.release(delivery.projectId(), delivery.endpointId());
      }
    }
  }

  // ==================== DISPATCH ====================

  /**
   * Admits, reserves a worker, claims and submits one due delivery. A lost or failed claim returns
   * the admission and the reserved worker.
   */
  private void dispatch(Delivery delivery) {
    UUID projectId = delivery.projectId();
    UUID endpointId = delivery.endpointId();
    if (!tryAcquire(delivery)) {
      return;
    }
    if (!reserveWorker()) {
      dispatchControl.release(projectId, endpointId);
      return;
    }
    Optional<Delivery> claimed;
    try {
      claimed =
          deliveryStore.claim(
              projectId, delivery.id(), properties.instanceId(), properties.leaseDuration());
    } catch (RuntimeException e) {
      log.warn("Delivery {} claim failed: {}", delivery.id(), e.getMessage(), e);
      finished(projectId, endpointId);
      return;
    }
    if (claimed.isEmpty()) {
      // Claim lost to another instance, or the row is no longer due.
      finished(projectId, endpointId);
      return;
    }
    UUID leaseToken = claimed.get().leaseToken();
    try {
      workerExecutor.execute(() -> runAttempt(projectId, endpointId, delivery.id(), leaseToken));
    } catch (RejectedExecutionException e) {
      handBack(projectId, endpointId, delivery.id(), leaseToken);
    }
  }

  /**
   * Counts a worker as taken before claiming. Checking {@code running} under the lock that {@link
   * #stop} takes to clear it means a claim either starts before the stop, and the drain waits for
   * it, or does not start at all.
   */
  private boolean reserveWorker() {
    drainLock.lock();
    try {
      if (!running) {
        return false;
      }
      inFlight.incrementAndGet();
      return true;
    } finally {
      drainLock.unlock();
    }
  }

  /** Runs on a delivery worker thread; always returns the admission and the worker slot. */
  private void runAttempt(UUID projectId, UUID endpointId, UUID deliveryId, UUID leaseToken) {
    try {
      deliveryWorker.process(projectId, deliveryId, leaseToken);
    } catch (RuntimeException e) {
      log.warn("Delivery {} processing failed: {}", deliveryId, e.getMessage(), e);
    } finally {
      finished(projectId, endpointId);
    }
  }

  /** The pool refused the attempt: return the claim to PostgreSQL, due now, no attempt used. */
  private void handBack(UUID projectId, UUID endpointId, UUID deliveryId, UUID leaseToken) {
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
      finished(projectId, endpointId);
    }
  }

  private void finished(UUID projectId, UUID endpointId) {
    dispatchControl.release(projectId, endpointId);
    if (inFlight.decrementAndGet() == 0) {
      drainLock.lock();
      try {
        drained.signalAll();
      } finally {
        drainLock.unlock();
      }
    }
  }

  private boolean tryAcquire(Delivery delivery) {
    return dispatchControl.tryAcquire(
        delivery.projectId(),
        delivery.endpointId(),
        properties.maxConcurrentPerProject(),
        properties.maxConcurrentPerEndpoint(),
        properties.ratePerProjectPerSecond(),
        properties.ratePerEndpointPerSecond());
  }

  // ==================== LIFECYCLE ====================

  @Override
  public void start() {
    drainLock.lock();
    try {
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
