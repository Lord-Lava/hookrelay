package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.execution.EngineInstance.Settings;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Scenarios S2 and S2b of remediation step R3.5: the per-attempt total deadline bounds a whole
 * attempt through the dispatcher, the worker and PostgreSQL (audit H-04), not only a bare transport
 * call.
 *
 * <p>The instance's transport has {@code total-timeout} 3 s and a per-read {@code response-timeout}
 * of 5 s, so only the total deadline can end either attempt within the 4 s bound (criterion H3:
 * {@code totalTimeout + 1 s}). This pairing is deliberately outside the production startup rule
 * {@code response-timeout <= total-timeout} ({@code DeliveryTimingInvariants}), which this suite
 * does not apply: with it, the per-read timeout could end S2b first and the deadline would not be
 * proven.
 */
@Tag(Tags.E2E)
class TotalDeadlineIntegrationTest extends AbstractExecutionIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(TotalDeadlineIntegrationTest.class);

  private static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(3);
  private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration BOUND = TOTAL_TIMEOUT.plusSeconds(1);
  private static final Duration EARLIEST = TOTAL_TIMEOUT.minusMillis(100);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);

  // ==================== TOTAL DEADLINE TESTS ====================

  @Test
  void
      givenSlowDripReceiver_whenDispatched_thenAttemptSucceededWithTotalDeadlineExceededWithinBudget() {
    // Given: 200 at once, then one body byte every 2 s; every read beats the 5 s response timeout
    EngineInstance instance =
        instance("inst-s2", Settings.defaults().withTimeouts(RESPONSE_TIMEOUT, TOTAL_TIMEOUT));
    byte[] drip = new byte[64];
    Arrays.fill(drip, (byte) 'x');
    UUID tenant = scenario.project("s2");
    UUID endpoint =
        scenario.endpoint(
            tenant, "/s2/slow-drip", ScriptedResponse.slowDrip(drip, 1, Duration.ofSeconds(2)));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();

    try (InvariantSampler sampler = sampler(instance)) {
      // When
      long polledAt = System.nanoTime();
      instance.pollOnce();

      // Then: the receiver's 200 stands, the deadline is recorded, and the worker is free again
      scenario.awaitStatus(tenant, delivery, "DELIVERED", BOUND);
      Duration deliveredAfter = Duration.ofNanos(System.nanoTime() - polledAt);
      Poll.until(BOUND, PROBE_INTERVAL, "worker free", () -> instance.activeWorkers() == 0);
      Duration workerFreeAfter = Duration.ofNanos(System.nanoTime() - polledAt);
      assertThat(deliveredAfter).isBetween(EARLIEST, BOUND);
      assertThat(workerFreeAfter).isLessThanOrEqualTo(BOUND);
      assertThat(scenario.deliveriesWithStatus("IN_PROGRESS")).isZero();
      log.info(
          "R3.5 S2 summary: deliveredAfterMs={} workerFreeAfterMs={} {}",
          deliveredAfter.toMillis(),
          workerFreeAfter.toMillis(),
          sampler.summary());
    }
    assertThat(scenario.attempts(tenant, delivery))
        .containsExactly("SUCCEEDED/TOTAL_DEADLINE_EXCEEDED");
    Map<String, Object> attempt = onlyAttempt(tenant, delivery);
    assertThat(attempt.get("http_status")).isEqualTo(200);
    assertThat(((Number) attempt.get("duration_ms")).longValue()).isBetween(0L, BOUND.toMillis());
    assertThat(receiver.requests()).hasSize(1);
    assertEndOfScenarioInvariants(true, instance);
  }

  @Test
  void givenReceiverNeverSendsStatus_whenDispatched_thenRetryScheduledWithTotalDeadlineExceeded() {
    // Given: TCP and TLS succeed, the request is read, and no status line follows for 5 minutes
    EngineInstance instance =
        instance("inst-s2b", Settings.defaults().withTimeouts(RESPONSE_TIMEOUT, TOTAL_TIMEOUT));
    UUID tenant = scenario.project("s2b");
    UUID endpoint =
        scenario.endpoint(
            tenant,
            "/s2b/never-responds",
            ScriptedResponse.status(200).withHeaderDelay(Duration.ofMinutes(5)));
    UUID delivery = scenario.fanOut(tenant, List.of(endpoint)).getFirst();

    try (InvariantSampler sampler = sampler(instance)) {
      // When
      long polledAt = System.nanoTime();
      instance.pollOnce();

      // Then: a retryable deadline failure, rescheduled, within the bound
      scenario.awaitStatus(tenant, delivery, "RETRY_SCHEDULED", BOUND);
      Duration rescheduledAfter = Duration.ofNanos(System.nanoTime() - polledAt);
      Poll.until(BOUND, PROBE_INTERVAL, "worker free", () -> instance.activeWorkers() == 0);
      Duration workerFreeAfter = Duration.ofNanos(System.nanoTime() - polledAt);
      assertThat(rescheduledAfter).isBetween(EARLIEST, BOUND);
      assertThat(workerFreeAfter)
          .as("worker released within the budget, measured from the poll")
          .isLessThanOrEqualTo(BOUND);
      log.info(
          "R3.5 S2b summary: rescheduledAfterMs={} workerFreeAfterMs={} {}",
          rescheduledAfter.toMillis(),
          workerFreeAfter.toMillis(),
          sampler.summary());
    }
    assertThat(scenario.attempts(tenant, delivery))
        .containsExactly("RETRYABLE_FAILURE/TOTAL_DEADLINE_EXCEEDED");
    Map<String, Object> attempt = onlyAttempt(tenant, delivery);
    assertThat(attempt.get("http_status")).isNull();
    assertThat(((Number) attempt.get("duration_ms")).longValue())
        .isBetween(EARLIEST.toMillis(), BOUND.toMillis());
    assertThat(scenario.lastErrorCode(tenant, delivery)).isEqualTo("TOTAL_DEADLINE_EXCEEDED");
    assertThat(receiver.requests()).hasSize(1);
    assertEndOfScenarioInvariants(true, instance);
  }

  private Map<String, Object> onlyAttempt(UUID tenant, UUID delivery) {
    return jdbc.queryForMap(
        "SELECT http_status, duration_ms FROM delivery_attempts WHERE project_id=? AND delivery_id=?",
        tenant,
        delivery);
  }
}
