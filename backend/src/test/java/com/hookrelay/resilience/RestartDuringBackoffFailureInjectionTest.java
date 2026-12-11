package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.application.DeliveryDispatcher;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.resilience.DeliveryScenario.Tenant;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A row 18 (remediation step R9.1): the dispatcher stops and starts again while a
 * delivery waits for its retry.
 *
 * <p>The whole engine runs ({@link AbstractDispatcherEnabledIntegrationTest}: scheduled outbox
 * publisher, RabbitMQ fan-out, dispatcher, worker and transport) against the loopback TLS receiver.
 * The retry schedule has one step of 30 minutes, so a failed first attempt stays {@code
 * RETRY_SCHEDULED}; with the dispatcher stopped through its {@code SmartLifecycle} ({@link
 * DeliveryDispatcher#stop()}, the graceful-shutdown path) the test first makes the retry due now
 * and drives a claim directly, proving the stopped dispatcher claims, ticks and sends nothing, then
 * moves {@code next_attempt_at} two seconds ahead on the database clock and starts the dispatcher
 * again. Only the wait is shortened; the dispatcher claims the retry on its own.
 */
@Tag(Tags.FAILURE_INJECTION)
class RestartDuringBackoffFailureInjectionTest extends AbstractDispatcherEnabledIntegrationTest {

  @DynamicPropertySource
  static void retrySchedule(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.delivery.retry.schedule", () -> "30m");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpoints;
  @Autowired private EndpointSubscriptionService subscriptions;
  @Autowired private EventIngestionService ingestion;
  @Autowired private DeliveryDispatcher dispatcher;
  @Autowired private MeterRegistry meters;

  private DeliveryScenario scenario;

  @BeforeEach
  void scenario() {
    receiver.clearRecordings();
    scenario = new DeliveryScenario(jdbc, endpoints, subscriptions, ingestion, mapper, receiver);
  }

  @AfterEach
  void dispatcherRunning() {
    if (!dispatcher.isRunning()) {
      dispatcher.start();
    }
  }

  /** Ticks of the dispatch loop; a running dispatcher records one per claim round. */
  private long dispatchTicks() {
    return meters
        .get(HookRelayMeters.SCHEDULER_LOOP_DURATION)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_DISPATCH)
        .timer()
        .count();
  }

  private double claimed() {
    return meters.get(HookRelayMeters.DISPATCHER_CLAIMED).counter().count();
  }

  // ==================== RESTART DURING RETRY BACKOFF ====================

  @Test
  void
      givenRetryScheduledDelivery_whenDispatcherStoppedAndRestarted_thenDeliveredOnceDueAndNotBefore() {
    // Given: a delivery whose first attempt got 503 and that waits for its retry
    Tenant tenant = scenario.tenant("r91-row18");
    String path = "/r91/row18";
    receiver
        .script(path)
        .enqueue(ScriptedResponse.status(503))
        .defaultResponse(ScriptedResponse.ok());
    scenario.register(tenant.project(), path);
    UUID event = scenario.ingest(tenant.project());
    UUID delivery = scenario.awaitStatus(tenant.project(), event, "RETRY_SCHEDULED");
    assertThat(scenario.delivery(tenant.project(), delivery))
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", "HTTP_5XX");

    // When: the dispatcher stops
    dispatcher.stop();
    assertThat(dispatcher.isRunning()).isFalse();
    // stop() does not wait for a round that already passed its running check, so wait until the
    // tick count holds still across probes spaced wider than the 100 ms polling interval
    AtomicLong lastTicks = new AtomicLong(-1);
    Poll.until(
        Duration.ofSeconds(5),
        Duration.ofMillis(250),
        "dispatch ticks stable after the stop",
        () -> {
          long now = dispatchTicks();
          return lastTicks.getAndSet(now) == now;
        });

    // Then: stopped, it does no work even for a due retry, also when a claim is driven directly
    jdbc.update(
        """
        UPDATE deliveries SET next_attempt_at = clock_timestamp()
        WHERE project_id = ? AND id = ? AND status = 'RETRY_SCHEDULED'
        """,
        tenant.project(),
        delivery);
    long ticksBefore = dispatchTicks();
    double claimedBefore = claimed();
    dispatcher.pollAndDispatch();
    assertThat(dispatchTicks()).as("dispatch ticks while stopped").isEqualTo(ticksBefore);
    assertThat(claimed()).as("deliveries claimed while stopped").isEqualTo(claimedBefore);
    assertThat(scenario.delivery(tenant.project(), delivery))
        .containsEntry("status", "RETRY_SCHEDULED")
        .containsEntry("lease_owner", null)
        .containsEntry("attempt_count", 1);
    assertThat(scenario.requests(path)).hasSize(1);

    // When: the retry is made due two seconds from now, and the dispatcher starts again
    Instant due =
        jdbc.queryForObject(
                """
                UPDATE deliveries SET next_attempt_at = clock_timestamp() + interval '2 seconds'
                WHERE project_id = ? AND id = ? AND status = 'RETRY_SCHEDULED'
                RETURNING next_attempt_at
                """,
                Timestamp.class,
                tenant.project(),
                delivery)
            .toInstant();
    assertThat(scenario.requests(path)).hasSize(1);
    dispatcher.start();

    // Then: delivered by the restarted dispatcher, with exactly one more request, not before due
    scenario.awaitStatus(tenant.project(), event, "DELIVERED");
    List<RecordedRequest> requests = scenario.requests(path);
    assertThat(requests).hasSize(2);
    assertThat(requests)
        .extracting(request -> request.firstHeader("webhook-id").orElseThrow())
        .containsOnly(delivery.toString());
    List<Map<String, Object>> attempts = scenario.attempts(tenant.project(), delivery);
    assertThat(attempts)
        .extracting(attempt -> attempt.get("outcome"))
        .containsExactly("RETRYABLE_FAILURE", "SUCCEEDED");
    Instant retried = ((Timestamp) attempts.get(1).get("started_at")).toInstant();
    assertThat(retried).isAfterOrEqualTo(due);
    assertThat(scenario.delivery(tenant.project(), delivery))
        .containsEntry("status", "DELIVERED")
        .containsEntry("attempt_count", 2);
    Poll.until(
        DeliveryScenario.DELIVERY_TIMEOUT,
        DeliveryScenario.POLL_INTERVAL,
        "lease released after the delivery",
        () -> scenario.delivery(tenant.project(), delivery).get("lease_owner") == null);
    assertThat(scenario.requests(path)).hasSize(2);
  }
}
