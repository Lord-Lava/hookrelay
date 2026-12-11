package com.hookrelay.resilience;

import static com.hookrelay.resilience.ResilienceFixtures.DLQ;
import static com.hookrelay.resilience.ResilienceFixtures.QUEUE;
import static com.hookrelay.resilience.ResilienceFixtures.fanoutOutcome;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A row 5 (remediation step R9.1): the database stops answering while the fan-out
 * consumer receives a notification.
 *
 * <p>The outage is the shared PostgreSQL container frozen with {@code docker pause} ({@link
 * ContainerPause}): the port proxy still accepts TCP, but the server never answers, so a statement
 * on an open connection waits and a new connection never completes its start-up. The consumer is
 * the context's {@link FanoutConsumer}. The test proves the safety half of the audit's oracle
 * ("transient: container pause/restart with backoff"): the notification is neither rejected nor
 * dead-lettered nor lost while the database hangs, and the event fans out exactly once after it
 * answers again.
 *
 * <p>Not asserted here, because it does not hold on the integration commit (defect R9.1-D1 in
 * {@code docs/verification/FAILURE_INJECTION_EVIDENCE.md}): the plan's bound that the consumer
 * pauses within Hikari's {@code connection-timeout} plus 5 s. A listener thread that got a pooled
 * connection Hikari considered alive (used within its 500 ms bypass window) blocks in a socket read
 * without a client-side timeout until the database answers, so no failure is raised and the
 * consumer never pauses. The defect is routed to its owning step; this class gains the bound when
 * the fix merges.
 */
@Tag(Tags.FAILURE_INJECTION)
class DatabaseOutageFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.outbox.enabled", () -> "true");
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    registry.add("hookrelay.outbox.poll-interval", () -> "3600000");
    registry.add("hookrelay.fanout.enabled", () -> "true");
    registry.add("hookrelay.fanout.rollout-reviewed", () -> "true");
    registry.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private EventIngestionService ingestion;
  @Autowired private ObjectMapper mapper;
  @Autowired private RabbitTemplate rabbit;
  @Autowired private OutboxPublisher publisher;
  @Autowired private FanoutConsumer consumer;
  @Autowired private MeterRegistry meters;

  private ResilienceFixtures fixtures;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.resetBroker();
  }

  @AfterEach
  void stopListener() {
    consumer.stop();
  }

  // ==================== DATABASE OUTAGE DURING FAN-OUT ====================

  @Test
  void
      givenPostgresPaused_whenNotificationArrives_thenNothingRejectedOrLostAndFannedOutOnceAfterUnpause() {
    // Given: a published notification of an event with one recipient, waiting in the queue
    UUID project = fixtures.project("r91-row5");
    fixtures.subscribedEndpoint(project);
    UUID event = fixtures.event(project);
    assertThat(publisher.publishPendingMessages()).isEqualTo(1);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "notification queued",
        1,
        () -> fixtures.ready(QUEUE));
    double rejectedBefore = fanoutOutcome(meters, "rejected");
    double createdBefore = fanoutOutcome(meters, "created");

    try (ContainerPause outage = ContainerPause.pause(SharedContainers.postgres())) {
      // When: the listener starts and takes the notification while PostgreSQL does not answer
      consumer.start();
      Poll.untilEquals(
          Duration.ofSeconds(10),
          Poll.DEFAULT_INTERVAL,
          "notification taken by the listener during the outage",
          0,
          () -> fixtures.ready(QUEUE));

      // Then: during the outage nothing is rejected, dead-lettered or fanned out
      assertThat(fanoutOutcome(meters, "rejected")).isEqualTo(rejectedBefore);
      assertThat(fanoutOutcome(meters, "created")).isEqualTo(createdBefore);
      assertThat(fixtures.ready(DLQ)).isZero();
    }

    // When: PostgreSQL answers again
    // Then: the consumer carries on by itself and fans the event out exactly once
    Poll.until(
        RECOVERY_TIMEOUT,
        Duration.ofMillis(200),
        "delivery row created after the database outage",
        () -> fixtures.rows("deliveries", project) == 1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM event_fanouts WHERE project_id = ? AND event_id = ?",
                Long.class,
                project,
                event))
        .isEqualTo(1);
    assertThat(fixtures.rows("fanout_rejections", project)).isZero();
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "queue drained",
        0,
        () -> fixtures.ready(QUEUE));
    assertThat(fixtures.ready(DLQ)).isZero();
    assertThat(fanoutOutcome(meters, "created") - createdBefore).isEqualTo(1.0);
    assertThat(fanoutOutcome(meters, "rejected")).isEqualTo(rejectedBefore);
  }
}
