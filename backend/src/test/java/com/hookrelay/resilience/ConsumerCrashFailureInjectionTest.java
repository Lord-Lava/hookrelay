package com.hookrelay.resilience;

import static com.hookrelay.resilience.ResilienceFixtures.DLQ;
import static com.hookrelay.resilience.ResilienceFixtures.QUEUE;
import static com.hookrelay.resilience.ResilienceFixtures.fanoutOutcome;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.BrokerConnections;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A row 4 (remediation step R9.1): the fan-out listener loses its broker connection
 * after its fan-out transaction committed and before its acknowledgement reached the broker.
 *
 * <p>The listener is the context's own {@link FanoutConsumer} on its container thread. To place the
 * crash exactly between commit and acknowledgement, the test holds the listener's fan-out
 * transaction open at a {@link FanoutGate}: a test-only trigger on {@code event_fanouts} (created
 * in this context's own database and dropped after each test) takes a shared advisory lock that a
 * second session holds exclusively. The trigger function runs with {@code lock_timeout} disabled,
 * so the wait is bounded by the fan-out's 10 s statement and transaction timeouts rather than its 2
 * s {@code lock_timeout}; detecting the wait and closing connections through the management API fit
 * well inside that. While the transaction waits, the broker closes the listener's connection
 * ({@link BrokerConnections}, as a broker restart or network failure would), which requeues the
 * unacknowledged message at once; then the lock is released. The listener's transaction commits and
 * its {@code basic.ack} meets a closed channel. The container reconnects by itself and receives the
 * redelivery, which must be recognised as a duplicate (it never reaches the trigger) and
 * acknowledged.
 *
 * <p>The same crash is what a planned broker stop does to a listener in mid-message (game day
 * R9.2-D9, failure-injection finding O1): the failed acknowledgement is an expected condition that
 * recovers by itself, so the listener logs it at WARN with its reason and counts it, never at
 * ERROR.
 */
@Tag(Tags.FAILURE_INJECTION)
class ConsumerCrashFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

  /** Advisory-lock key of the fan-out gate; advisory locks are scoped to the context's database. */
  private static final long GATE_KEY = 91_004L;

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
  @Autowired private DataSource dataSource;
  @Autowired private EventIngestionService ingestion;
  @Autowired private ObjectMapper mapper;
  @Autowired private RabbitTemplate rabbit;
  @Autowired private ConnectionFactory connectionFactory;
  @Autowired private OutboxPublisher publisher;
  @Autowired private FanoutConsumer consumer;
  @Autowired private MeterRegistry meters;

  private final Logger consumerLogger = (Logger) LoggerFactory.getLogger(FanoutConsumer.class);
  private ListAppender<ILoggingEvent> consumerLogs;
  private ResilienceFixtures fixtures;
  private FanoutGate gate;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.reset();
    gate = new FanoutGate(jdbc, dataSource, GATE_KEY);
    gate.install();
    consumerLogs = new ListAppender<>();
    consumerLogs.start();
    consumerLogger.addAppender(consumerLogs);
  }

  @AfterEach
  void stopListenerAndDiscardLeftovers() {
    consumerLogger.detachAppender(consumerLogs);
    consumer.stop();
    gate.remove();
    fixtures.reset();
  }

  // ==================== CRASH BETWEEN COMMIT AND ACKNOWLEDGEMENT ====================

  @Test
  void
      givenListenerConnectionLostAfterCommitBeforeAck_whenListenerRecovers_thenRedeliveryIsCountedDuplicateAndNoDeliveryIsLost()
          throws SQLException {
    // Given: a published notification of an event with one recipient
    UUID project = fixtures.project("r91-row4");
    double createdBefore = fanoutOutcome(meters, "created");
    double duplicateBefore = fanoutOutcome(meters, "duplicate");
    double rejectedBefore = fanoutOutcome(meters, "rejected");

    // When: the broker closes the listener's connection between its commit and its ack
    int closedConnections = crashBetweenCommitAndAcknowledgement(project);

    // When: the container reconnects on its own and receives the redelivered message
    Poll.until(
        RECOVERY_TIMEOUT,
        Duration.ofMillis(100),
        "redelivered notification handled as a duplicate",
        () -> fanoutOutcome(meters, "duplicate") - duplicateBefore >= 1);

    // Then: the redelivery was a duplicate, acknowledged; one fan-out, one delivery, nothing lost
    // or rejected
    assertThat(fanoutOutcome(meters, "duplicate") - duplicateBefore).isEqualTo(1.0);
    assertThat(fanoutOutcome(meters, "rejected")).isEqualTo(rejectedBefore);
    assertThat(fixtures.rows("event_fanouts", project)).isEqualTo(1);
    assertThat(fixtures.rows("deliveries", project)).isEqualTo(1);
    assertThat(fixtures.rows("delivery_cycles", project)).isEqualTo(1);
    assertThat(fixtures.rows("fanout_rejections", project)).isZero();
    consumer.stop();
    assertThat(fixtures.ready(QUEUE)).isZero();
    assertThat(fixtures.ready(DLQ)).isZero();
    LoggerFactory.getLogger(ConsumerCrashFailureInjectionTest.class)
        .info(
            "R9.1 row 4: connectionsClosed={} createdCounted={} duplicates={} fanouts=1"
                + " deliveries=1",
            closedConnections,
            (long) (fanoutOutcome(meters, "created") - createdBefore),
            (long) (fanoutOutcome(meters, "duplicate") - duplicateBefore));
  }

  @Test
  void
      givenListenerConnectionLostAfterCommitBeforeAck_whenAcknowledgementFails_thenListenerWarnsWithReasonCountsItAndLogsNoError()
          throws SQLException {
    // Given: a published notification of an event with one recipient
    UUID project = fixtures.project("r92-d9");
    double acknowledgementFailuresBefore = fanoutOutcome(meters, "acknowledgement_failure");
    double duplicateBefore = fanoutOutcome(meters, "duplicate");

    // When: the broker closes the listener's connection between its commit and its ack (what a
    // planned broker stop does to a listener in mid-message), and the listener recovers
    crashBetweenCommitAndAcknowledgement(project);
    Poll.until(
        RECOVERY_TIMEOUT,
        Duration.ofMillis(100),
        "redelivered notification handled as a duplicate",
        () -> fanoutOutcome(meters, "duplicate") - duplicateBefore >= 1);
    consumer.stop();

    // Then: the failed acknowledgement is counted and logged once at WARN with its bounded reason,
    // and the listener logged no ERROR for this expected, self-recovering condition
    assertThat(fanoutOutcome(meters, "acknowledgement_failure") - acknowledgementFailuresBefore)
        .isEqualTo(1.0);
    assertThat(lines(Level.ERROR)).isEmpty();
    assertThat(lines(Level.WARN))
        .filteredOn(line -> line.startsWith("Fan-out could not settle a message with the broker"))
        .singleElement()
        .satisfies(line ->
            assertThat(line)
                .contains("closed")
                .contains("left unacknowledged for redelivery")
                .doesNotContain("reply-text", "CONNECTION_FORCED"));
    assertThat(fixtures.rows("deliveries", project)).isEqualTo(1);
    assertThat(fixtures.rows("fanout_rejections", project)).isZero();
  }

  /**
   * Places the crash between the listener's commit and its acknowledgement (see the class comment)
   * and returns the number of connections the broker closed; on return the committed fan-out is
   * there once.
   */
  private int crashBetweenCommitAndAcknowledgement(UUID project) throws SQLException {
    fixtures.subscribedEndpoint(project);
    fixtures.event(project);
    assertThat(publisher.publishPendingMessages()).isEqualTo(1);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "notification queued",
        1,
        () -> fixtures.ready(QUEUE));
    // The connection that delivers the message is the one the publisher just opened; the
    // management API lists it only after the broker's next statistics emission
    Poll.until(
        Duration.ofSeconds(15),
        Duration.ofMillis(200),
        "the context's broker connection listed by the management API",
        () -> BrokerConnections.listed(connectionFactory.getVirtualHost()) >= 1);

    int closedConnections;
    try (Connection blocking = gate.close()) {
      // When: the listener takes the notification and waits at the gate inside its fan-out
      // transaction; the broker closes the listener's connection meanwhile
      consumer.start();
      Poll.until(
          Duration.ofSeconds(5),
          Duration.ofMillis(10),
          "listener's fan-out transaction waiting at the gate",
          () -> gate.waiting() >= 1);
      closedConnections = BrokerConnections.closeAll(connectionFactory.getVirtualHost());
      // and the lock is released: the transaction commits, its acknowledgement cannot be sent
      blocking.commit();
    }

    // Then: the committed fan-out is there once
    Poll.until(
        Duration.ofSeconds(10),
        Duration.ofMillis(50),
        "fan-out committed by the listener whose connection was closed",
        () -> fixtures.rows("event_fanouts", project) == 1);
    assertThat(closedConnections).isGreaterThanOrEqualTo(1);
    return closedConnections;
  }

  private List<String> lines(Level level) {
    return consumerLogs.list.stream()
        .filter(line -> line.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }
}
