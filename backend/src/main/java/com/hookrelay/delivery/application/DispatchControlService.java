package com.hookrelay.delivery.application;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Per-project dispatch admission of this instance (ADR-017).
 *
 * <p>Tracks, in memory, the attempts each project has in flight on this instance and the attempt
 * starts of the last second. The limits are therefore approximate and per instance: several
 * instances together can exceed a project's limits, and the counters reset on restart (audit M-30,
 * accepted and documented). Exactly one attempt per endpoint fleet-wide is enforced in PostgreSQL
 * by the claim ({@code DeliveryStore.claimBatch}), not here.
 *
 * <p>The dispatcher asks for {@link #saturatedProjects} before a claim, passes them to the claim as
 * projects to skip, then calls {@link #acquire} for every claimed delivery and {@link #release}
 * when its attempt ends. Housekeeping (lease recovery, horizon expiry) takes no admission: it makes
 * no network call (remediation step R3.3). The poller is a single scheduled thread, so {@code
 * saturatedProjects}, the claim and {@code acquire} never race each other; only {@link #release}
 * from worker threads does. A project one below its limit when {@code saturatedProjects} is read
 * can therefore be claimed one whole per-project batch more, so at most {@code 2 x
 * maxConcurrentPerProject - 1} of its attempts run on one instance (ADR-017). The former {@code
 * tryAcquire}, which had no production caller since R3.3, was removed after the PR #26 review.
 * Before it waits for the next claim, the dispatcher asks {@link #untilRateAdmission} when a
 * project held back by its start rate may start again, so that it claims then instead of after its
 * polling interval (remediation step R5.4b, finding F2).
 *
 * <p>Thread safety (audit L-11): the dispatcher's poller acquires while delivery workers release
 * from their own threads, so every read-modify-write runs under one {@link ReentrantLock}. The
 * critical sections are a few map operations. The counter map stays concurrent so that {@link
 * #projectActiveClaims} reads without the lock. A release never drives a counter below zero.
 */
@Service
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DispatchControlService {

  private static final Duration RATE_WINDOW = Duration.ofSeconds(1);

  private final InstantSource clock;
  private final ReentrantLock lock = new ReentrantLock();

  /** Active claim count per project; absent means zero. */
  private final ConcurrentHashMap<UUID, Integer> projectActiveClaims = new ConcurrentHashMap<>();

  /** Recent start timestamps per project for sliding-window rate limiting; guarded by the lock. */
  private final Map<UUID, Deque<Instant>> projectStartTimes = new HashMap<>();

  public DispatchControlService() {
    this(InstantSource.system());
  }

  /** Uses {@code clock} for the rate-limit window; tests inject a controllable source. */
  public DispatchControlService(InstantSource clock) {
    this.clock = clock;
  }

  /**
   * Projects that may not start another attempt on this instance now: those with at least {@code
   * maxConcurrentPerProject} attempts in flight, or with at least {@code ratePerProjectPerSecond}
   * starts in the last second. Prunes start times older than the window.
   *
   * @return a snapshot; empty when no project is saturated
   */
  public Set<UUID> saturatedProjects(int maxConcurrentPerProject, int ratePerProjectPerSecond) {
    lock.lock();
    try {
      Instant cutoff = clock.instant().minus(RATE_WINDOW);
      Set<UUID> saturated = new HashSet<>();
      projectActiveClaims.forEach((projectId, active) -> {
        if (active >= maxConcurrentPerProject) {
          saturated.add(projectId);
        }
      });
      Iterator<Map.Entry<UUID, Deque<Instant>>> entries = projectStartTimes.entrySet().iterator();
      while (entries.hasNext()) {
        Map.Entry<UUID, Deque<Instant>> entry = entries.next();
        Deque<Instant> starts = prune(entry.getValue(), cutoff);
        if (starts.isEmpty()) {
          entries.remove();
        } else if (starts.size() >= ratePerProjectPerSecond) {
          saturated.add(entry.getKey());
        }
      }
      return Set.copyOf(saturated);
    } finally {
      lock.unlock();
    }
  }

  /**
   * How long until a project that {@link #saturatedProjects} reports for its start rate may start
   * again on this instance: the time until enough of its starts have left the one-second window for
   * it to be below {@code ratePerProjectPerSecond}, the shortest over every such project, and never
   * negative. Concurrency saturation is not considered: a finished attempt releases it and wakes
   * the dispatcher by itself. Prunes start times older than the window.
   *
   * @return empty when no project is at its start rate
   */
  public Optional<Duration> untilRateAdmission(int ratePerProjectPerSecond) {
    if (ratePerProjectPerSecond < 1) {
      throw new IllegalArgumentException("ratePerProjectPerSecond must be positive");
    }
    lock.lock();
    try {
      Instant now = clock.instant();
      Instant cutoff = now.minus(RATE_WINDOW);
      Instant earliest = null;
      for (Deque<Instant> recorded : projectStartTimes.values()) {
        Deque<Instant> starts = prune(recorded, cutoff);
        if (starts.size() < ratePerProjectPerSecond) {
          continue;
        }
        Instant admission =
            starts.stream()
                .skip(starts.size() - ratePerProjectPerSecond)
                .findFirst()
                .orElseThrow()
                .plus(RATE_WINDOW);
        if (earliest == null || admission.isBefore(earliest)) {
          earliest = admission;
        }
      }
      if (earliest == null) {
        return Optional.empty();
      }
      Duration until = Duration.between(now, earliest);
      return Optional.of(until.isNegative() ? Duration.ZERO : until);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Counts one claimed delivery of {@code projectId} unconditionally: one more attempt in flight
   * and one start now. The limits were applied, approximately, through {@link #saturatedProjects}
   * before the claim.
   */
  public void acquire(UUID projectId) {
    lock.lock();
    try {
      record(projectId, clock.instant());
    } finally {
      lock.unlock();
    }
  }

  /**
   * Releases one unit of capacity of {@code projectId}. Releasing without a matching acquisition is
   * a no-op: counters never become negative.
   */
  public void release(UUID projectId) {
    lock.lock();
    try {
      projectActiveClaims.computeIfPresent(projectId, (id, count) -> decrement(count));
    } finally {
      lock.unlock();
    }
  }

  /** Returns the current active claim count for a project. */
  public int projectActiveClaims(UUID projectId) {
    return projectActiveClaims.getOrDefault(projectId, 0);
  }

  /** Caller holds the lock. */
  private void record(UUID projectId, Instant now) {
    projectActiveClaims.merge(projectId, 1, Integer::sum);
    projectStartTimes.computeIfAbsent(projectId, ignored -> new ArrayDeque<>()).addLast(now);
  }

  /** Returning {@code null} from a remapping function removes the entry. */
  private static Integer decrement(int count) {
    return count <= 1 ? null : count - 1;
  }

  private static Deque<Instant> prune(Deque<Instant> times, Instant cutoff) {
    while (!times.isEmpty() && times.peekFirst().isBefore(cutoff)) {
      times.pollFirst();
    }
    return times;
  }
}
