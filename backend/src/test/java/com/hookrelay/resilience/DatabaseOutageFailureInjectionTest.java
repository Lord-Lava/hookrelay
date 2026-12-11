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
import org.springframework.beans.factory.annotation.Value;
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
 * dead-lettered nor lost while the database hangs, for longer than Hikari's connection and
 * validation timeouts plus the fan-out transaction timeout (so every timeout that could turn the
 * outage into a failure has fired), and the event fans out exactly once after it answers again. The
 * hold reads the wall clock through {@link Poll}; docs/testing.md lists it as an exception.
 *
 * <p>Not asserted here, because it does not hold on the integration commit (defect R9.1-D1 in
 * {@code docs/verification/FAILURE_INJECTION_EVIDENCE.md}): the plan's bound that the consumer
 * pauses within Hikari's {@code connection-timeout} plus 5 s. A listener thread that got a pooled
 * connection Hikari considered alive (used within its 500 ms bypass window) blocks in a socket read
 * without a client-side timeout until the database answers, so no failure is raised and the
 * consumer never pauses. The defect is routed to its owning step; the intended assertion is
 * recorded with the defect, and this class gains it when the fix merges.
 */
@Tag(Tags.FAILURE_INJECTION)
class DatabaseOutageFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

  /** {@code EventFanoutService} sets this transaction timeout (and the same statement timeout). */
  private static final Duration FANOUT_TRANSACTION_TIMEOUT = Duration.ofSeconds(10);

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

  @Value("${spring.datasource.hikari.connection-timeout}")
  private long connectionTimeoutMs;

  @Value("${spring.datasource.hikari.validation-timeout}")
  private long validationTimeoutMs;

  private ResilienceFixtures fixtures;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.reset();
  }

  @AfterEach
  void stopListenerAndDiscardLeftovers() {
    consumer.stop();
    fixtures.reset();
  }

  /**
   * How long the outage is held: Hikari's connection-timeout plus its validation-timeout (a new or
   * re-validated connection gives up after these), plus the fan-out transaction timeout of 10 s
   * ({@code EventFanoutService}, which also sets the 10 s statement timeout), plus a 5 s margin.
   * Any failure the outage can cause has been raised by then, so a reject or dead letter would
   * show.
   */
  private Duration outageHold() {
    return Duration.ofMillis(connectionTimeoutMs + validationTimeoutMs)
        .plus(FANOUT_TRANSACTION_TIMEOUT)
        .plus(Duration.ofSeconds(5));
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

    try (ContainerPause _ = ContainerPause.pause(SharedContainers.postgres())) {
      // When: the listener starts and takes the notification while PostgreSQL does not answer
      consumer.start();
      Poll.untilEquals(
          Duration.ofSeconds(10),
          Poll.DEFAULT_INTERVAL,
          "notification taken by the listener during the outage",
          0,
          () -> fixtures.ready(QUEUE));

      // Then: for longer than every timeout that could turn the outage into a failure (Hikari's
      // connection-timeout and validation-timeout, then the fan-out transaction's own timeout),
      // nothing is rejected, dead-lettered or fanned out
      Duration hold = outageHold();
      long holdEnd = System.nanoTime() + hold.toNanos();
      Poll.until(
          hold.plus(Duration.ofSeconds(5)),
          Duration.ofMillis(250),
          "outage held past every failure timeout",
          () -> {
            assertThat(fanoutOutcome(meters, "rejected"))
                .as("rejected fan-outs during the outage")
                .isEqualTo(rejectedBefore);
            assertThat(fanoutOutcome(meters, "created"))
                .as("created fan-outs during the outage")
                .isEqualTo(createdBefore);
            assertThat(fixtures.ready(DLQ)).as("dead-lettered notifications").isZero();
            return System.nanoTime() - holdEnd >= 0;
          });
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
