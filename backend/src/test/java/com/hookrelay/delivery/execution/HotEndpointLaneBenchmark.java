package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.bench.BenchmarkReport;
import com.hookrelay.bench.BenchmarkSupport;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.RunResult;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.delivery.application.RetryPolicyProperties;
import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Completion;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Benchmark B4c, the lane of one hot endpoint (remediation analysis of staging game day 2, defect
 * R9.2-GD2-ISOLATION, PR-4). D-02 allows one attempt in flight per endpoint fleet-wide, so an
 * endpoint's attempts form one serial lane, and its cycle (claim, preflight, start, HTTPS request,
 * finish, the next claim) bounds that endpoint's attempts per second. A failing endpoint at 10
 * events per second needs 20, then 30, then 40 attempts per second for D-04's retry gaps (10 s, 1
 * min, 5 min, each within 50 %) to hold over game day 3's ten-minute phase a; staging ran about 16
 * to 18.
 *
 * <p>Two projects, one endpoint each, on the loopback TLS receiver of the execution suite ({@link
 * EngineInstance}: the production dispatcher loop, worker pool, store, signer and SSRF-safe
 * transport, every attempt on a new TLS connection): {@code a1} answers {@code 503} with {@code
 * Retry-After: 5} at once, as the staging receiver's {@code http503} mode does, and {@code b1}
 * answers {@code 204} at once. Every instance uses the production retry schedule ({@link
 * RetryPolicyProperties#defaults()}), not the execution suite's two-second step.
 *
 * <ul>
 *   <li><b>Lane cycle</b>: {@value #LANE_BACKLOG} deliveries of {@code a1} due at once (a backlog
 *       that keeps the lane busy), while {@code b1} receives {@value #ARRIVALS_PER_SECOND} per
 *       second for {@value #LANE_RUN_SECONDS} s. Reports {@code a1}'s attempts per second, its
 *       start-to-start gap (the lane cycle, database clock) and the cycle's parts on the JVM clock
 *       (claim statement, claim commit to the worker's return, return to the next claim's commit),
 *       and {@code b1}'s claim-to-attempt latency.
 *   <li><b>Phase a</b>: {@code a1} and {@code b1} each receive {@value #ARRIVALS_PER_SECOND} per
 *       second for {@value #PHASE_A_SECONDS} s, as in game day 3. Reports the D-04 gap check of
 *       {@code gd-attempts.py} (docs/operations/staging-game-day.md section 3) for {@code a1} and
 *       {@code b1}'s claim-to-attempt latency.
 *   <li><b>Phase a at the C5a rate</b>: the same with {@code a1} at {@value
 *       #C5A_ARRIVALS_PER_SECOND} per second, the load of the game day's decision C5a and of the
 *       staging load trial, whose retries stay within the start rate (defect R9.2-GD3-C5A-GAPS).
 * </ul>
 *
 * <p>Every phase-a run also reports each retry's lateness: its start minus the due time that the
 * {@link RetryScheduler} returned for it, as {@code gd-attempts.py} reads it from the backend's log
 * (the due time comes from the JVM's clock, the start from the database's).
 *
 * <p>Each workload runs on the production dispatcher settings and on others. A project with one
 * endpoint can never start more than {@code rate-per-project-per-second} (20 by default) attempts
 * per second on one instance, whatever its lane's speed, so the lane runs also with that limit
 * lifted ({@value #LIFTED_RATE}), which shows the lane's own capacity, and lifted with claims 10 ms
 * apart instead of 25 ms ({@code min-claim-interval}, which spaces the claims of one lane). Phase a
 * runs also on the candidate settings of game day 3: a start rate of {@value #CANDIDATE_RATE} and
 * claims 10 ms apart.
 *
 * <p>No floor: the proposed target (lane of one failing endpoint at least 40 attempts per second on
 * the reference runner) is not approved, so it is recorded as a finding. Every run still asserts
 * the safety properties: no engine failure, never two attempts of one endpoint overlapping (D-02),
 * and every duplicate the receiver saw explained by an attempt that did not succeed. A laptop
 * measures a laptop: the loopback receiver and PostgreSQL in Docker Desktop have none of staging's
 * network or disk latency, so these numbers bound what the code costs, not what staging will reach.
 */
@Tag(Tags.BENCH)
@Timeout(value = 90, unit = TimeUnit.MINUTES)
class HotEndpointLaneBenchmark extends AbstractExecutionIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(HotEndpointLaneBenchmark.class);

  private static final int ARRIVALS_PER_SECOND = 10;

  /**
   * Tenant A's phase-a rate under decision C5a (docs/operations/staging-game-day.md, section 2).
   */
  private static final int C5A_ARRIVALS_PER_SECOND = 4;

  private static final int LANE_BACKLOG = 4_000;
  private static final int LANE_RUN_SECONDS = 20;
  private static final int PHASE_A_SECONDS = 600;
  private static final int RETRY_AFTER_SECONDS = 5;
  private static final int LIFTED_RATE = 100_000;

  /**
   * The dispatcher settings phase a needs at 10 events/s (a maintainer decision, not defaults):
   * {@code rate-per-project-per-second} 50, a quarter above the peak demand of one failing endpoint
   * (40 per second; at exactly 40 the approximate per-instance limit leaves the lane short), and
   * {@code min-claim-interval} 10 ms, which spaces the claims of one lane.
   */
  private static final int CANDIDATE_RATE = 50;

  private static final Duration CANDIDATE_MIN_CLAIM_INTERVAL = Duration.ofMillis(10);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(100);
  private static final Duration DRAIN_BOUND = Duration.ofSeconds(30);
  private static final Duration SEED_BOUND = Duration.ofMinutes(5);

  /** D-04's first three steps (10 s, 1 min, 5 min), each within 50 %, as {@code gd-attempts.py}. */
  private static final double[][] D04_WINDOWS = {{5, 15}, {30, 90}, {150, 450}};

  private static final String PROPOSED_TARGET =
      "PROPOSED, not approved: the lane of one failing endpoint >= 40 attempts/s on the reference"
          + " runner, the capacity game day 3 phase a needs for D-04 at 10 events/s (analysis of"
          + " game day 2, section 2.3); maintainer decision pending";

  /** The due time of each scheduled retry, by {@link #retryKey the attempt that failed}. */
  private final Map<String, Instant> retryDueTimes = new ConcurrentHashMap<>();

  /**
   * The production scheduler on the production schedule; it also records each due time it returns
   * under the identifiers that the worker keeps in the MDC while an attempt runs.
   */
  @Override
  protected RetryScheduler retryScheduler() {
    return new RetryScheduler(RetryPolicyProperties.defaults()) {
      @Override
      public Instant nextAttemptAt(
          int cycleAttemptNumber, Integer retryAfterSeconds, Instant now, Instant cycleDeadline) {
        Instant due =
            super.nextAttemptAt(cycleAttemptNumber, retryAfterSeconds, now, cycleDeadline);
        if (due != null && MDC.get(LogContext.ATTEMPT) != null) {
          retryDueTimes.put(
              retryKey(
                  MDC.get(LogContext.DELIVERY_ID),
                  MDC.get(LogContext.CYCLE),
                  MDC.get(LogContext.ATTEMPT)),
              due);
        }
        return due;
      }
    };
  }

  private static String retryKey(Object deliveryId, Object cycle, Object attempt) {
    return deliveryId + "/" + cycle + "/" + attempt;
  }

  // ==================== LANE CYCLE ====================

  @Test
  void givenHotFailingEndpointBacklog_whenDispatchingOnProductionSettings_thenLaneCycleRecorded()
      throws Exception {
    laneCycle("hot-endpoint-lane", Settings.defaults());
  }

  @Test
  void givenHotFailingEndpointBacklog_whenProjectStartRateLifted_thenLaneCycleRecorded()
      throws Exception {
    laneCycle(
        "hot-endpoint-lane-rate-lifted",
        Settings.defaults().withRatePerProjectPerSecond(LIFTED_RATE));
  }

  @Test
  void givenHotFailingEndpointBacklog_whenRateLiftedAndClaimsTenMillisApart_thenLaneCycleRecorded()
      throws Exception {
    laneCycle(
        "hot-endpoint-lane-rate-lifted-claim-10ms",
        Settings.defaults()
            .withRatePerProjectPerSecond(LIFTED_RATE)
            .withMinClaimInterval(CANDIDATE_MIN_CLAIM_INTERVAL));
  }

  // ==================== PHASE A ====================

  @Test
  void givenFailingEndpointAtTenPerSecond_whenDispatchingOnProductionSettings_thenGapsRecorded()
      throws Exception {
    phaseA("hot-endpoint-phase-a", Settings.defaults(), ARRIVALS_PER_SECOND);
  }

  @Test
  void givenFailingEndpointAtFourPerSecond_whenDispatchingOnProductionSettings_thenGapsRecorded()
      throws Exception {
    phaseA("hot-endpoint-phase-a-c5a", Settings.defaults(), C5A_ARRIVALS_PER_SECOND);
  }

  @Test
  void givenFailingEndpointAtTenPerSecond_whenCandidateGameDayThreeSettings_thenGapsRecorded()
      throws Exception {
    phaseA(
        "hot-endpoint-phase-a-rate-50-claim-10ms",
        Settings.defaults()
            .withRatePerProjectPerSecond(CANDIDATE_RATE)
            .withMinClaimInterval(CANDIDATE_MIN_CLAIM_INTERVAL),
        ARRIVALS_PER_SECOND);
  }

  // ==================== WORKLOADS ====================

  private void laneCycle(String name, Settings settings) throws Exception {
    // Given: a1 failing at once, b1 healthy, one engine
    Lanes lanes = lanes(name.replace("-", "").substring(0, 12));
    EngineInstance engine = instance("lane", settings);

    // When: a backlog of a1 due at once while b1 receives 10/s for 20 s; 1 warm-up, 3 measured
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) -> {
          reset();
          seed(lanes.projectA(), lanes.hot(), LANE_BACKLOG);
          seed(lanes.projectB(), lanes.healthy(), LANE_RUN_SECONDS * ARRIVALS_PER_SECOND);
          spaceArrivals(lanes.healthy(), Duration.ZERO, ARRIVALS_PER_SECOND);
          return run(engine, lanes, Duration.ofSeconds(LANE_RUN_SECONDS), true);
        });

    // Then: informational; the safety checks ran inside every run
    BenchmarkReport report =
        report(
                name,
                "B4c lane cycle: "
                    + LANE_BACKLOG
                    + " due deliveries of one endpoint answering 503 at once, one healthy endpoint"
                    + " of another project at 10/s, one engine; value = a1 attempts/s",
                LANE_BACKLOG,
                settings,
                runs)
            .configuration("runSeconds", LANE_RUN_SECONDS);
    write(report, name, runs);
  }

  private void phaseA(String name, Settings settings, int hotArrivalsPerSecond) throws Exception {
    // Given: a1 failing at once, b1 healthy at 10 events/s, one engine, for ten minutes
    Lanes lanes = lanes(name.replace("-", "").substring(0, 12));
    EngineInstance engine = instance("phase-a", settings);
    int hotEvents = PHASE_A_SECONDS * hotArrivalsPerSecond;
    int healthyEvents = PHASE_A_SECONDS * ARRIVALS_PER_SECOND;
    seed(lanes.projectA(), lanes.hot(), hotEvents);
    seed(lanes.projectB(), lanes.healthy(), healthyEvents);
    spaceArrivals(lanes.hot(), Duration.ZERO, hotArrivalsPerSecond);
    spaceArrivals(
        lanes.healthy(), Duration.ofMillis(1_000 / ARRIVALS_PER_SECOND / 2), ARRIVALS_PER_SECOND);

    // When: one run of game day 3's phase a
    RunResult result = run(engine, lanes, Duration.ofSeconds(PHASE_A_SECONDS), false);
    List<Run> runs = List.of(new Run(0, false, result.value(), result.samples(), result.details()));

    // Then: informational; the safety checks ran inside the run
    BenchmarkReport report =
        report(
                name,
                "B4c phase a: one endpoint answering 503 at once and one healthy endpoint of"
                    + " another project, "
                    + hotArrivalsPerSecond
                    + " and "
                    + ARRIVALS_PER_SECOND
                    + " events/s for 600 s, one engine, one run; value = a1 D-04 gaps outside the"
                    + " tolerance",
                (long) hotEvents + healthyEvents,
                settings,
                runs)
            .configuration("phaseSeconds", PHASE_A_SECONDS)
            .configuration("hotArrivalsPerSecond", hotArrivalsPerSecond)
            .configuration("measuredRuns", "1 (a ten-minute phase; no warm-up)");
    write(report, name, runs);
  }

  /**
   * One run: dispatches for {@code length} on the database clock, stops, waits for the attempts in
   * flight, checks the safety properties and measures. The value is {@code a1}'s attempts per
   * second for a lane run and {@code a1}'s gaps outside D-04 for phase a.
   */
  private RunResult run(EngineInstance engine, Lanes lanes, Duration length, boolean laneRun) {
    List<Claim> claimsBefore = engine.claims();
    List<Completion> completionsBefore = engine.completions();
    Map<UUID, Instant> healthyDue = dueTimes(lanes.healthy());
    Instant startedAt = scenario.databaseNow();
    Instant endsAt = startedAt.plus(length);
    engine.startDispatching();
    Poll.until(
        length.plus(DRAIN_BOUND),
        PROBE_INTERVAL,
        "the run's " + length.toSeconds() + " s on the database clock",
        () -> !scenario.databaseNow().isBefore(endsAt));
    engine.stopPolling();
    Poll.until(
        DRAIN_BOUND,
        PROBE_INTERVAL,
        "no attempt in flight after the run",
        () -> scenario.deliveriesWithStatus("IN_PROGRESS") == 0);

    ExecutionInvariants.assertNoEngineFailures(List.of(engine));
    ExecutionInvariants.assertSendsOnWorkerThreads(engine.recordedSendThreads());
    List<Attempt> hot = attempts(lanes.hot());
    List<Attempt> healthy = attempts(lanes.healthy());
    assertThat(overlappingPairs(hot)).as("D-02: overlapping attempts of a1").isZero();
    assertThat(overlappingPairs(healthy)).as("D-02: overlapping attempts of b1").isZero();
    int seenMoreThanOnce = assertDuplicatesExplained();

    List<Attempt> hotInRun = hot.stream().filter(a -> a.startedAt().isBefore(endsAt)).toList();
    List<Double> laneCycleMs = startToStartMillis(hotInRun);
    double seconds =
        hotInRun.size() < 2
            ? 0
            : Duration.between(hotInRun.getFirst().startedAt(), hotInRun.getLast().startedAt())
                    .toNanos()
                / 1e9;
    double attemptsPerSecond = seconds == 0 ? 0 : (hotInRun.size() - 1) / seconds;
    List<Double> healthyLatency = firstAttemptLatencyMillis(healthy, healthyDue);

    Map<String, Object> details = new LinkedHashMap<>();
    details.put("hotAttempts", hotInRun.size());
    details.put("hotAttemptsPerSecond", BenchmarkSupport.round(attemptsPerSecond));
    details.put("hotAttemptOutcomes", outcomes(hotInRun));
    details.put("laneCycleMs", distribution(laneCycleMs));
    details.put("hotMostStartsInOneSecond", mostStartsInOneSecond(hotInRun));
    details.put(
        "hotRequestMs", distribution(hotInRun.stream().map(a -> (double) a.durationMs()).toList()));
    details.putAll(
        laneParts(
            since(engine.claims(), claimsBefore),
            since(engine.completions(), completionsBefore),
            lanes.hot()));
    details.put("healthyAttempts", healthy.size());
    details.put("healthyClaimToAttemptMs", distribution(healthyLatency));
    details.put("handBacks", engine.handBacks());
    details.put("receiverDeliveriesSeenMoreThanOnce", seenMoreThanOnce);
    double value = attemptsPerSecond;
    if (!laneRun) {
      D04Check d04 = d04Gaps(hot, endsAt);
      details.put("d04", d04.summary());
      details.put("hotRetryLatenessSeconds", distribution(retryLatenessSeconds(hotInRun)));
      value = d04.outside();
    }
    log.info("B4c run: {}", details);
    return new RunResult(value, laneCycleMs, details);
  }

  // ==================== LANE PARTS ====================

  /**
   * The parts of {@code a1}'s lane cycle on the JVM clock: the claim transaction of each claim that
   * took {@code a1} ({@code claimBatch} from its start to its commit), the time from that claim's
   * commit to the return of the worker that processed it ({@code process}: preflight, start,
   * request, finish), and from that return to the commit of {@code a1}'s next claim ({@code
   * redispatch}: the dispatcher's wake-up, its minimum claim interval and the claim). Each claim is
   * paired with the first return of the same delivery after it. The worker's return comes a moment
   * after its finish commits, so the next claim can commit first; such pairs are counted, not
   * measured. One attempt in flight per endpoint is checked from the database's attempt spans, not
   * here.
   */
  private static Map<String, Object> laneParts(
      List<Claim> claims, List<Completion> completions, UUID endpoint) {
    List<HotClaim> hotClaims = new ArrayList<>();
    for (Claim claim : claims) {
      for (ClaimedRow row : claim.claimed()) {
        if (row.endpointId().equals(endpoint)) {
          hotClaims.add(new HotClaim(row.deliveryId(), claim.startNanos(), claim.endNanos()));
        }
      }
    }
    hotClaims.sort(Comparator.comparingLong(HotClaim::endNanos));
    Map<UUID, List<Long>> returns = new HashMap<>();
    for (Completion completion : completions) {
      returns
          .computeIfAbsent(completion.deliveryId(), delivery -> new ArrayList<>())
          .add(completion.returnedNanos());
    }
    returns.values().forEach(times -> times.sort(Comparator.naturalOrder()));
    List<Double> claimTransactionMs = new ArrayList<>();
    List<Double> processMs = new ArrayList<>();
    List<Double> redispatchMs = new ArrayList<>();
    int nextClaimBeforeReturn = 0;
    for (int index = 0; index < hotClaims.size(); index++) {
      HotClaim claim = hotClaims.get(index);
      claimTransactionMs.add((claim.endNanos() - claim.startNanos()) / 1e6);
      Long returned =
          returns.getOrDefault(claim.deliveryId(), List.of()).stream()
              .filter(time -> time >= claim.endNanos())
              .findFirst()
              .orElse(null);
      if (returned == null) {
        continue;
      }
      processMs.add((returned - claim.endNanos()) / 1e6);
      if (index + 1 < hotClaims.size()) {
        long next = hotClaims.get(index + 1).endNanos();
        if (next >= returned) {
          redispatchMs.add((next - returned) / 1e6);
        } else {
          nextClaimBeforeReturn++;
        }
      }
    }
    Map<String, Object> parts = new LinkedHashMap<>();
    parts.put("hotClaimTransactionMs", distribution(claimTransactionMs));
    parts.put("hotClaimCommitToWorkerReturnMs", distribution(processMs));
    parts.put("hotWorkerReturnToNextClaimCommitMs", distribution(redispatchMs));
    parts.put("hotNextClaimCommittedBeforeWorkerReturn", nextClaimBeforeReturn);
    return parts;
  }

  /** One claim of {@code a1}: its delivery, and when the claim transaction began and committed. */
  private record HotClaim(UUID deliveryId, long startNanos, long endNanos) {}

  // ==================== D-04 GAP CHECK ====================

  /**
   * {@code gd-attempts.py}'s D-04 check for one endpoint: per cycle, the start-to-start gap of
   * attempts 1 to 2, 2 to 3 and 3 to 4 when both started before {@code phaseEnd}, within 5 to 15 s,
   * 30 to 90 s and 150 to 450 s; a gap whose earlier attempt lasted more than 1 s is excluded, and
   * a cycle whose attempt numbers are not contiguous from its first is skipped.
   */
  private static D04Check d04Gaps(List<Attempt> attempts, Instant phaseEnd) {
    Map<String, List<Attempt>> byCycle =
        attempts.stream()
            .collect(
                Collectors.groupingBy(
                    a -> a.deliveryId() + "/" + a.cycleNumber(),
                    TreeMap::new,
                    Collectors.toList()));
    int within = 0;
    int excludedSlow = 0;
    int skippedPartial = 0;
    List<Double> outsideLatenessSeconds = new ArrayList<>();
    for (List<Attempt> cycle : byCycle.values()) {
      cycle.sort(Comparator.comparingInt(Attempt::attemptNumber));
      int first = cycle.getFirst().attemptNumber();
      boolean contiguous = true;
      for (int index = 0; index < cycle.size(); index++) {
        contiguous &= cycle.get(index).attemptNumber() == first + index;
      }
      if (!contiguous || (cycle.getFirst().cycleNumber() == 0 && first != 1)) {
        skippedPartial++;
        continue;
      }
      for (int index = 0; index + 1 < cycle.size() && index < D04_WINDOWS.length; index++) {
        Attempt earlier = cycle.get(index);
        Attempt later = cycle.get(index + 1);
        if (!later.startedAt().isBefore(phaseEnd)) {
          break;
        }
        double gap = Duration.between(earlier.startedAt(), later.startedAt()).toNanos() / 1e9;
        if (earlier.completedAt() == null
            || Duration.between(earlier.startedAt(), earlier.completedAt()).toNanos()
                > 1_000_000_000L) {
          excludedSlow++;
          continue;
        }
        double low = D04_WINDOWS[index][0];
        double high = D04_WINDOWS[index][1];
        if (gap >= low && gap <= high) {
          within++;
        } else {
          outsideLatenessSeconds.add(gap > high ? gap - high : gap - low);
        }
      }
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("withinCount", within);
    result.put("outsideCount", outsideLatenessSeconds.size());
    result.put("excludedSlowAttemptCount", excludedSlow);
    result.put("skippedPartialCycles", skippedPartial);
    result.put("outsideLatenessSeconds", distribution(outsideLatenessSeconds));
    return new D04Check(outsideLatenessSeconds.size(), result);
  }

  /** Start minus scheduled due time of every retry whose due time was recorded, in seconds. */
  private List<Double> retryLatenessSeconds(List<Attempt> attempts) {
    return attempts.stream()
        .map(attempt -> {
          Instant due =
              retryDueTimes.get(
                  retryKey(
                      attempt.deliveryId(), attempt.cycleNumber(), attempt.attemptNumber() - 1));
          return due == null ? null : Duration.between(due, attempt.startedAt()).toNanos() / 1e9;
        })
        .filter(Objects::nonNull)
        .toList();
  }

  /** The D-04 check of one endpoint: the gaps outside the tolerance and the full summary. */
  private record D04Check(int outside, Map<String, Object> summary) {}

  // ==================== FLEET AND SEEDING ====================

  /** Two projects with one endpoint each: {@code a1} answers 503 at once, {@code b1} 204. */
  private Lanes lanes(String label) {
    UUID projectA = scenario.project(label + "-a");
    UUID projectB = scenario.project(label + "-b");
    UUID hot =
        scenario.endpoint(
            projectA, "/" + label + "/a1", ScriptedResponse.retryAfterSeconds(RETRY_AFTER_SECONDS));
    UUID healthy = scenario.endpoint(projectB, "/" + label + "/b1", ScriptedResponse.ok());
    return new Lanes(projectA, projectB, hot, healthy);
  }

  /** The projects and endpoints of one benchmark. */
  private record Lanes(UUID projectA, UUID projectB, UUID hot, UUID healthy) {}

  private void reset() {
    receiver.clearRecordings();
    // This test's schema holds nothing else; projects, endpoints and control rows are kept.
    jdbc.execute(
        "TRUNCATE delivery_attempts, delivery_cycles, deliveries, event_fanouts, events CASCADE");
  }

  /** Freezes {@code count} events for one endpoint through the production fan-out path. */
  private void seed(UUID project, UUID endpoint, int count) {
    long started = System.nanoTime();
    for (int index = 0; index < count; index++) {
      scenario.fanOut(project, List.of(endpoint));
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(SEED_BOUND);
    }
  }

  /**
   * Spaces the due times of the endpoint's deliveries {@code 1 / perSecond} apart from now plus
   * {@code offset}, in creation order: an open-loop arrival of {@code perSecond} per second.
   */
  private void spaceArrivals(UUID endpoint, Duration offset, int perSecond) {
    int updated =
        jdbc.update(
            """
            WITH ordered AS (
              SELECT project_id, id, row_number() OVER (ORDER BY created_at, id) - 1 AS position
              FROM deliveries WHERE endpoint_id = ?
            )
            UPDATE deliveries d
            SET next_attempt_at = clock_timestamp() + ?::bigint * interval '1 millisecond'
                                  + o.position * (interval '1 second' / ?)
            FROM ordered o
            WHERE d.project_id = o.project_id AND d.id = o.id AND d.status = 'PENDING'
            """,
            endpoint,
            offset.toMillis(),
            perSecond);
    assertThat(updated)
        .isEqualTo(
            scenario.count("SELECT count(*) FROM deliveries WHERE endpoint_id = ?", endpoint));
  }

  // ==================== DATABASE ====================

  /** One attempt row of an endpoint. */
  private record Attempt(
      UUID deliveryId,
      int attemptNumber,
      int cycleNumber,
      Instant startedAt,
      Instant completedAt,
      long durationMs,
      String outcome) {}

  private List<Attempt> attempts(UUID endpoint) {
    return jdbc.query(
        """
        SELECT a.delivery_id, a.attempt_number, a.cycle_number, a.started_at, a.completed_at,
          coalesce(a.duration_ms, 0) AS duration_ms,
          a.outcome || '/' || coalesce(a.error_code, '-') AS outcome
        FROM delivery_attempts a
        JOIN deliveries d ON d.project_id = a.project_id AND d.id = a.delivery_id
        WHERE d.endpoint_id = ?
        ORDER BY a.started_at, a.id
        """,
        (rs, row) -> {
          Timestamp completed = rs.getTimestamp("completed_at");
          return new Attempt(
              rs.getObject("delivery_id", UUID.class),
              rs.getInt("attempt_number"),
              rs.getInt("cycle_number"),
              rs.getTimestamp("started_at").toInstant(),
              completed == null ? null : completed.toInstant(),
              rs.getLong("duration_ms"),
              rs.getString("outcome"));
        },
        endpoint);
  }

  private Map<UUID, Instant> dueTimes(UUID endpoint) {
    Map<UUID, Instant> due = new HashMap<>();
    jdbc.query(
        "SELECT id, next_attempt_at FROM deliveries WHERE endpoint_id = ? AND status = 'PENDING'",
        rs -> {
          due.put(rs.getObject("id", UUID.class), rs.getTimestamp("next_attempt_at").toInstant());
        },
        endpoint);
    return due;
  }

  /** Pairs of consecutive attempts whose spans overlap, as {@code gd-attempts.py} counts them. */
  private static int overlappingPairs(List<Attempt> attempts) {
    int overlapping = 0;
    for (int index = 1; index < attempts.size(); index++) {
      Attempt previous = attempts.get(index - 1);
      if (previous.completedAt() == null
          || attempts.get(index).startedAt().isBefore(previous.completedAt())) {
        overlapping++;
      }
    }
    return overlapping;
  }

  private static List<Double> startToStartMillis(List<Attempt> attempts) {
    List<Double> gaps = new ArrayList<>();
    for (int index = 1; index < attempts.size(); index++) {
      gaps.add(
          Duration.between(attempts.get(index - 1).startedAt(), attempts.get(index).startedAt())
                  .toNanos()
              / 1e6);
    }
    return gaps;
  }

  /**
   * The most attempts that started within any one second: a lane held back by its project's start
   * rate shows {@code rate-per-project-per-second} here (slightly more is possible, the limit is
   * approximate), a lane limited by its own cycle shows less.
   */
  private static int mostStartsInOneSecond(List<Attempt> attempts) {
    int most = 0;
    int first = 0;
    for (int last = 0; last < attempts.size(); last++) {
      Instant end = attempts.get(last).startedAt();
      while (!attempts.get(first).startedAt().isAfter(end.minusSeconds(1))) {
        first++;
      }
      most = Math.max(most, last - first + 1);
    }
    return most;
  }

  /** First attempt start minus due time, per delivery of {@code due} that has an attempt. */
  private static List<Double> firstAttemptLatencyMillis(
      List<Attempt> attempts, Map<UUID, Instant> due) {
    return attempts.stream()
        .filter(a -> a.attemptNumber() == 1 && due.containsKey(a.deliveryId()))
        .map(a -> Duration.between(due.get(a.deliveryId()), a.startedAt()).toNanos() / 1e6)
        .toList();
  }

  private static Map<String, Long> outcomes(List<Attempt> attempts) {
    return attempts.stream()
        .collect(Collectors.groupingBy(Attempt::outcome, TreeMap::new, Collectors.counting()));
  }

  /**
   * At-least-once accounting, as B4's: the receiver never saw a delivery more often than it has
   * attempts, and every delivery it saw more than once has an attempt that did not succeed.
   *
   * @return the number of deliveries the receiver saw more than once
   */
  private int assertDuplicatesExplained() {
    Map<String, Long> seen =
        receiver.requests().stream()
            .map(request -> request.firstHeader("webhook-id").orElse("<missing>"))
            .collect(Collectors.groupingBy(id -> id, Collectors.counting()));
    assertThat(seen).as("every request carries a webhook-id").doesNotContainKey("<missing>");
    Map<String, Long> attempts = new HashMap<>();
    Map<String, Long> failures = new HashMap<>();
    jdbc.query(
        """
        SELECT delivery_id::text AS delivery, count(*) AS attempts,
          count(*) FILTER (WHERE outcome <> 'SUCCEEDED') AS failures
        FROM delivery_attempts GROUP BY delivery_id
        """,
        rs -> {
          attempts.put(rs.getString("delivery"), rs.getLong("attempts"));
          failures.put(rs.getString("delivery"), rs.getLong("failures"));
        });
    int duplicates = 0;
    for (Map.Entry<String, Long> entry : seen.entrySet()) {
      assertThat(entry.getValue())
          .as("requests for %s versus its attempts", entry.getKey())
          .isLessThanOrEqualTo(attempts.getOrDefault(entry.getKey(), 0L));
      if (entry.getValue() > 1) {
        duplicates++;
        assertThat(failures.getOrDefault(entry.getKey(), 0L))
            .as("duplicate %s has an attempt that did not succeed", entry.getKey())
            .isPositive();
      }
    }
    return duplicates;
  }

  // ==================== REPORT ====================

  private static Object distribution(List<Double> samples) {
    return samples.isEmpty() ? "none" : BenchmarkSupport.distribution(samples);
  }

  private static <T> List<T> since(List<T> all, List<T> before) {
    return all.subList(before.size(), all.size());
  }

  private static BenchmarkReport report(
      String name, String description, long datasetSize, Settings settings, List<Run> runs) {
    boolean phaseA = name.contains("phase-a");
    return BenchmarkReport.named(name, description)
        .metric(
            phaseA ? "hotD04GapsOutside" : "hotAttemptsPerSecond", phaseA ? "gaps" : "attempts/s")
        .datasetSize(datasetSize)
        .configuration("engines", 1)
        .configuration("workersPerEngine", settings.workers())
        .configuration("maxConcurrentPerProject", settings.maxConcurrentPerProject())
        .configuration("ratePerProjectPerSecond", settings.ratePerProjectPerSecond())
        .configuration(
            "minClaimIntervalMs", settings.dispatcher("probe").minClaimInterval().toMillis())
        .configuration(
            "pollingIntervalMs", settings.dispatcher("probe").pollingInterval().toMillis())
        .configuration("dispatchLoop", "production dispatchRound (completion-triggered claims)")
        .configuration("retrySchedule", "production default (10 s, 1 min, 5 min, 30 min, ...)")
        .configuration("hotEndpointReply", "503, Retry-After: " + RETRY_AFTER_SECONDS + ", at once")
        .configuration("healthyEndpointReply", "204 at once")
        .configuration("healthyArrivalsPerSecond", ARRIVALS_PER_SECOND)
        .configuration("proposedTarget", PROPOSED_TARGET)
        .runs(runs, "laneCycleMs")
        .derived(
            "laneCycleDefinition",
            "start-to-start gap of consecutive a1 attempts, delivery_attempts.started_at"
                + " (database clock)")
        .derived(
            "healthyLatencyDefinition",
            "b1 attempt 1 delivery_attempts.started_at - deliveries.next_attempt_at when due")
        .finding(
            "A laptop with PostgreSQL in Docker Desktop and a loopback receiver: not staging;"
                + " staging adds network round trips, a remote TLS handshake and the commit"
                + " latency of its data disk");
  }

  private static void write(BenchmarkReport report, String name, List<Run> runs) throws Exception {
    Path file = report.write();
    log.info(
        "B4c {}: median {} ({} measured run(s)), {}",
        name,
        BenchmarkSupport.summarise(runs).median(),
        runs.stream().filter(run -> !run.warmup()).count(),
        file);
    assertThat(BenchmarkSupport.summarise(runs).measuredRuns()).isPositive();
  }
}
