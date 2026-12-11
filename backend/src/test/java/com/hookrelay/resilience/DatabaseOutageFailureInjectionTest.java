package com.hookrelay.resilience;

import static com.hookrelay.resilience.ResilienceFixtures.DLQ;
import static com.hookrelay.resilience.ResilienceFixtures.QUEUE;
import static com.hookrelay.resilience.ResilienceFixtures.fanoutOutcome;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.common.metrics.HookRelayMeters;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
 * the context's {@link FanoutConsumer}; the pgjdbc socket timeout ({@code
 * DB_SOCKET_TIMEOUT_SECONDS}, the fix of defect R9.1-D1) is 3 s here instead of 60 s.
 *
 * <p>The test proves the audit's oracle ("transient: container pause/restart with backoff"):
 *
 * <ul>
 *   <li>the consumer pauses as on an infrastructure failure (the {@code Fan-out paused} line,
 *       {@code hookrelay.fanout.paused} = 1, {@code outcome=transient_failure} counted) within the
 *       socket timeout plus Hikari's connection-timeout and validation-timeout plus a 5 s margin;
 *   <li>the notification is neither rejected nor dead-lettered nor fanned out while the database
 *       hangs, for longer than those timeouts plus the fan-out transaction timeout, so every
 *       timeout that could turn the outage into a failure has fired;
 *   <li>after the database answers again, the consumer resumes by itself and the event fans out
 *       exactly once.
 * </ul>
 *
 * <p>Which exception the infrastructure-failure line names depends on where the read timed out:
 * {@code CannotCreateTransactionException} with {@code SQLSTATE 08006} while the transaction began,
 * or {@code TransactionSystemException} with {@code SQLSTATE none} when the rollback after a
 * timed-out statement failed too and replaced pgjdbc's {@code 08006}. The consumer classifies both
 * as infrastructure; the test logs the first line. The hold reads the wall clock through {@link
 * Poll}; docs/testing.md lists it as an exception.
 */
@Tag(Tags.FAILURE_INJECTION)
class DatabaseOutageFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);

  /** pgjdbc's socket timeout in this context ({@code DB_SOCKET_TIMEOUT_SECONDS}). */
  private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(3);

  /** {@code EventFanoutService} sets this transaction timeout (and the same statement timeout). */
  private static final Duration FANOUT_TRANSACTION_TIMEOUT = Duration.ofSeconds(10);

  private static final Duration MARGIN = Duration.ofSeconds(5);
  private static final String PAUSED_LINE = "Fan-out paused; retrying consumer in";
  private static final String INFRASTRUCTURE_LINE = "Fan-out infrastructure failure";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.outbox.enabled", () -> "true");
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    registry.add("hookrelay.outbox.poll-interval", () -> "3600000");
    registry.add("hookrelay.fanout.enabled", () -> "true");
    registry.add("hookrelay.fanout.rollout-reviewed", () -> "true");
    registry.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
    registry.add("DB_SOCKET_TIMEOUT_SECONDS", () -> Long.toString(SOCKET_TIMEOUT.toSeconds()));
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
  private ListAppender<ILoggingEvent> consumerLog;

  @BeforeEach
  void stopListenerEmptyQueuesAndCaptureItsLog() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.reset();
    consumerLog = new ListAppender<>();
    consumerLog.start();
    ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).addAppender(consumerLog);
  }

  @AfterEach
  void stopListenerDiscardLeftoversAndLogCapture() {
    consumer.stop();
    ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).detachAppender(consumerLog);
    consumerLog.stop();
    fixtures.reset();
  }

  /**
   * The bound on the pause: the socket timeout ends a read on a connection the pool handed out,
   * Hikari's connection-timeout and validation-timeout end the wait for a new or re-validated one,
   * plus a 5 s margin.
   */
  private Duration pauseBound() {
    return SOCKET_TIMEOUT.plusMillis(connectionTimeoutMs + validationTimeoutMs).plus(MARGIN);
  }

  /**
   * How long the outage is held: the pause bound's timeouts plus the fan-out transaction timeout of
   * 10 s ({@code EventFanoutService}, which also sets the 10 s statement timeout), plus the margin.
   * Any failure the outage can cause has been raised by then, so a reject or dead letter would
   * show.
   */
  private Duration outageHold() {
    return pauseBound().plus(FANOUT_TRANSACTION_TIMEOUT);
  }

  // ==================== DATABASE OUTAGE DURING FAN-OUT ====================

  @Test
  void
      givenPostgresPaused_whenNotificationArrives_thenConsumerPausesWithoutRejectAndFansOutOnceAfterUnpause() {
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
    double transientBefore = fanoutOutcome(meters, "transient_failure");
    double rejectedBefore = fanoutOutcome(meters, "rejected");
    double createdBefore = fanoutOutcome(meters, "created");

    long pausedAfterMillis;
    try (ContainerPause _ = ContainerPause.pause(SharedContainers.postgres())) {
      // When: the listener starts and receives the notification while PostgreSQL does not answer
      long started = System.nanoTime();
      long holdEnd = started + outageHold().toNanos();
      consumer.start();

      // Then: the consumer pauses within the socket, connection and validation timeouts plus a
      // margin, as an infrastructure failure, without rejecting the message
      AtomicBoolean pausedGaugeSeen = new AtomicBoolean();
      Poll.until(
          pauseBound(),
          Poll.DEFAULT_INTERVAL,
          "fan-out consumer paused on the database outage",
          () -> {
            if (pausedGauge() == 1.0) {
              pausedGaugeSeen.set(true);
            }
            return pausedGaugeSeen.get() && linesStartingWith(PAUSED_LINE) >= 1;
          });
      pausedAfterMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
      assertThat(fanoutOutcome(meters, "transient_failure") - transientBefore)
          .isGreaterThanOrEqualTo(1.0);
      assertThat(fanoutOutcome(meters, "rejected")).isEqualTo(rejectedBefore);
      assertThat(fanoutOutcome(meters, "created")).isEqualTo(createdBefore);
      assertThat(fixtures.ready(DLQ)).isZero();

      // Then: for the rest of the hold, past every timeout that could turn the outage into a
      // failure, nothing is rejected, dead-lettered or fanned out
      Poll.until(
          outageHold().plus(MARGIN),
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
    // Then: the consumer resumes on its own and fans the event out exactly once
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
    Poll.until(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "fan-out consumer no longer paused",
        () -> pausedGauge() == 0.0);
    LoggerFactory.getLogger(DatabaseOutageFailureInjectionTest.class)
        .info(
            "R9.1 row 5: consumer paused {} ms after start (bound {} ms, hold {} ms); first"
                + " infrastructure line: {}; dlq=0 rejections=0 deliveries=1",
            pausedAfterMillis,
            pauseBound().toMillis(),
            outageHold().toMillis(),
            firstLineStartingWith(INFRASTRUCTURE_LINE));
  }

  // ==================== HELPERS ====================

  private double pausedGauge() {
    return meters.get(HookRelayMeters.FANOUT_PAUSED).gauge().value();
  }

  private List<String> consumerLines() {
    // Logback appends under the appender's monitor (AppenderBase.doAppend is synchronized).
    synchronized (consumerLog) {
      return consumerLog.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
  }

  private long linesStartingWith(String prefix) {
    return consumerLines().stream().filter(line -> line.startsWith(prefix)).count();
  }

  private String firstLineStartingWith(String prefix) {
    return consumerLines().stream()
        .filter(line -> line.startsWith(prefix))
        .findFirst()
        .orElse("none");
  }
}
