package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.bench.BenchmarkReport;
import com.hookrelay.bench.BenchmarkReport.Floor;
import com.hookrelay.bench.BenchmarkSupport;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.RunResult;
import com.hookrelay.bench.BenchmarkSupport.Summary;
import com.hookrelay.delivery.execution.EngineInstance.Claim;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Benchmark B4, dispatch throughput and slow-tenant isolation (remediation step R5.4; audit H-03,
 * section J P0-3). It lives next to the R3.5 execution suite because it reuses that suite's
 * package-private harness: {@link EngineInstance} (the production dispatcher, worker pool, store,
 * signer and SSRF-safe TLS transport, without Spring), {@link ExecutionScenario} (projects,
 * endpoints and fan-out through the production write paths), {@link InvariantSampler} (INV-1 to
 * INV-5, sampled every 500 ms instead of 20 ms so the sampler does not load the database it
 * measures) and {@link ClaimFairness} (claim-round fairness and the contention skips of two
 * instances).
 *
 * <p>Fleet: 10 projects with 100 endpoints each, all answered by the loopback TLS receiver (one
 * scripted path per endpoint) with {@code 200} after {@value #RECEIVER_DELAY_MILLIS} ms. Every
 * attempt opens a new TLS connection, as production does. Engines use the production dispatcher
 * defaults ({@link Settings#defaults()}: 16 workers, 4 per project, 20 starts per project per
 * second, 5 s response and 10 s total timeout) and run the production dispatch loop ({@link
 * EngineInstance#startDispatching()}: completion-triggered rounds, remediation step R5.4b, with the
 * production polling interval of 250 ms and minimum claim interval of 25 ms). With 10 projects the
 * per-project start rate caps one engine at about 10 x 20 = 200 attempt starts per second (the
 * limit is approximate: a claim can take a project's batch of 4 just below its limit), which the
 * reports record as {@code admissionCeilingPerEngine}. The receiver runs in the benchmark JVM and
 * competes with the engine for its CPU.
 *
 * <p>Latency is the spec's claim-to-attempt latency: first attempt {@code started_at} minus the
 * delivery's due time ({@code next_attempt_at} before it was claimed), both on the database clock.
 */
@Tag(Tags.BENCH)
@Timeout(value = 60, unit = TimeUnit.MINUTES)
class DispatchThroughputBenchmark extends AbstractExecutionIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(DispatchThroughputBenchmark.class);

  private static final int PROJECTS = 10;
  private static final int ENDPOINTS_PER_PROJECT = 100;
  private static final long RECEIVER_DELAY_MILLIS = 20;
  private static final Duration SLOW_RECEIVER_DELAY = Duration.ofSeconds(10);
  private static final Duration POLLING_INTERVAL =
      Settings.defaults().dispatcher("probe").pollingInterval();
  private static final Duration MIN_CLAIM_INTERVAL =
      Settings.defaults().dispatcher("probe").minClaimInterval();
  private static final Duration SAMPLER_INTERVAL = Duration.ofMillis(500);
  private static final Duration RUN_BOUND = Duration.ofMinutes(10);
  private static final Duration DRAIN_BOUND = Duration.ofSeconds(30);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(100);
  private static final double THROUGHPUT_FLOOR = 50;
  private static final double ISOLATION_FLOOR_MILLIS = 2_000;
  private static final int ISOLATION_ARRIVALS_PER_SECOND = 40;
  private static final Pattern VIOLATING_POLL = Pattern.compile("^poll of (\\S+) at (-?\\d+) left");

  // ==================== THROUGHPUT ====================

  @Test
  void
      givenThousandEndpointsAcrossTenProjects_whenDispatchingTenThousandDueDeliveries_thenThroughputFloorMetAndLatenciesRecorded()
          throws Exception {
    // Given: 1,000 endpoints answering in 20 ms and one engine on production defaults
    Fleet fleet = fleet("b4t", false);
    EngineInstance instance = instance("bench-a", Settings.defaults());

    // When: 10,000 deliveries (10 events x 1,000 endpoints) due at once; warm-up 1,000
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) ->
            dispatch(fleet, List.of(instance), warmup ? 1 : 10, Arrival.ALL_DUE_AT_ONCE));

    // Then
    Summary summary = BenchmarkSupport.summarise(runs);
    Floor floor =
        Floor.atLeast(">= 50 deliveries/s to DELIVERED", THROUGHPUT_FLOOR, summary.median());
    Path file =
        report(
                "dispatch-throughput-10k",
                "B4: 10,000 due deliveries over 1,000 endpoints of 10 projects, one engine",
                10_000,
                1,
                runs)
            .floor(floor)
            .target(
                ">= 90 % of the admission ceiling, projects x rate-per-project-per-second"
                    + " (180 deliveries/s here), on the reference environment")
            .write();
    log.info(
        "R5.4 B4 throughput: median {} deliveries/s, floor met {}, {}",
        summary.median(),
        floor.met(),
        file);
    assertThat(floor.met())
        .as("B4 floor: median %s deliveries/s, limit %s", summary.median(), THROUGHPUT_FLOOR)
        .isTrue();
  }

  // ==================== ISOLATION ====================

  @Test
  void
      givenOneEndpointSleepingTenSeconds_whenDispatching_thenOtherTenantsP99ClaimToAttemptWithinFloor()
          throws Exception {
    // Given: the same fleet, except that one endpoint of the first project answers after 10 s
    Fleet fleet = fleet("b4i", true);
    EngineInstance instance = instance("bench-iso", Settings.defaults());

    // When: 1,000 deliveries arrive open loop at 40/s (one per endpoint, round robin over the
    // projects); the slow endpoint's delivery is due first and keeps it busy for the whole run
    List<Run> runs =
        BenchmarkSupport.measure(
            (index, warmup) -> dispatch(fleet, List.of(instance), 1, Arrival.OPEN_LOOP));

    // Then: the floor is the other tenants' p99 claim-to-attempt latency
    Summary summary = BenchmarkSupport.summarise(runs);
    Floor floor =
        Floor.atMost(
            "other tenants' p99 claim-to-attempt latency <= 2 s while one endpoint sleeps 10 s",
            ISOLATION_FLOOR_MILLIS,
            summary.median());
    Path file =
        report(
                "dispatch-isolation",
                "B4 isolation: 1,000 deliveries at 40/s while one endpoint of one project sleeps"
                    + " 10 s; value = p99 of the other nine projects",
                1_000,
                1,
                runs)
            .configuration("slowEndpointDelayMs", SLOW_RECEIVER_DELAY.toMillis())
            .configuration("arrivalsPerSecond", ISOLATION_ARRIVALS_PER_SECOND)
            .floor(floor)
            .target("other tenants' p99 claim-to-attempt latency <= 1 s")
            .write();
    log.info(
        "R5.4 B4 isolation: median p99 {} ms, floor met {}, {}",
        summary.median(),
        floor.met(),
        file);
    assertThat(floor.met())
        .as(
            "B4 isolation floor: median p99 %s ms, limit %s ms",
            summary.median(), ISOLATION_FLOOR_MILLIS)
        .isTrue();
  }

  // ==================== CONTENTION ====================

  @Test
  void
      givenTwoInstancesSharingFourThousandDueDeliveries_whenDispatching_thenContentionSkipsAndThroughputRecorded()
          throws Exception {
    // Given: two engines with distinct instance ids against the same database and fleet
    Fleet fleet = fleet("b4c", false);
    EngineInstance first = instance("bench-c1", Settings.defaults());
    EngineInstance second = instance("bench-c2", Settings.defaults());

    // When: 4,000 deliveries (4 events x 1,000 endpoints) due at once; warm-up 1,000
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) ->
            dispatch(fleet, List.of(first, second), warmup ? 1 : 4, Arrival.ALL_DUE_AT_ONCE));

    // Then: informational, no floor. Every run still passes the safety checks (no engine
    // failure, no unexplained duplicate, INV-1 to INV-5); the fairness block of each run counts
    // the polls that came away with nothing because the other engine's overlapping claim held the
    // control rows of every candidate (ADR-017 contention), and what R3.5's rule makes of them.
    Summary summary = BenchmarkSupport.summarise(runs);
    Path file =
        report(
                "dispatch-two-instances",
                "B4 contention: 4,000 due deliveries, two engines in one JVM sharing PostgreSQL",
                4_000,
                2,
                runs)
            .target(">= 200 deliveries/s on the reference environment")
            .write();
    log.info("R5.4 B4 two instances: median {} deliveries/s, {}", summary.median(), file);
    assertThat(summary.measuredRuns()).isEqualTo(BenchmarkSupport.MEASURED_RUNS);
  }

  // ==================== ONE RUN ====================

  private RunResult dispatch(
      Fleet fleet, List<EngineInstance> engines, int eventsPerProject, Arrival arrival) {
    reset();
    for (int event = 0; event < eventsPerProject; event++) {
      for (UUID project : fleet.projects()) {
        scenario.fanOut(project, fleet.endpointsByProject().get(project));
      }
    }
    if (arrival == Arrival.OPEN_LOOP) {
      scheduleArrivals(fleet);
    }
    Map<UUID, Instant> dueAt = dueTimes();
    int total = dueAt.size();
    int expectedDelivered =
        fleet.slowEndpoint() == null
            ? total
            : scenario.count(
                "SELECT count(*) FROM deliveries WHERE endpoint_id <> ?", fleet.slowEndpoint());
    List<Integer> claimOffsets = engines.stream().map(engine -> engine.claims().size()).toList();
    List<Integer> completionOffsets =
        engines.stream().map(engine -> engine.completions().size()).toList();
    Map<String, Integer> pools = new LinkedHashMap<>();
    engines.forEach(engine -> pools.put(engine.instanceId(), engine.workers()));

    Instant startedAt = scenario.databaseNow();
    long startedNanos = System.nanoTime();
    try (InvariantSampler sampler = InvariantSampler.start(jdbc, pools, SAMPLER_INTERVAL)) {
      engines.forEach(EngineInstance::startDispatching);
      Poll.until(
          RUN_BOUND,
          PROBE_INTERVAL,
          expectedDelivered + " deliveries DELIVERED",
          () -> delivered(fleet) >= expectedDelivered);
      engines.forEach(EngineInstance::stopPolling);
      Poll.until(
          DRAIN_BOUND,
          PROBE_INTERVAL,
          "no attempt in flight before the next run",
          () -> scenario.deliveriesWithStatus("IN_PROGRESS") == 0);
      log.info("R5.4 B4 sampler: {}", sampler.summary());
    }
    double wallSeconds = (System.nanoTime() - startedNanos) / 1e9;

    Instant lastDelivered =
        jdbc.queryForObject(
                "SELECT max(terminal_at) FROM deliveries WHERE status = 'DELIVERED'",
                Timestamp.class)
            .toInstant();
    double seconds = Duration.between(startedAt, lastDelivered).toNanos() / 1e9;
    double deliveriesPerSecond = expectedDelivered / seconds;
    Map<UUID, Double> latency = firstAttemptLatencyMillis(dueAt);

    List<Claim> claims = new ArrayList<>();
    List<Completion> completions = new ArrayList<>();
    for (int index = 0; index < engines.size(); index++) {
      List<Claim> engineClaims = engines.get(index).claims();
      claims.addAll(engineClaims.subList(claimOffsets.get(index), engineClaims.size()));
      List<Completion> engineCompletions = engines.get(index).completions();
      completions.addAll(
          engineCompletions.subList(completionOffsets.get(index), engineCompletions.size()));
    }
    ExecutionInvariants.assertNoEngineFailures(engines);
    ExecutionInvariants.assertSendsOnWorkerThreads(
        engines.stream().flatMap(engine -> engine.recordedSendThreads().stream()).toList());
    int duplicates = assertDuplicatesExplained();

    Map<String, Object> details = new LinkedHashMap<>();
    details.put("deliveries", total);
    details.put("delivered", delivered(fleet));
    details.put("secondsToLastDelivered", BenchmarkSupport.round(seconds));
    details.put("wallSeconds", BenchmarkSupport.round(wallSeconds));
    details.put("deliveriesPerSecond", BenchmarkSupport.round(deliveriesPerSecond));
    details.put("attemptOutcomes", attemptOutcomes());
    details.put("claimToAttemptMsAll", BenchmarkSupport.distribution(latency.values()));
    details.put("claims", claims.size());
    details.put("emptyClaims", claims.stream().filter(claim -> claim.claimed().isEmpty()).count());
    details.put(
        "rowsPerClaim",
        BenchmarkSupport.distribution(
            claims.stream().map(claim -> (double) claim.claimed().size()).toList()));
    details.put(
        "claimStatementMs",
        BenchmarkSupport.distribution(
            claims.stream().map(claim -> (claim.endNanos() - claim.startNanos()) / 1e6).toList()));
    details.put("handBacks", engines.stream().mapToInt(EngineInstance::handBacks).sum());
    details.put("receiverDuplicates", duplicates);
    details.put(
        "fairness",
        arrival == Arrival.ALL_DUE_AT_ONCE
            ? fairness(claims, completions, fleet)
            : "not evaluated: arrivals are spread over the run, and ClaimFairness counts every"
                + " later claim of an endpoint as work that was already due");

    if (fleet.slowEndpoint() == null) {
      log.info("R5.4 B4 run: {}", details);
      return new RunResult(deliveriesPerSecond, List.copyOf(latency.values()), details);
    }
    UUID slowProject = fleet.projectOfEndpoint().get(fleet.slowEndpoint());
    Map<UUID, Owner> owners = owners();
    List<Double> otherTenants =
        latency.entrySet().stream()
            .filter(entry -> !slowProject.equals(owners.get(entry.getKey()).project()))
            .map(Map.Entry::getValue)
            .toList();
    List<Double> slowTenantOtherEndpoints =
        latency.entrySet().stream()
            .filter(entry -> slowProject.equals(owners.get(entry.getKey()).project()))
            .filter(entry -> !fleet.slowEndpoint().equals(owners.get(entry.getKey()).endpoint()))
            .map(Map.Entry::getValue)
            .toList();
    double otherTenantsP99 = BenchmarkSupport.nearestRank(otherTenants, 99);
    details.put("claimToAttemptMsOtherTenants", BenchmarkSupport.distribution(otherTenants));
    details.put(
        "claimToAttemptMsSlowTenantOtherEndpoints",
        BenchmarkSupport.distribution(slowTenantOtherEndpoints));
    details.put("slowEndpointAttempts", slowEndpointAttempts(fleet.slowEndpoint()));
    log.info("R5.4 B4 isolation run: {}", details);
    return new RunResult(otherTenantsP99, otherTenants, details);
  }

  /**
   * R3.5's claim-round fairness rule over every claim of the run ({@link ClaimFairness}), with the
   * flagged polls broken down: a poll that claimed nothing while another instance's claim held the
   * control rows of its candidates is the contention the R3.5 notes asked this step to measure.
   */
  private static Map<String, Object> fairness(
      List<Claim> claims, List<Completion> completions, Fleet fleet) {
    ClaimFairness.Evaluation evaluation =
        ClaimFairness.evaluate(claims, completions, fleet.projectOfEndpoint());
    Map<String, Claim> byPoll = new HashMap<>();
    claims.forEach(claim -> byPoll.put(claim.instanceId() + "@" + claim.startNanos(), claim));
    Set<String> flaggedPolls = new HashSet<>();
    for (String violation : evaluation.violations()) {
      Matcher poll = VIOLATING_POLL.matcher(violation);
      assertThat(poll.find()).as("ClaimFairness message format: %s", violation).isTrue();
      flaggedPolls.add(poll.group(1) + "@" + poll.group(2));
    }
    long flaggedEmpty =
        flaggedPolls.stream().filter(poll -> byPoll.get(poll).claimed().isEmpty()).count();
    Map<String, Object> fairness = new LinkedHashMap<>();
    fairness.put("pollsWithCapacity", evaluation.pollsWithCapacity());
    fairness.put("excusedContentionSkips", evaluation.excusedSkips());
    fairness.put("violations", evaluation.violations().size());
    fairness.put("pollsWithViolations", flaggedPolls.size());
    fairness.put("pollsWithViolationsThatClaimedNothing", flaggedEmpty);
    fairness.put(
        "firstViolation",
        evaluation.violations().isEmpty() ? "none" : evaluation.violations().getFirst());
    return fairness;
  }

  // ==================== FLEET ====================

  /**
   * 10 projects x 100 endpoints, each with its own receiver path answering {@code 200} after 20 ms;
   * with {@code slow}, the first endpoint of the first project answers after 10 s instead.
   */
  private Fleet fleet(String label, boolean slow) {
    List<UUID> projects = new ArrayList<>();
    Map<UUID, List<UUID>> endpointsByProject = new LinkedHashMap<>();
    Map<UUID, UUID> projectOfEndpoint = new HashMap<>();
    UUID slowEndpoint = null;
    ScriptedResponse fast =
        ScriptedResponse.status(200).withHeaderDelay(Duration.ofMillis(RECEIVER_DELAY_MILLIS));
    for (int p = 0; p < PROJECTS; p++) {
      UUID project = scenario.project(label + "-p" + p);
      projects.add(project);
      List<UUID> endpoints = new ArrayList<>(ENDPOINTS_PER_PROJECT);
      for (int e = 0; e < ENDPOINTS_PER_PROJECT; e++) {
        boolean isSlow = slow && p == 0 && e == 0;
        ScriptedResponse reply =
            isSlow ? ScriptedResponse.status(200).withHeaderDelay(SLOW_RECEIVER_DELAY) : fast;
        UUID endpoint = scenario.endpoint(project, "/" + label + "/p" + p + "/e" + e, reply);
        endpoints.add(endpoint);
        projectOfEndpoint.put(endpoint, project);
        if (isSlow) {
          slowEndpoint = endpoint;
        }
      }
      endpointsByProject.put(project, List.copyOf(endpoints));
    }
    return new Fleet(List.copyOf(projects), endpointsByProject, projectOfEndpoint, slowEndpoint);
  }

  /** The fleet of one benchmark; {@code slowEndpoint} is null when every endpoint is fast. */
  private record Fleet(
      List<UUID> projects,
      Map<UUID, List<UUID>> endpointsByProject,
      Map<UUID, UUID> projectOfEndpoint,
      UUID slowEndpoint) {}

  private enum Arrival {
    /** Every delivery is due when the run starts (a backlog). */
    ALL_DUE_AT_ONCE,
    /** Due times spaced 1/40 s apart from the run start, round robin over the projects. */
    OPEN_LOOP
  }

  // ==================== DATABASE ====================

  private void reset() {
    receiver.clearRecordings();
    // This test's schema holds nothing else; projects, endpoints and control rows are kept.
    jdbc.execute(
        "TRUNCATE delivery_attempts, delivery_cycles, deliveries, event_fanouts, events CASCADE");
  }

  /**
   * Spaces the due times of every delivery 1/40 s apart, starting now: the slow endpoint first,
   * then round robin over the projects, so every project's work arrives evenly over the run.
   */
  private void scheduleArrivals(Fleet fleet) {
    int updated =
        jdbc.update(
            """
            WITH ordered AS (
              SELECT d.project_id, d.id,
                row_number() OVER (
                  ORDER BY (d.endpoint_id = ?) DESC, r.in_project, d.project_id) - 1 AS position
              FROM deliveries d
              JOIN (SELECT project_id, id,
                      row_number() OVER (PARTITION BY project_id ORDER BY endpoint_id, id)
                        AS in_project
                    FROM deliveries) r ON r.project_id = d.project_id AND r.id = d.id
            )
            UPDATE deliveries d
            SET next_attempt_at = clock_timestamp() + o.position * (interval '1 second' / ?)
            FROM ordered o
            WHERE d.project_id = o.project_id AND d.id = o.id AND d.status = 'PENDING'
            """,
            fleet.slowEndpoint(),
            ISOLATION_ARRIVALS_PER_SECOND);
    assertThat(updated).isEqualTo(scenario.count("SELECT count(*) FROM deliveries"));
  }

  private Map<UUID, Instant> dueTimes() {
    Map<UUID, Instant> due = new HashMap<>();
    jdbc.query(
        "SELECT id, next_attempt_at FROM deliveries WHERE status = 'PENDING'",
        rs -> {
          due.put(rs.getObject("id", UUID.class), rs.getTimestamp("next_attempt_at").toInstant());
        });
    assertThat(due).hasSize(scenario.count("SELECT count(*) FROM deliveries"));
    return due;
  }

  private int delivered(Fleet fleet) {
    return fleet.slowEndpoint() == null
        ? scenario.deliveriesWithStatus("DELIVERED")
        : scenario.count(
            "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED' AND endpoint_id <> ?",
            fleet.slowEndpoint());
  }

  /** First attempt start minus due time, per delivery that has an attempt, in milliseconds. */
  private Map<UUID, Double> firstAttemptLatencyMillis(Map<UUID, Instant> dueAt) {
    Map<UUID, Double> latency = new HashMap<>();
    jdbc.query(
        "SELECT delivery_id, started_at FROM delivery_attempts WHERE attempt_number = 1",
        rs -> {
          UUID delivery = rs.getObject("delivery_id", UUID.class);
          Instant started = rs.getTimestamp("started_at").toInstant();
          latency.put(delivery, Duration.between(dueAt.get(delivery), started).toNanos() / 1e6);
        });
    return latency;
  }

  /** The project and endpoint of every delivery. */
  private Map<UUID, Owner> owners() {
    Map<UUID, Owner> owners = new HashMap<>();
    jdbc.query(
        "SELECT id, project_id, endpoint_id FROM deliveries",
        rs -> {
          owners.put(
              rs.getObject("id", UUID.class),
              new Owner(
                  rs.getObject("project_id", UUID.class), rs.getObject("endpoint_id", UUID.class)));
        });
    return owners;
  }

  private record Owner(UUID project, UUID endpoint) {}

  /**
   * At-least-once accounting of a run: the receiver never saw a delivery more often than the engine
   * recorded attempts for it, no delivery recorded two successes, and every delivery the receiver
   * saw more than once has an attempt that did not succeed (a retry or an unknown outcome). R3.5's
   * stricter INV-6 (duplicates are exactly the UNKNOWN attempts) assumes that nothing is retried;
   * the isolation workload retries the slow endpoint on purpose.
   *
   * @return the number of deliveries the receiver saw more than once
   */
  private int assertDuplicatesExplained() {
    Map<String, Long> seen =
        receiver.requests().stream()
            .map(request -> request.firstHeader("webhook-id").orElse("<missing>"))
            .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
    assertThat(seen).as("every request carries a webhook-id").doesNotContainKey("<missing>");
    Map<String, Long> attempts = new HashMap<>();
    Set<String> withFailedAttempt = new HashSet<>();
    jdbc.query(
        """
        SELECT delivery_id::text AS delivery, count(*) AS attempts,
          count(*) FILTER (WHERE outcome = 'SUCCEEDED') AS successes,
          count(*) FILTER (WHERE outcome <> 'SUCCEEDED') AS failures
        FROM delivery_attempts GROUP BY delivery_id
        """,
        rs -> {
          String delivery = rs.getString("delivery");
          assertThat(rs.getInt("successes")).as("successes of %s", delivery).isLessThanOrEqualTo(1);
          attempts.put(delivery, rs.getLong("attempts"));
          if (rs.getInt("failures") > 0) {
            withFailedAttempt.add(delivery);
          }
        });
    int duplicates = 0;
    for (Map.Entry<String, Long> entry : seen.entrySet()) {
      assertThat(entry.getValue())
          .as("requests for %s versus its attempts", entry.getKey())
          .isLessThanOrEqualTo(attempts.getOrDefault(entry.getKey(), 0L));
      if (entry.getValue() > 1) {
        duplicates++;
        assertThat(withFailedAttempt)
            .as("duplicate %s has an attempt that did not succeed", entry.getKey())
            .contains(entry.getKey());
      }
    }
    return duplicates;
  }

  private Map<String, Integer> attemptOutcomes() {
    Map<String, Integer> outcomes = new TreeMap<>();
    jdbc.query(
        """
        SELECT outcome || '/' || coalesce(error_code, '-') AS outcome, count(*) AS attempts
        FROM delivery_attempts GROUP BY 1
        """,
        rs -> {
          outcomes.put(rs.getString("outcome"), rs.getInt("attempts"));
        });
    return outcomes;
  }

  private Map<String, Long> slowEndpointAttempts(UUID slowEndpoint) {
    return jdbc
        .queryForList(
            """
            SELECT outcome || '/' || coalesce(error_code, '-') FROM delivery_attempts a
            JOIN deliveries d ON d.project_id = a.project_id AND d.id = a.delivery_id
            WHERE d.endpoint_id = ?
            """,
            String.class,
            slowEndpoint)
        .stream()
        .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
  }

  // ==================== REPORT ====================

  private BenchmarkReport report(
      String name, String description, int datasetSize, int engines, List<Run> runs) {
    Settings settings = Settings.defaults();
    boolean isolation = name.contains("isolation");
    return BenchmarkReport.named(name, description)
        .metric(
            isolation ? "otherTenantsClaimToAttemptP99Ms" : "deliveriesPerSecond",
            isolation ? "ms" : "deliveries/s")
        .datasetSize(datasetSize)
        .configuration("engines", engines)
        .configuration("projects", PROJECTS)
        .configuration("endpointsPerProject", ENDPOINTS_PER_PROJECT)
        .configuration("receiverDelayMs", RECEIVER_DELAY_MILLIS)
        .configuration("workersPerEngine", settings.workers())
        .configuration("maxConcurrentPerProject", settings.maxConcurrentPerProject())
        .configuration("ratePerProjectPerSecond", settings.ratePerProjectPerSecond())
        .configuration("pollingIntervalMs", POLLING_INTERVAL.toMillis())
        .configuration("minClaimIntervalMs", MIN_CLAIM_INTERVAL.toMillis())
        .configuration("dispatchLoop", "production dispatchRound (completion-triggered claims)")
        .configuration(
            "admissionCeilingPerEngine",
            PROJECTS * settings.ratePerProjectPerSecond() + " attempt starts/s (projects x rate)")
        .configuration("responseTimeoutMs", settings.responseTimeout().toMillis())
        .configuration("totalTimeoutMs", settings.totalTimeout().toMillis())
        .configuration("retrySchedule", "1 s (execution-suite RetryScheduler)")
        .configuration("invariantSamplerIntervalMs", SAMPLER_INTERVAL.toMillis())
        .configuration("warmup", isolation ? "same workload" : "1,000 deliveries")
        .runs(runs, "claimToAttemptMs")
        .derived(
            "latencyDefinition",
            "delivery_attempts.started_at (attempt 1) - deliveries.next_attempt_at when due");
  }
}
