package com.hookrelay.delivery.application;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Project-scoped and endpoint-scoped dispatch admission controls.
 *
 * <p>Tracks active claim counts and per-second rate limits in memory, bounded by configured
 * maximums. Callers must acquire before claiming a delivery and release after the attempt is
 * finalized (success, permanent failure, or dead-letter). All counters are approximate and
 * eventually consistent across application instances; the database remains the source of truth for
 * claim ownership.
 *
 * <p>Thread safety (audit L-11): the dispatcher's poller acquires while delivery workers release
 * from their own threads, so the check and the increment of {@link #tryAcquire} and the decrement
 * of {@link #release} run under one {@link ReentrantLock}. The critical section is a few map
 * operations. The counter maps stay concurrent so that {@link #projectActiveClaims} and {@link
 * #endpointActiveClaims} read without the lock. A release never drives a counter below zero.
 */
@Service
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DispatchControlService {

  private static final Duration RATE_WINDOW = Duration.ofSeconds(1);

  private final InstantSource clock;
  private final ReentrantLock lock = new ReentrantLock();

  /** Active claim count per project; absent means zero. */
  private final ConcurrentHashMap<UUID, Integer> projectActiveClaims = new ConcurrentHashMap<>();

  /** Active claim count per endpoint; absent means zero. */
  private final ConcurrentHashMap<UUID, Integer> endpointActiveClaims = new ConcurrentHashMap<>();

  /** Recent start timestamps per project for sliding-window rate limiting; guarded by the lock. */
  private final Map<UUID, Deque<Instant>> projectStartTimes = new HashMap<>();

  /** Recent start timestamps per endpoint for sliding-window rate limiting; guarded by the lock. */
  private final Map<UUID, Deque<Instant>> endpointStartTimes = new HashMap<>();

  public DispatchControlService() {
    this(InstantSource.system());
  }

  /** Uses {@code clock} for the rate-limit window; tests inject a controllable source. */
  public DispatchControlService(InstantSource clock) {
    this.clock = clock;
  }

  /**
   * Attempts to acquire dispatch capacity for a project/endpoint pair.
   *
   * @return true if capacity is available and counters were incremented; false if the project or
   *     endpoint is at its concurrency or rate limit.
   */
  public boolean tryAcquire(
      UUID projectId,
      UUID endpointId,
      int maxConcurrentPerProject,
      int maxConcurrentPerEndpoint,
      int ratePerProjectPerSecond,
      int ratePerEndpointPerSecond) {
    lock.lock();
    try {
      Instant now = clock.instant();
      if (projectActiveClaims.getOrDefault(projectId, 0) >= maxConcurrentPerProject
          || endpointActiveClaims.getOrDefault(endpointId, 0) >= maxConcurrentPerEndpoint) {
        return false;
      }
      if (!withinRate(projectStartTimes, projectId, now, ratePerProjectPerSecond)
          || !withinRate(endpointStartTimes, endpointId, now, ratePerEndpointPerSecond)) {
        return false;
      }
      projectActiveClaims.merge(projectId, 1, Integer::sum);
      endpointActiveClaims.merge(endpointId, 1, Integer::sum);
      projectStartTimes.computeIfAbsent(projectId, ignored -> new ArrayDeque<>()).addLast(now);
      endpointStartTimes.computeIfAbsent(endpointId, ignored -> new ArrayDeque<>()).addLast(now);
      return true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Releases one unit of dispatch capacity for a project/endpoint pair. Releasing without a
   * matching acquisition is a no-op: counters never become negative.
   */
  public void release(UUID projectId, UUID endpointId) {
    lock.lock();
    try {
      projectActiveClaims.computeIfPresent(projectId, (id, count) -> decrement(count));
      endpointActiveClaims.computeIfPresent(endpointId, (id, count) -> decrement(count));
    } finally {
      lock.unlock();
    }
  }

  /** Returns the current active claim count for a project. */
  public int projectActiveClaims(UUID projectId) {
    return projectActiveClaims.getOrDefault(projectId, 0);
  }

  /** Returns the current active claim count for an endpoint. */
  public int endpointActiveClaims(UUID endpointId) {
    return endpointActiveClaims.getOrDefault(endpointId, 0);
  }

  /** Returning {@code null} from a remapping function removes the entry. */
  private static Integer decrement(int count) {
    return count <= 1 ? null : count - 1;
  }

  /**
   * Drops starts older than the window and reports whether another start fits. An emptied history
   * is removed, so idle projects and endpoints do not accumulate entries.
   */
  private static boolean withinRate(
      Map<UUID, Deque<Instant>> startTimes, UUID id, Instant now, int maxPerSecond) {
    Deque<Instant> times = startTimes.get(id);
    if (times == null) {
      return true;
    }
    Instant cutoff = now.minus(RATE_WINDOW);
    while (!times.isEmpty() && times.peekFirst().isBefore(cutoff)) {
      times.pollFirst();
    }
    if (times.isEmpty()) {
      startTimes.remove(id);
      return true;
    }
    return times.size() < maxPerSecond;
  }
}
