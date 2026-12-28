package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.time.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A seeded model of one failing endpoint's lane (defect R9.2-GD3-C5A-GAPS, ADR-018 amendment of
 * 2026-12-29): the production {@link RetryScheduler} and {@link DispatchControlService} on virtual
 * time, with no database, thread or wait. It shows where a retry's lateness comes from and that the
 * scheduler's margin covers it.
 *
 * <p>The load is that of the staging game day's decision C5a: 4 events per second for ten minutes,
 * every attempt fails at once, so the lane needs up to 16 attempts per second. The lane makes one
 * attempt at a time (ADR-017), in due order. One cycle (claim, start, request, finish, next claim)
 * takes about {@link #CYCLE_MILLIS}; for {@link #SLOW_SECONDS} of every {@link #SLOW_EVERY_SECONDS}
 * it takes {@link #SLOW_CYCLE_MILLIS}, 13 attempts per second, the rate at which the staging load
 * trial of 2026-12-28 worked while its one retry was late: less than the demand, so due work
 * queues. The model is set to about that trial's lateness (p50 0.17 s, p99 0.78 s, maximum 1.84 s;
 * its own p99 is 0.9 to 1.3 s), not derived from the host, and predicts nothing about a slower one.
 */
class RetryGapLaneModelTest {

  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
  private static final UUID PROJECT = UUID.fromString("00000000-0000-0000-0000-000000000001");

  private static final int EVENTS_PER_SECOND = 4;
  private static final int PHASE_SECONDS = 600;
  private static final int CYCLE_MILLIS = 52;
  private static final int SLOW_CYCLE_MILLIS = 77;
  private static final int SLOW_SECONDS = 5;
  private static final int SLOW_EVERY_SECONDS = 60;
  private static final int ATTEMPT_MILLIS = 6;

  /** The retry steps that fall inside the phase: 10 s, 1 min and 5 min. */
  private static final int JUDGED_STEPS = 3;

  private final DeliveryDispatcherProperties dispatcher =
      new DeliveryDispatcherProperties(null, null, 0, null, null, 0, 0, "model", 0, 0, null);

  // ==================== LANE MODEL TESTS ====================

  @ParameterizedTest(name = "seed {0}")
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
  void givenLaneThatFallsBehindForSeconds_whenRetriesQueue_thenEveryStartStaysWithinFiftyPercent(
      long seed) {
    // Given: the production retry policy and start limit on a lane that is slow now and then

    // When
    Lane lane = run(seed);

    // Then: the lateness is of the trial's size, and no start-to-start gap leaves step +/- 50 %
    assertThat(lane.latenessMillis()).hasSizeGreaterThan(5_000);
    assertThat(lane.latenessPercentile(100)).as("largest lateness, ms").isBetween(1_000L, 2_990L);
    assertThat(lane.gapsOutside()).as("gaps outside; %s", lane).isEmpty();
  }

  // ==================== MODEL ====================

  /** One due attempt; {@code previousStart} is null for a delivery's first attempt. */
  private record Due(Instant at, int delivery, int cycleAttempt, Instant previousStart) {}

  private Lane run(long seed) {
    Random random = new Random(seed);
    MutableClock clock = new MutableClock(START);
    DispatchControlService admission = new DispatchControlService(clock);
    RetryScheduler scheduler = new RetryScheduler(RetryPolicyProperties.defaults(), random);
    Instant phaseEnd = START.plusSeconds(PHASE_SECONDS);
    Instant cycleDeadline = START.plus(Duration.ofDays(1));
    PriorityQueue<Due> queue =
        new PriorityQueue<>(Comparator.comparing(Due::at).thenComparingInt(Due::delivery));
    for (int event = 0; event < EVENTS_PER_SECOND * PHASE_SECONDS; event++) {
      long fanOutMillis = 20 + random.nextLong(20);
      Instant due = START.plusMillis(event * 1_000L / EVENTS_PER_SECOND + fanOutMillis);
      queue.add(new Due(due, event, 1, null));
    }

    Lane lane = new Lane(new ArrayList<>(), new ArrayList<>());
    Instant laneFree = START;
    while (!queue.isEmpty()) {
      Due next = queue.poll();
      // An idle lane finds due work at the next poll, a busy one when its attempt has finished.
      Instant claim =
          next.at().isAfter(laneFree)
              ? next.at().plusMillis(random.nextLong(dispatcher.pollingInterval().toMillis()))
              : laneFree;
      clock.set(claim);
      while (admission
          .saturatedProjects(
              dispatcher.maxConcurrentPerProject(), dispatcher.ratePerProjectPerSecond())
          .contains(PROJECT)) {
        clock.advance(
            admission
                .untilRateAdmission(dispatcher.ratePerProjectPerSecond())
                .orElseThrow()
                .plusMillis(1));
      }
      Instant started = clock.instant();
      if (!started.isBefore(phaseEnd)) {
        break;
      }
      admission.acquire(PROJECT);
      admission.release(PROJECT);
      if (next.previousStart() != null) {
        lane.record(next, started);
      }
      laneFree = started.plusMillis(cycleMillis(started, random));
      if (next.cycleAttempt() <= JUDGED_STEPS) {
        Instant due =
            scheduler.nextAttemptAt(
                next.cycleAttempt(), null, started.plusMillis(ATTEMPT_MILLIS), cycleDeadline);
        queue.add(new Due(due, next.delivery(), next.cycleAttempt() + 1, started));
      }
    }
    return lane;
  }

  /** The cycle's length at {@code at}, within 30 % either way. */
  private static long cycleMillis(Instant at, Random random) {
    long second = Duration.between(START, at).toSeconds();
    boolean slow = second % SLOW_EVERY_SECONDS >= SLOW_EVERY_SECONDS - SLOW_SECONDS;
    int typical = slow ? SLOW_CYCLE_MILLIS : CYCLE_MILLIS;
    return Math.round(typical * (0.7 + 0.6 * random.nextDouble()));
  }

  /** The retries of one run: how late each started, and the gaps outside their step's window. */
  private record Lane(List<Long> latenessMillis, List<String> gapsOutside) {

    void record(Due retry, Instant started) {
      latenessMillis.add(Duration.between(retry.at(), started).toMillis());
      Duration step = RetryPolicyProperties.defaults().schedule().get(retry.cycleAttempt() - 2);
      Duration gap = Duration.between(retry.previousStart(), started);
      Duration shortest = step.dividedBy(2);
      if (gap.compareTo(shortest) < 0 || gap.compareTo(step.plus(shortest)) > 0) {
        gapsOutside.add(step + " step: " + gap);
      }
    }

    long latenessPercentile(int percent) {
      List<Long> sorted = latenessMillis.stream().sorted().toList();
      return sorted.get(Math.max(1, Math.ceilDiv(percent * sorted.size(), 100)) - 1);
    }

    @Override
    public String toString() {
      return "%d retries, lateness p50 %d ms, p99 %d ms, max %d ms"
          .formatted(
              latenessMillis.size(),
              latenessPercentile(50),
              latenessPercentile(99),
              latenessPercentile(100));
    }
  }
}
