package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Completion;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The production dispatch loop of remediation step R5.4b against PostgreSQL and the loopback TLS
 * receiver: completion-triggered claims (finding F2) and over-selected claim candidates (finding
 * F3), with the R3.5 safety checks (per-endpoint exclusion, bounded in-flight work, one started
 * attempt per delivery, attempt accounting, exactly-once receipt without failures) and R3.5's
 * {@link ClaimFairness} rule, which must hold for two engines at 10 projects x 100 endpoints.
 *
 * <p>Engines run {@link EngineInstance#startDispatching()}: the dispatcher's {@code dispatchRound}
 * on its scheduler thread with the production fixed delay, exactly as {@code @Scheduled} runs it.
 */
@Tag(Tags.E2E)
class CompletionTriggeredDispatchIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(CompletionTriggeredDispatchIntegrationTest.class);

  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);

  // ==================== COMPLETION TRIGGER TESTS ====================

  /**
   * Ten deliveries of one endpoint can only run one after the other (one attempt in flight per
   * endpoint, ADR-017), so each needs a claim of its own once the previous attempt has finished.
   * With a polling interval of 2 s, a dispatcher that claims only on its polling cadence needs at
   * least 9 x 2 s = 18 s; the completion trigger claims each next head as soon as the previous
   * attempt has finished, at the earliest {@code min-claim-interval} (25 ms) after the previous
   * claim.
   */
  @Test
  void
      givenTenDeliveriesOfOneEndpoint_whenDispatchingOnTheProductionLoop_thenEachNextDeliveryClaimedWhenThePreviousFinishes() {
    // Given: one endpoint answering at once, ten due deliveries, a 2 s polling interval
    Duration pollingInterval = Duration.ofSeconds(2);
    EngineInstance instance =
        instance("trigger-a", Settings.defaults().withPollingInterval(pollingInterval));
    UUID tenant = scenario.project("trigger");
    UUID endpoint = scenario.endpoint(tenant, "/trigger/serial", ScriptedResponse.status(200));
    List<UUID> deliveries = new ArrayList<>();
    for (int event = 0; event < 10; event++) {
      deliveries.addAll(scenario.fanOut(tenant, List.of(endpoint)));
    }

    Duration took;
    try (InvariantSampler sampler = sampler(instance)) {
      // When
      long startedAt = System.nanoTime();
      instance.startDispatching();
      try {
        Poll.until(
            Duration.ofSeconds(60),
            PROBE_INTERVAL,
            "all ten deliveries DELIVERED",
            () -> scenario.deliveriesWithStatus("DELIVERED") == deliveries.size());
      } finally {
        instance.stopPolling();
      }
      took = Duration.ofNanos(System.nanoTime() - startedAt);
      log.info(
          "R5.4b completion trigger: tenSerialDeliveriesMs={} claims={} {}",
          took.toMillis(),
          instance.claims().size(),
          sampler.summary());
    }

    // Then: far below the 18 s the polling cadence alone needs, each delivered exactly once
    assertThat(took).isLessThan(pollingInterval.multipliedBy(3));
    assertThat(scenario.count("SELECT count(*) FROM delivery_attempts")).isEqualTo(10);
    assertThat(receiver.requests()).hasSize(10);
    assertThat(instance.claims())
        .allSatisfy(claim -> assertThat(claim.claimed().size()).isLessThanOrEqualTo(claim.free()));
    assertEndOfScenarioInvariants(true, instance);
  }

  // ==================== CLAIM CONTENTION TESTS ====================

  /**
   * Two engines on the production loop share 2,000 deliveries of 10 projects x 100 endpoints, all
   * due at once, with the production admission defaults (16 workers, 4 per project, 20 starts per
   * project per second). Before finding F3 was fixed both engines ranked the same oldest
   * candidates, so about half of the claims came back empty and R3.5's fairness rule flagged every
   * one of them (capacity left, projects with idle endpoints and due work unserved). Every delivery
   * must still be claimed and delivered exactly once, without a fairness violation.
   */
  @Test
  void
      givenTwoEnginesAndTenProjectsOfHundredEndpoints_whenDispatchingOnTheProductionLoop_thenExactlyOnceAndClaimFairnessHolds() {
    // Given
    EngineInstance first = instance("fair-a", Settings.defaults());
    EngineInstance second = instance("fair-b", Settings.defaults());
    ScriptedResponse reply = ScriptedResponse.status(200).withHeaderDelay(Duration.ofMillis(20));
    Map<UUID, UUID> projectOfEndpoint = new HashMap<>();
    List<UUID> deliveries = new ArrayList<>();
    for (int p = 0; p < 10; p++) {
      UUID project = scenario.project("fair-p" + p);
      List<UUID> endpoints = new ArrayList<>();
      for (int e = 0; e < 100; e++) {
        UUID endpoint = scenario.endpoint(project, "/fair/p" + p + "/e" + e, reply);
        endpoints.add(endpoint);
        projectOfEndpoint.put(endpoint, project);
      }
      for (int event = 0; event < 2; event++) {
        deliveries.addAll(scenario.fanOut(project, endpoints));
      }
    }
    assertThat(deliveries).hasSize(2_000).doesNotHaveDuplicates();

    try (InvariantSampler sampler = sampler(first, second)) {
      // When: both engines start together, so their rounds begin in phase
      first.startDispatching();
      second.startDispatching();
      try {
        Poll.until(
            Duration.ofMinutes(3),
            PROBE_INTERVAL,
            "all 2,000 deliveries DELIVERED",
            () -> scenario.deliveriesWithStatus("DELIVERED") == deliveries.size());
        Poll.until(
            Duration.ofSeconds(30),
            PROBE_INTERVAL,
            "every worker call returned",
            () -> first.completions().size() + second.completions().size() == deliveries.size());
      } finally {
        first.stopPolling();
        second.stopPolling();
      }
      log.info("R5.4b two engines sampler: {}", sampler.summary());
    }

    // Then: every delivery claimed exactly once, by one of the two engines, and attempted once
    List<Claim> claims = Stream.concat(first.claims().stream(), second.claims().stream()).toList();
    List<UUID> claimed =
        claims.stream()
            .flatMap(claim -> claim.claimed().stream())
            .map(ClaimedRow::deliveryId)
            .toList();
    assertThat(claimed).hasSize(2_000).containsExactlyInAnyOrderElementsOf(deliveries);
    assertThat(scenario.count("SELECT count(*) FROM delivery_attempts")).isEqualTo(2_000);
    assertThat(first.claims().stream().mapToInt(claim -> claim.claimed().size()).sum())
        .isPositive();
    assertThat(second.claims().stream().mapToInt(claim -> claim.claimed().size()).sum())
        .isPositive();
    // Then: each claim stayed within its free workers, the project batch and one row per endpoint
    assertThat(claims)
        .allSatisfy(claim -> {
          assertThat(claim.claimed().size()).isLessThanOrEqualTo(claim.free());
          assertThat(claim.claimed()).extracting(ClaimedRow::endpointId).doesNotHaveDuplicates();
          assertThat(
                  claim.claimed().stream()
                      .collect(Collectors.groupingBy(ClaimedRow::projectId, Collectors.counting()))
                      .values())
              .allSatisfy(count -> assertThat(count).isLessThanOrEqualTo(4L));
        });
    // Then: R3.5's claim fairness rule holds at this scale
    List<Completion> completions =
        Stream.concat(first.completions().stream(), second.completions().stream()).toList();
    ClaimFairness.Evaluation fairness =
        ClaimFairness.evaluate(claims, completions, projectOfEndpoint);
    long emptyWithCapacity =
        claims.stream().filter(claim -> claim.claimed().isEmpty() && claim.free() > 0).count();
    log.info(
        "R5.4b two engines fairness: claims={} emptyClaimsWithFreeWorkers={}"
            + " pollsWithSpareWorkers={} skipsServedByOverlappingClaim={} violations={}",
        claims.size(),
        emptyWithCapacity,
        fairness.pollsWithCapacity(),
        fairness.excusedSkips(),
        fairness.violations().size());
    assertThat(fairness.violations()).isEmpty();
    // Then: the receiver saw every delivery exactly once
    assertThat(receiver.requests()).hasSize(2_000);
    assertEndOfScenarioInvariants(true, first, second);
  }
}
