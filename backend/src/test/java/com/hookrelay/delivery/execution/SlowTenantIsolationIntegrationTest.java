package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scenarios S1 and S9 of remediation step R3.5: one slow tenant cannot stall another (audit H-03),
 * and a saturated worker pool neither over-claims nor hands claims back (R3.1).
 *
 * <p>The slow tenant's receiver paths hold every reply until the test opens a latch, so "slow" is
 * exact rather than a duration. The invariant sampler runs throughout.
 */
@Tag(Tags.E2E)
class SlowTenantIsolationIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(SlowTenantIsolationIntegrationTest.class);

  private static final Duration FAST_TENANT_BOUND = Duration.ofSeconds(2);
  private static final Duration COMPLETION_BOUND = Duration.ofSeconds(15);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);
  private static final int PER_PROJECT_LIMIT = 4;

  // ==================== TENANT ISOLATION TESTS ====================

  @Test
  void
      givenSlowTenantHoldingFourSlots_whenFastTenantDue_thenFastTenantDeliveredWithinTwoSecondsAndNoHttpOnSchedulerThreads() {
    // Given: tenant A with eight endpoints whose replies are held, tenant B with one fast endpoint
    EngineInstance instance = instance("inst-a", Settings.defaults());
    CountDownLatch release = gate();
    UUID tenantA = scenario.project("s1-slow");
    List<UUID> slowEndpoints =
        IntStream.rangeClosed(1, 8)
            .mapToObj(index ->
                scenario.endpoint(
                    tenantA, "/s1/slow-" + index, ScriptedResponse.status(200).heldUntil(release)))
            .toList();
    UUID tenantB = scenario.project("s1-fast");
    UUID fastEndpoint = scenario.endpoint(tenantB, "/s1/fast", ScriptedResponse.status(200));
    List<UUID> slowDeliveries = scenario.fanOut(tenantA, slowEndpoints);
    UUID fastDelivery = scenario.fanOut(tenantB, List.of(fastEndpoint)).getFirst();

    try (InvariantSampler sampler = sampler(instance)) {
      // When: one poll
      long polledAt = System.nanoTime();
      instance.pollOnce();

      // Then: B is delivered within 2 s while A's four claimed attempts are held
      scenario.awaitStatus(tenantB, fastDelivery, "DELIVERED", FAST_TENANT_BOUND);
      Duration fastDeliveredAfter = Duration.ofNanos(System.nanoTime() - polledAt);
      assertThat(fastDeliveredAfter).isLessThanOrEqualTo(FAST_TENANT_BOUND);
      receiver.awaitRequests(PER_PROJECT_LIMIT + 1, FAST_TENANT_BOUND);
      int slowInFlightWhileHeld = scenario.deliveriesWithStatus(tenantA, "IN_PROGRESS");
      assertThat(slowInFlightWhileHeld).isEqualTo(PER_PROJECT_LIMIT);
      assertThat(
              scenario.count(
                  "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND outcome='STARTED'",
                  tenantA))
          .isEqualTo(PER_PROJECT_LIMIT);
      assertThat(scenario.deliveriesWithStatus(tenantA, "DELIVERED")).isZero();
      Claim firstClaim = instance.claims().getFirst();
      assertThat(firstClaim.claimed())
          .extracting(ClaimedRow::projectId)
          .containsOnly(tenantA, tenantB)
          .filteredOn(tenantA::equals)
          .hasSize(PER_PROJECT_LIMIT);

      // When: tenant A's receiver answers
      release.countDown();

      // Then: every delivery of A is delivered on its first attempt
      Poll.until(
          COMPLETION_BOUND,
          PROBE_INTERVAL,
          "all eight slow deliveries DELIVERED",
          () -> {
            instance.pollOnce();
            return scenario.deliveriesWithStatus(tenantA, "DELIVERED") == slowDeliveries.size();
          });
      log.info(
          "R3.5 S1 summary: fastDeliveredAfterMs={} slowInFlightWhileHeld={} claims={} {}",
          fastDeliveredAfter.toMillis(),
          slowInFlightWhileHeld,
          instance.claims().size(),
          sampler.summary());
    }
    assertThat(
            scenario.count(
                "SELECT count(*) FROM deliveries WHERE project_id=? AND attempt_count=1", tenantA))
        .isEqualTo(slowDeliveries.size());
    Map<String, Long> seen = assertEndOfScenarioInvariants(true, instance);
    assertThat(seen)
        .hasSize(slowDeliveries.size() + 1)
        .allSatisfy((id, count) -> assertThat(count).isOne());
  }

  // ==================== SATURATION TESTS ====================

  @Test
  void
      givenPoolOfTwoAndTenBlockedDeliveries_whenPollingRepeatedly_thenNeverMoreThanTwoInFlightAndNoWorkerSaturatedRows() {
    // Given: a pool of two workers and ten due deliveries whose replies are held
    EngineInstance instance = instance("inst-s9", Settings.defaults().withWorkers(2));
    CountDownLatch release = gate();
    UUID tenant = scenario.project("s9");
    List<UUID> endpoints =
        IntStream.rangeClosed(1, 10)
            .mapToObj(index ->
                scenario.endpoint(
                    tenant, "/s9/held-" + index, ScriptedResponse.status(200).heldUntil(release)))
            .toList();
    List<UUID> deliveries = scenario.fanOut(tenant, endpoints);

    try (InvariantSampler sampler = sampler(instance)) {
      // When: the first poll fills both workers and further polls run while both are held
      instance.pollOnce();
      receiver.awaitRequests(2, FAST_TENANT_BOUND);
      for (int poll = 0; poll < 25; poll++) {
        instance.pollOnce();
      }

      // Then: two in flight, no further claim attempted while no worker was free
      assertThat(scenario.deliveriesWithStatus(tenant, "IN_PROGRESS")).isEqualTo(2);
      assertThat(instance.activeWorkers()).isEqualTo(2);
      assertThat(instance.claims())
          .singleElement()
          .satisfies(claim -> {
            assertThat(claim.free()).isEqualTo(2);
            assertThat(claim.claimed()).hasSize(2);
          });

      // Then: the sampler has seen both held deliveries before they are released; the held phase
      // can be shorter than one sampling period, so the maximum below would otherwise be luck
      Poll.until(
          FAST_TENANT_BOUND,
          PROBE_INTERVAL,
          "sampler observing both held deliveries in flight",
          () -> sampler.maxInFlight(instance.instanceId()) >= 2);

      // When: the receiver answers
      release.countDown();

      // Then: the rest is claimed as workers free up, never beyond the pool
      Poll.until(
          COMPLETION_BOUND,
          PROBE_INTERVAL,
          "all ten deliveries DELIVERED",
          () -> {
            instance.pollOnce();
            return scenario.deliveriesWithStatus(tenant, "DELIVERED") == deliveries.size();
          });
      assertThat(sampler.maxInFlight(instance.instanceId())).isEqualTo(2);
      assertThat(sampler.maxWorkerSaturatedRows()).isZero();
      log.info(
          "R3.5 S9 summary: claims={} claimedRows={} handBacks={} {}",
          instance.claims().size(),
          instance.claims().stream().mapToInt(claim -> claim.claimed().size()).sum(),
          instance.handBacks(),
          sampler.summary());
    }
    assertThat(instance.claims())
        .allSatisfy(claim -> assertThat(claim.claimed().size()).isBetween(0, claim.free()))
        .allSatisfy(claim -> assertThat(claim.free()).isBetween(1, 2));
    assertThat(instance.claims().stream().flatMap(claim -> claim.claimed().stream()))
        .extracting(ClaimedRow::deliveryId)
        .containsExactlyInAnyOrderElementsOf(deliveries);
    assertThat(instance.handBacks()).isZero();
    assertThat(
            scenario.count(
                "SELECT count(*) FROM deliveries WHERE project_id=? AND attempt_count=1", tenant))
        .isEqualTo(deliveries.size());
    assertEndOfScenarioInvariants(true, instance);
  }
}
