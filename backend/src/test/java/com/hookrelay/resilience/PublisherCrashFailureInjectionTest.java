package com.hookrelay.resilience;

import static com.hookrelay.resilience.ResilienceFixtures.DLQ;
import static com.hookrelay.resilience.ResilienceFixtures.EXCHANGE;
import static com.hookrelay.resilience.ResilienceFixtures.QUEUE;
import static com.hookrelay.resilience.ResilienceFixtures.ROUTING_KEY;
import static com.hookrelay.resilience.ResilienceFixtures.fanoutOutcome;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxMessage;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.outbox.OutboxStore;
import com.hookrelay.outbox.PublishFailure;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Audit Appendix A rows 1 and 2 (remediation step R9.1): an outbox publisher that crashes after its
 * claim, before or after the broker accepted the batch.
 *
 * <p>A crash is the owner never making its follow-up call: owner A claims rows through the real
 * {@link OutboxStore} (and, for row 2, publishes them with a confirmed send exactly as the
 * publisher does) and then neither marks nor releases them. Its lease is expired with the database
 * clock ({@code locked_until = now() - 1 s}), never by waiting. Owner B is the context's own {@link
 * OutboxPublisher}; in row 1 the broker is frozen while B waits for its confirms, so A's late mark
 * arrives while B holds the rows {@code IN_FLIGHT} and must be refused on the lease owner alone;
 * the queue is the real RabbitMQ queue of the context's virtual host; the fan-out listener is the
 * context's {@link FanoutConsumer}, stopped while a test inspects the queue and started to consume
 * it. Publishing runs with scheduling off, so only the test drives it.
 */
@Tag(Tags.FAILURE_INJECTION)
class PublisherCrashFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(PublisherCrashFailureInjectionTest.class);
  private static final String CRASHED_OWNER = "r91-crashed-publisher-a";
  private static final int LEASE_SECONDS = 30;
  private static final Duration CONFIRM_WAIT = Duration.ofSeconds(10);
  private static final Duration CONSUME_TIMEOUT = Duration.ofSeconds(30);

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
  @Autowired private OutboxStore outboxStore;
  @Autowired private OutboxPublisher publisher;
  @Autowired private FanoutConsumer consumer;
  @Autowired private MeterRegistry meters;

  private ResilienceFixtures fixtures;
  private ExecutorService pollThread;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    fixtures = new ResilienceFixtures(jdbc, ingestion, mapper, rabbit);
    fixtures.reset();
    pollThread = Executors.newSingleThreadExecutor();
  }

  @AfterEach
  void stopListenerAndDiscardLeftovers() {
    consumer.stop();
    BoundedShutdown.stopOrFail(pollThread, Duration.ofSeconds(10));
    fixtures.reset();
  }

  // ==================== ROW 1: CRASH BEFORE PUBLICATION ====================

  @Test
  void
      givenBatchClaimedByCrashedOwner_whenLeaseExpires_thenOtherOwnerPublishesAndStaleMarkPublishedIsFenced()
          throws Exception {
    // Given: five outbox rows claimed by owner A, which crashes before sending anything
    UUID project = fixtures.project("r91-row1");
    for (int event = 0; event < 5; event++) {
      fixtures.event(project);
    }
    List<UUID> rows = fixtures.outboxIds(project);
    List<OutboxMessage> claimed = outboxStore.claimBatch(CRASHED_OWNER, LEASE_SECONDS, 5);
    assertThat(claimed).extracting(OutboxMessage::id).containsExactlyInAnyOrderElementsOf(rows);
    assertThat(fixtures.outboxRows(project, "IN_FLIGHT")).isEqualTo(5);
    expireLeases(rows);

    // When: owner B, the context's publisher, polls (lease recovery, claim, send, confirm, mark);
    // the broker is frozen meanwhile, so B holds the rows IN_FLIGHT while it waits for its
    // confirms (5 s deadline), and A's late markPublished arrives in that window
    Boolean open = rabbit.execute(channel -> channel.isOpen());
    assertThat(open).isTrue();
    Future<Integer> poll;
    try (ContainerPause _ = ContainerPause.pause(SharedContainers.rabbitmq())) {
      poll = pollThread.submit(publisher::publishPendingMessages);
      // A's expired rows are still IN_FLIGHT under A until B's lease recovery runs, so the probe
      // waits for an owner other than A
      String ownerB =
          Poll.untilPresent(
              Duration.ofSeconds(3),
              Duration.ofMillis(10),
              "the crashed owner's rows claimed by the context's publisher",
              () -> inFlightOwner(rows).filter(owner -> !owner.equals(CRASHED_OWNER)));

      // Then: A's mark while B holds the rows is fenced on the lease owner and changes nothing
      assertThat(outboxStore.markPublished(rows, CRASHED_OWNER)).isEmpty();
      assertThat(inFlightOwner(rows)).contains(ownerB);
    }
    int published = poll.get(CONFIRM_WAIT.toMillis(), TimeUnit.MILLISECONDS);

    // Then: B still published all five once the broker answered, each exactly once, under its own
    // message-id
    assertThat(published).isEqualTo(5);
    assertThat(fixtures.outboxRows(project, "PUBLISHED")).isEqualTo(5);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM outbox_messages
                WHERE project_id = ? AND status = 'PUBLISHED' AND locked_by IS NULL
                  AND last_error IS NULL AND publish_attempts = 2
                """,
                Long.class,
                project))
        .isEqualTo(5);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "five ready messages",
        5,
        () -> fixtures.ready(QUEUE));
    List<String> messageIds = fixtures.browse(QUEUE);
    assertThat(messageIds)
        .hasSize(5)
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(rows.stream().map(UUID::toString).toList());
    Map<UUID, Timestamp> publishedAt = publishedAt(rows);

    // Then: A's late follow-up calls after B published are fenced too and change nothing
    assertThat(outboxStore.markPublished(rows, CRASHED_OWNER)).isEmpty();
    for (UUID row : rows) {
      assertThat(outboxStore.releaseForRetry(row, CRASHED_OWNER, 0, PublishFailure.SEND_FAILED))
          .isFalse();
    }
    assertThat(fixtures.outboxRows(project, "PUBLISHED")).isEqualTo(5);
    assertThat(publishedAt(rows)).isEqualTo(publishedAt);
    assertThat(fixtures.ready(QUEUE)).isEqualTo(5);
    LOG.info(
        "R9.1 row 1: rows=5 publishedByOtherOwner={} brokerCopies={} staleMarksApplied=0",
        published,
        messageIds.size());
  }

  // ==================== ROW 2: CRASH AFTER BROKER ACCEPT, BEFORE MARK ====================

  @Test
  void
      givenConfirmedMessageNeverMarked_whenLeaseExpiresAndRepublished_thenQueueHoldsTwoCopiesAndConsumerMaterializesOneDelivery()
          throws Exception {
    // Given: one event with one subscribed endpoint; owner A claims its outbox row, sends it with a
    // correlated confirm exactly as the publisher does, receives the broker's ack and crashes
    // before it marks the row published
    UUID project = fixtures.project("r91-row2");
    fixtures.subscribedEndpoint(project);
    UUID event = fixtures.event(project);
    UUID row = fixtures.outboxIds(project).getFirst();
    OutboxMessage claimed = outboxStore.claimBatch(CRASHED_OWNER, LEASE_SECONDS, 1).getFirst();
    assertThat(claimed.id()).isEqualTo(row);
    CorrelationData correlation = new CorrelationData(row.toString());
    rabbit.send(EXCHANGE, ROUTING_KEY, notification(claimed), correlation);
    CorrelationData.Confirm confirm =
        correlation.getFuture().get(CONFIRM_WAIT.toMillis(), TimeUnit.MILLISECONDS);
    assertThat(confirm.ack()).isTrue();
    assertThat(correlation.getReturned()).isNull();
    assertThat(fixtures.outboxRows(project, "IN_FLIGHT")).isEqualTo(1);
    expireLeases(List.of(row));
    double createdBefore = fanoutOutcome(meters, "created");
    double duplicateBefore = fanoutOutcome(meters, "duplicate");

    // When: owner B recovers the lease and publishes the row again
    int published = publisher.publishPendingMessages();

    // Then: the broker holds two copies of the same message
    assertThat(published).isEqualTo(1);
    assertThat(fixtures.outboxRows(project, "PUBLISHED")).isEqualTo(1);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "two ready copies",
        2,
        () -> fixtures.ready(QUEUE));
    List<String> copies = fixtures.browse(QUEUE);
    assertThat(copies).containsExactly(row.toString(), row.toString());

    // When: the fan-out listener consumes both copies
    consumer.start();
    Poll.untilEquals(
        CONSUME_TIMEOUT,
        Poll.DEFAULT_INTERVAL,
        "both copies handled by the fan-out listener",
        2.0,
        () ->
            fanoutOutcome(meters, "created")
                - createdBefore
                + fanoutOutcome(meters, "duplicate")
                - duplicateBefore);

    // Then: one fan-out, one delivery, one cycle; the second copy was counted as a duplicate
    double created = fanoutOutcome(meters, "created") - createdBefore;
    double duplicate = fanoutOutcome(meters, "duplicate") - duplicateBefore;
    assertThat(created).isEqualTo(1.0);
    assertThat(duplicate).isEqualTo(1.0);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM event_fanouts WHERE project_id = ? AND event_id = ?",
                Long.class,
                project,
                event))
        .isEqualTo(1);
    assertThat(fixtures.rows("deliveries", project)).isEqualTo(1);
    assertThat(fixtures.rows("delivery_cycles", project)).isEqualTo(1);
    assertThat(fixtures.rows("fanout_rejections", project)).isZero();
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "queue drained",
        0,
        () -> fixtures.ready(QUEUE));
    assertThat(fixtures.ready(DLQ)).isZero();
    LOG.info(
        "R9.1 row 2: brokerCopies={} duplicatesDelivered={} fanoutsCreated={} deliveries=1",
        copies.size(),
        copies.size() - 1,
        (long) created);
  }

  // ==================== HELPERS ====================

  /** The lease owner if every one of {@code rows} is {@code IN_FLIGHT} under the same owner. */
  private Optional<String> inFlightOwner(List<UUID> rows) {
    List<String> owners =
        jdbc.queryForList(
            "SELECT DISTINCT locked_by FROM outbox_messages WHERE id = ANY (?) AND status ="
                + " 'IN_FLIGHT'",
            String.class,
            new SqlArrayValue("uuid", rows.toArray()));
    long inFlight =
        jdbc.queryForObject(
            "SELECT count(*) FROM outbox_messages WHERE id = ANY (?) AND status = 'IN_FLIGHT'",
            Long.class,
            new SqlArrayValue("uuid", rows.toArray()));
    return inFlight == rows.size() && owners.size() == 1
        ? Optional.ofNullable(owners.getFirst())
        : Optional.empty();
  }

  /** Moves the leases of {@code rows} one second into the past on the database clock. */
  private void expireLeases(List<UUID> rows) {
    int expired =
        jdbc.update(
            """
            UPDATE outbox_messages SET locked_until = now() - interval '1 second'
            WHERE id = ANY (?) AND status = 'IN_FLIGHT' AND locked_by = ?
            """,
            new SqlArrayValue("uuid", rows.toArray()),
            CRASHED_OWNER);
    assertThat(expired).isEqualTo(rows.size());
  }

  private Map<UUID, Timestamp> publishedAt(List<UUID> rows) {
    Map<UUID, Timestamp> times = new TreeMap<>();
    jdbc.query(
        "SELECT id, published_at FROM outbox_messages WHERE id = ANY (?)",
        resultSet -> {
          times.put(resultSet.getObject("id", UUID.class), resultSet.getTimestamp("published_at"));
        },
        new SqlArrayValue("uuid", rows.toArray()));
    return times;
  }

  /** The message the publisher sends for {@code row} (persistent JSON, outbox ID as message-id). */
  private static Message notification(OutboxMessage row) {
    MessageProperties properties = new MessageProperties();
    properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
    properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
    properties.setMessageId(row.id().toString());
    return new Message(row.payloadJson().getBytes(StandardCharsets.UTF_8), properties);
  }
}
