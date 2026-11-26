package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Completion;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scenarios S6 and S7 of remediation step R3.5: two instances claiming from one database never
 * share a delivery or an endpoint, serve every tenant fairly under a skewed backlog (audit H-09,
 * decision D-02), and skip an endpoint whose control row another session holds.
 */
@Tag(Tags.E2E)
class TwoInstanceClaimExclusivityIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(TwoInstanceClaimExclusivityIntegrationTest.class);

  private static final int EVENTS_PER_ENDPOINT = 25;
  private static final int PER_PROJECT_BATCH = 4;
  private static final Duration RECEIVER_LATENCY = Duration.ofMillis(30);
  private static final Duration POLL_DELAY = Duration.ofMillis(10);
  private static final Duration RUN_BOUND = Duration.ofSeconds(15);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);
  private static final Duration POLL_BOUND = Duration.ofSeconds(2);

  // ==================== EXCLUSIVITY AND FAIRNESS TESTS ====================

  /**
   * 400 deliveries on 16 endpoints in four projects; P1 holds 250 of them on ten endpoints and is
   * seeded first, so its backlog is the oldest. Each instance has 32 workers, more than there are
   * endpoints, so every poll has spare capacity and the fairness rule applies to every poll; the
   * start rate is not limited, so a project is skipped only by the concurrency limit.
   */
  @Test
  void
      givenTwoInstancesAndSkewedBacklog_whenBothPollConcurrently_thenInvariantsHoldAndEveryDeliveryDeliveredExactlyOnce() {
    // Given
    Settings settings = Settings.defaults().withWorkers(32).withRatePerProjectPerSecond(100_000);
    EngineInstance first = instance("inst-a", settings);
    EngineInstance second = instance("inst-b", settings);
    Map<UUID, UUID> projectOfEndpoint = new LinkedHashMap<>();
    Map<UUID, String> labelOfProject = new LinkedHashMap<>();
    List<UUID> deliveries = new ArrayList<>();
    deliveries.addAll(seedProject("p1", 10, projectOfEndpoint, labelOfProject));
    for (String label : List.of("p2", "p3", "p4")) {
      deliveries.addAll(seedProject(label, 2, projectOfEndpoint, labelOfProject));
    }
    assertThat(deliveries).hasSize(400).doesNotHaveDuplicates();
    assertThat(projectOfEndpoint).hasSize(16);

    Duration took;
    try (InvariantSampler sampler = sampler(first, second)) {
      // When: both instances poll on their own scheduler thread until everything is delivered
      long startedAt = System.nanoTime();
      first.startPolling(POLL_DELAY);
      second.startPolling(POLL_DELAY);
      try {
        Poll.until(
            RUN_BOUND,
            PROBE_INTERVAL,
            "all 400 deliveries DELIVERED",
            () -> scenario.deliveriesWithStatus("DELIVERED") == deliveries.size());
        Poll.until(
            RUN_BOUND,
            PROBE_INTERVAL,
            "every worker call returned",
            () -> first.completions().size() + second.completions().size() == deliveries.size());
      } finally {
        first.stopPolling();
        second.stopPolling();
      }
      took = Duration.ofNanos(System.nanoTime() - startedAt);
      log.info(
          "R3.5 S6 summary: tookMs={} {} {} {}",
          took.toMillis(),
          pollSummary(first, labelOfProject),
          pollSummary(second, labelOfProject),
          sampler.summary());
    }

    // Then: exact totals
    assertThat(scenario.deliveriesWithStatus("DELIVERED")).isEqualTo(deliveries.size());
    assertThat(scenario.count("SELECT count(*) FROM delivery_attempts")).isEqualTo(400);
    assertThat(scenario.count("SELECT count(*) FROM delivery_attempts WHERE outcome='SUCCEEDED'"))
        .isEqualTo(400);
    assertThat(scenario.count("SELECT count(*) FROM deliveries WHERE attempt_count=1"))
        .isEqualTo(400);
    // Then: every delivery was claimed exactly once, by one of the two instances
    List<Claim> claims = Stream.concat(first.claims().stream(), second.claims().stream()).toList();
    List<UUID> claimed =
        claims.stream()
            .flatMap(claim -> claim.claimed().stream())
            .map(ClaimedRow::deliveryId)
            .toList();
    assertThat(claimed)
        .hasSize(400)
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(deliveries);
    assertThat(claimedRows(first)).isPositive();
    assertThat(claimedRows(second)).isPositive();
    // Then: each claim respected its free workers, the project batch and one row per endpoint
    assertThat(claims)
        .allSatisfy(claim -> {
          assertThat(claim.claimed().size()).isLessThanOrEqualTo(claim.free());
          assertThat(claim.claimed()).extracting(ClaimedRow::endpointId).doesNotHaveDuplicates();
          assertThat(
                  claim.claimed().stream()
                      .collect(Collectors.groupingBy(ClaimedRow::projectId, Collectors.counting()))
                      .values())
              .allSatisfy(count -> assertThat(count).isLessThanOrEqualTo(PER_PROJECT_BATCH));
        });
    // Then: every poll with spare workers served every project that had an idle endpoint with work
    List<Completion> completions =
        Stream.concat(first.completions().stream(), second.completions().stream()).toList();
    ClaimFairness.Evaluation fairness =
        ClaimFairness.evaluate(claims, completions, projectOfEndpoint);
    log.info(
        "R3.5 S6 fairness: polls={} pollsWithSpareWorkers={} skipsServedByOverlappingClaim={}"
            + " violations={}",
        claims.size(),
        fairness.pollsWithCapacity(),
        fairness.excusedSkips(),
        fairness.violations().size());
    assertThat(fairness.violations()).isEmpty();
    assertThat(fairness.pollsWithCapacity()).isEqualTo(claims.size());
    // Then: the receiver saw every delivery exactly once
    assertThat(receiver.requests()).hasSize(400);
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, first, second);
    assertThat(seen.keySet())
        .containsExactlyInAnyOrderElementsOf(deliveries.stream().map(UUID::toString).toList());
    assertThat(took).isLessThanOrEqualTo(RUN_BOUND);
  }

  // ==================== CONTENDED CONTROL ROW TESTS ====================

  @Test
  void givenControlRowHeldByForeignSession_whenPolling_thenEndpointSkippedThenClaimedAfterRelease()
      throws Exception {
    // Given: three endpoints with one due delivery each; a foreign session locks the first one's
    // control row
    EngineInstance instance = instance("inst-a", Settings.defaults());
    UUID tenant = scenario.project("s7");
    UUID contended = scenario.endpoint(tenant, "/s7/contended", ScriptedResponse.status(200));
    UUID second = scenario.endpoint(tenant, "/s7/second", ScriptedResponse.status(200));
    UUID third = scenario.endpoint(tenant, "/s7/third", ScriptedResponse.status(200));
    List<UUID> deliveries = scenario.fanOut(tenant, List.of(contended, second, third));
    UUID contendedDelivery = deliveries.getFirst();

    Duration whileLocked;
    Duration afterRelease;
    try (InvariantSampler sampler = sampler(instance);
        Connection foreign = foreignSession()) {
      lockControlRow(foreign, tenant, contended);

      // When
      long startedAt = System.nanoTime();
      instance.pollOnce();
      whileLocked = Duration.ofNanos(System.nanoTime() - startedAt);

      // Then: the held endpoint is skipped without waiting, the others are claimed
      assertThat(whileLocked).isLessThan(POLL_BOUND);
      assertThat(instance.claims().getLast().claimed())
          .extracting(ClaimedRow::endpointId)
          .containsExactlyInAnyOrder(second, third);
      assertThat(scenario.status(tenant, contendedDelivery)).isEqualTo("PENDING");
      scenario.awaitStatus(tenant, deliveries.get(1), "DELIVERED", POLL_BOUND);
      scenario.awaitStatus(tenant, deliveries.get(2), "DELIVERED", POLL_BOUND);

      // When: the foreign session commits and the instance polls again
      foreign.commit();
      startedAt = System.nanoTime();
      instance.pollOnce();
      afterRelease = Duration.ofNanos(System.nanoTime() - startedAt);

      // Then
      assertThat(afterRelease).isLessThan(POLL_BOUND);
      assertThat(instance.claims().getLast().claimed())
          .extracting(ClaimedRow::endpointId)
          .containsExactly(contended);
      scenario.awaitStatus(tenant, contendedDelivery, "DELIVERED", POLL_BOUND);
      log.info(
          "R3.5 S7 summary: pollWhileLockedMs={} pollAfterReleaseMs={} claims={} {}",
          whileLocked.toMillis(),
          afterRelease.toMillis(),
          instance.claims().size(),
          sampler.summary());
    }
    assertThat(scenario.count("SELECT count(*) FROM deliveries WHERE attempt_count=1"))
        .isEqualTo(3);
    assertEndOfScenarioInvariants(true, instance);
  }

  // ==================== HELPERS ====================

  /**
   * Creates a project with {@code endpointCount} endpoints answering {@code 200} after the receiver
   * latency and fans out {@value #EVENTS_PER_ENDPOINT} events to all of them.
   */
  private List<UUID> seedProject(
      String label,
      int endpointCount,
      Map<UUID, UUID> projectOfEndpoint,
      Map<UUID, String> labelOfProject) {
    UUID project = scenario.project("s6-" + label);
    labelOfProject.put(project, label);
    ScriptedResponse reply = ScriptedResponse.status(200).withHeaderDelay(RECEIVER_LATENCY);
    List<UUID> endpoints =
        IntStream.rangeClosed(1, endpointCount)
            .mapToObj(index -> scenario.endpoint(project, "/s6/" + label + "-" + index, reply))
            .toList();
    endpoints.forEach(endpoint -> projectOfEndpoint.put(endpoint, project));
    List<UUID> deliveries = new ArrayList<>();
    for (int event = 0; event < EVENTS_PER_ENDPOINT; event++) {
      deliveries.addAll(scenario.fanOut(project, endpoints));
    }
    return deliveries;
  }

  private static void lockControlRow(Connection foreign, UUID project, UUID endpoint)
      throws Exception {
    try (PreparedStatement lock =
        foreign.prepareStatement(
            """
            SELECT endpoint_id FROM endpoint_dispatch_controls
            WHERE project_id = ? AND endpoint_id = ? FOR UPDATE
            """)) {
      lock.setObject(1, project);
      lock.setObject(2, endpoint);
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).as("control row of the contended endpoint").isTrue();
      }
    }
  }

  private static int claimedRows(EngineInstance instance) {
    return instance.claims().stream().mapToInt(claim -> claim.claimed().size()).sum();
  }

  /** Per-instance poll statistics for the scenario summary. */
  private static String pollSummary(EngineInstance instance, Map<UUID, String> labelOfProject) {
    List<Claim> claims = instance.claims();
    Map<String, Integer> rowsByProject = new HashMap<>();
    Set<String> saturatedSeen = new HashSet<>();
    int maxRows = 0;
    for (Claim claim : claims) {
      maxRows = Math.max(maxRows, claim.claimed().size());
      claim
          .claimed()
          .forEach(
              row -> rowsByProject.merge(labelOfProject.get(row.projectId()), 1, Integer::sum));
      claim.saturatedProjects().forEach(project -> saturatedSeen.add(labelOfProject.get(project)));
    }
    long pollsWithRows = claims.stream().filter(claim -> !claim.claimed().isEmpty()).count();
    return instance.instanceId()
        + "[claims="
        + claims.size()
        + " claimsWithRows="
        + pollsWithRows
        + " maxRowsPerClaim="
        + maxRows
        + " rowsByProject="
        + rowsByProject
        + " saturatedProjectsSeen="
        + saturatedSeen
        + "]";
  }
}
