package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.dockerjava.api.DockerClient;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The outbox publisher against real PostgreSQL and the real RabbitMQ broker (ADR-021, remediation
 * step R5.1a): batch publication with correlated confirms, every failure reason the broker can
 * produce (return, nack, refused connection), their log lines, and the store primitives the
 * publisher relies on. Scheduling is off; each test drives the publisher directly.
 */
class OutboxIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String QUEUE = "hookrelay.events.ingested.v1";
  private static final String EXCHANGE = "hookrelay.events";
  private static final String ROUTING_KEY = "events.ingested";
  private static final String QUEUE_POLICY = "hookrelay-events";

  @DynamicPropertySource
  static void configureProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.rabbitmq.publisher-confirm-type", () -> "correlated");
    registry.add("spring.rabbitmq.publisher-returns", () -> "true");
    registry.add("spring.rabbitmq.template.mandatory", () -> "true");
    registry.add("hookrelay.outbox.enabled", () -> "true");
    // Disable scheduled execution; tests invoke publishPendingMessages() deterministically
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    registry.add("hookrelay.outbox.poll-interval", () -> "3600000");
    // A generous confirm deadline for slow hosts; it must stay 5 s below the 30 s lease.
    registry.add("hookrelay.outbox.confirm-timeout-seconds", () -> "10");
  }

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private RabbitTemplate rabbitTemplate;
  @Autowired private ConnectionFactory connectionFactory;
  @Autowired private OutboxPublisher outboxPublisher;
  @Autowired private OutboxStore outboxStore;
  @Autowired private OutboxProperties outboxProperties;

  private UUID projectId;
  private final String lockOwner = "test-lock-owner";
  private ListAppender<ILoggingEvent> publisherLogs;
  private Level previousPublisherLevel;

  @BeforeEach
  void seedDatabase() {
    UUID organizationId = UUID.fromString("aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa");
    projectId = UUID.fromString("bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb");

    jdbcTemplate.update(
        "INSERT INTO organizations (id, name, created_at) VALUES (?, ?, ?)",
        organizationId,
        "Outbox Test Org",
        Timestamp.from(Instant.now()));

    jdbcTemplate.update(
        "INSERT INTO projects (id, organization_id, name, environment, created_at) VALUES (?, ?, ?, ?, ?)",
        projectId,
        organizationId,
        "Outbox Test Project",
        "development",
        Timestamp.from(Instant.now()));

    publisherLogs = new ListAppender<>();
    publisherLogs.start();
    Logger publisherLogger = (Logger) LoggerFactory.getLogger(OutboxPublisher.class);
    previousPublisherLevel = publisherLogger.getLevel();
    // Rows held back from WARN (finding F5) are logged at DEBUG; the tests read both levels.
    publisherLogger.setLevel(Level.DEBUG);
    publisherLogger.addAppender(publisherLogs);
  }

  @AfterEach
  void cleanupDatabase() {
    Logger publisherLogger = (Logger) LoggerFactory.getLogger(OutboxPublisher.class);
    publisherLogger.detachAppender(publisherLogs);
    publisherLogger.setLevel(previousPublisherLevel);
    publisherLogs.stop();

    jdbcTemplate.update("DELETE FROM delivery_attempts");
    jdbcTemplate.update("DELETE FROM deliveries");
    jdbcTemplate.update("DELETE FROM outbox_messages");
    jdbcTemplate.update("DELETE FROM events");
    jdbcTemplate.update("DELETE FROM endpoint_subscriptions");
    jdbcTemplate.update("DELETE FROM endpoint_audit_events");
    jdbcTemplate.update("DELETE FROM endpoints");
    jdbcTemplate.update("DELETE FROM api_keys");
    jdbcTemplate.update("DELETE FROM projects");
    jdbcTemplate.update("DELETE FROM organizations");

    // Purge RabbitMQ queues so messages don't leak between tests
    rabbitTemplate.execute(channel -> {
      channel.queuePurge(QUEUE);
      return null;
    });
  }

  // ==================== PUBLISH TESTS ====================

  @Test
  void givenPendingRow_whenPublishPendingMessages_thenMessageQueuedWithOutboxIdAsMessageId() {
    // Given
    UUID aggregateId = UUID.randomUUID();
    String payload = "{\"eventId\":\"" + aggregateId + "\",\"eventType\":\"test.event\"}";
    UUID outboxId = insertOutboxMessage(aggregateId, payload);

    // When
    int published = outboxPublisher.publishPendingMessages();

    // Then: the stored payload is on the queue as a persistent JSON message
    assertThat(published).isEqualTo(1);
    Message received = rabbitTemplate.receive(QUEUE, 15000);
    assertThat(received).isNotNull();
    assertThat(new String(received.getBody(), StandardCharsets.UTF_8))
        .contains(aggregateId.toString());
    assertThat(received.getMessageProperties().getMessageId()).isEqualTo(outboxId.toString());
    assertThat(received.getMessageProperties().getContentType()).isEqualTo("application/json");
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            "SELECT status, last_error FROM outbox_messages WHERE id = ?", outboxId);
    assertThat(row).containsEntry("status", "PUBLISHED").containsEntry("last_error", null);
  }

  @Test
  void givenPendingRow_whenPublishConfirmed_thenRowPublishedWithTimestampAndNoError() {
    // Given
    UUID aggregateId = UUID.randomUUID();
    UUID outboxId = insertOutboxMessage(aggregateId, "{\"eventId\":\"" + aggregateId + "\"}");

    // When
    outboxPublisher.publishPendingMessages();

    // Then
    rabbitTemplate.receive(QUEUE, 15000);
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            "SELECT status, published_at, last_error, locked_by, locked_until FROM outbox_messages WHERE id = ?",
            outboxId);
    assertThat(row).containsEntry("status", "PUBLISHED").containsEntry("last_error", null);
    assertThat(row.get("published_at")).isNotNull();
    assertThat(row).containsEntry("locked_by", null).containsEntry("locked_until", null);
  }

  @Test
  void
      givenTwoHundredPendingRows_whenPublishPendingMessages_thenAllPublishedInOnePollAndQueueDepthIsTwoHundred() {
    // Given: 200 due rows, eight full batches of 25
    Set<UUID> outboxIds = new HashSet<>(insertDueRows(200, "{\"seed\":\"two-hundred\"}"));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(rabbitTemplate, outboxProperties, registry, ROUTING_KEY);

    // When: one poll
    int published = publisher.publishPendingMessages();

    // Then: every row is published, in eight batches (within max-batches-per-poll)
    assertThat(published).isEqualTo(200);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED' AND published_at IS NOT NULL",
                Integer.class))
        .isEqualTo(200);
    assertThat(registry.get(OutboxPublisher.BATCH_METRIC).timer().count())
        .isEqualTo(8)
        .isLessThanOrEqualTo(outboxProperties.maxBatchesPerPoll());
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(200.0);
    RabbitAdmin admin = new RabbitAdmin(connectionFactory);
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(200));
    // Then: the queue holds exactly one message per outbox row, identified by the outbox id
    Set<String> messageIds = new HashSet<>();
    for (int index = 0; index < 200; index++) {
      Message message = rabbitTemplate.receive(QUEUE, 5000);
      assertThat(message).isNotNull();
      messageIds.add(message.getMessageProperties().getMessageId());
    }
    assertThat(messageIds)
        .containsExactlyInAnyOrderElementsOf(outboxIds.stream().map(UUID::toString).toList());
  }

  // ==================== METRICS TESTS (R6.1) ====================

  /**
   * The catalogue's publish outcomes (ADR-022): a confirmed row increments {@code
   * hookrelay.outbox.published}, every row that is not published increments {@code
   * hookrelay.outbox.publish_failures{reason}}; the scheduled round records the {@code outbox}
   * loop's duration and last success.
   */
  @Test
  void givenRoutableMessage_whenPublished_thenPublishCounterConfirmedIncrements() {
    // Given: one due row and a publisher whose scheduled entry point runs
    insertDueRows(1, "{\"seed\":\"confirmed\"}");
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(rabbitTemplate, scheduled(), registry, ROUTING_KEY);
    long before = Instant.now().getEpochSecond();

    // When
    publisher.scheduledPublish();

    // Then: confirmed once, no failure of any reason, one successful outbox loop
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(1.0);
    for (PublishFailure failure : PublishFailure.values()) {
      assertThat(failures(registry, failure.code())).as(failure.code()).isZero();
    }
    assertThat(loopDuration(registry).count()).isEqualTo(1);
    assertThat(loopFailures(registry)).isZero();
    assertThat(loopLastSuccess(registry)).isGreaterThanOrEqualTo(before);
  }

  @Test
  void givenUnroutableRoutingKey_whenPublished_thenPublishCounterReturnedIncrements() {
    // Given: a routing key no queue is bound to (the template publishes mandatory)
    insertDueRows(1, "{\"seed\":\"returned\"}");
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    String unbound = "events.unbound." + UUID.randomUUID();
    OutboxPublisher publisher = publisher(rabbitTemplate, scheduled(), registry, unbound);

    // When
    publisher.scheduledPublish();

    // Then: the return is counted under its reason; a returned row is not a loop failure
    assertThat(failures(registry, "unroutable_return")).isEqualTo(1.0);
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isZero();
    assertThat(loopDuration(registry).count()).isEqualTo(1);
    assertThat(loopFailures(registry)).isZero();
  }

  // ==================== FAILURE CLASSIFICATION TESTS ====================

  @Test
  void givenUnroutableRoutingKey_whenPublishBatch_thenEveryRowReleasedWithUnroutableReturnReason() {
    // Given: a routing key no queue is bound to, and payloads with a recognizable marker
    String marker = "payload-marker-" + UUID.randomUUID();
    List<UUID> rows = insertDueRows(3, "{\"marker\":\"" + marker + "\"}");
    String unbound = "events.unbound." + UUID.randomUUID();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(rabbitTemplate, outboxProperties, registry, unbound);
    OffsetDateTime beforePoll = databaseNow();

    // When
    int published = publisher.publishPendingMessages();

    // Then: every row is back to PENDING with a later retry time and the bounded reason
    assertThat(published).isZero();
    assertReleased(rows, "unroutable_return", beforePoll);
    assertThat(failures(registry, "unroutable_return")).isEqualTo(3.0);
    // Then: one line per row with the broker's reply, never the payload; the first at WARN, the
    // others of the same reason at DEBUG (finding F5)
    assertThat(warnings()).hasSize(1);
    assertThat(failureLines())
        .hasSize(3)
        .allSatisfy(line ->
            assertThat(line)
                .contains("reason=unroutable_return")
                .contains("cause=basic.return")
                .contains("replyCode=312")
                .contains("replyText=NO_ROUTE")
                .contains("routingKey=" + unbound));
    assertThat(String.join("\n", allLogLines())).doesNotContain(marker);
    assertThat(String.join("\n", allLogLines())).doesNotContain("publisher_IllegalStateException");
  }

  @Test
  void
      givenQueueRejectingPublishes_whenPublishBatch_thenRejectedRowsReleasedWithNegativeConfirmReason() {
    // Given: a queue that holds one message and nacks further publishes (reject-publish); durable
    // because RabbitMQ 4 refuses transient non-exclusive queues
    String routingKey = "outbox.reject." + UUID.randomUUID();
    Queue rejecting =
        QueueBuilder.durable("outbox.reject." + UUID.randomUUID())
            .maxLength(1)
            .overflow(QueueBuilder.Overflow.rejectPublish)
            .build();
    RabbitAdmin admin = new RabbitAdmin(connectionFactory);
    admin.declareQueue(rejecting);
    Binding binding =
        BindingBuilder.bind(rejecting).to(new TopicExchange(EXCHANGE)).with(routingKey);
    admin.declareBinding(binding);
    String marker = "payload-marker-" + UUID.randomUUID();
    List<UUID> rows = insertDueRows(3, "{\"marker\":\"" + marker + "\"}");
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(rabbitTemplate, outboxProperties, registry, routingKey);

    try {
      // When
      OffsetDateTime beforePoll = databaseNow();
      int published = publisher.publishPendingMessages();

      // Then: the broker accepted one message and nacked the two others
      assertThat(published).isEqualTo(1);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED'", Integer.class))
          .isEqualTo(1);
      List<UUID> nacked =
          jdbcTemplate.queryForList(
              "SELECT id FROM outbox_messages WHERE status = 'PENDING' AND last_error = 'negative_confirm'",
              UUID.class);
      assertThat(nacked).hasSize(2);
      assertReleased(nacked, "negative_confirm", beforePoll);
      assertThat(rows).containsAll(nacked);
      assertThat(failures(registry, "negative_confirm")).isEqualTo(2.0);
      assertThat(warnings()).hasSize(1);
      assertThat(failureLines())
          .hasSize(2)
          .allSatisfy(line ->
              assertThat(line)
                  .contains("reason=negative_confirm")
                  .contains("cause=basic.nack")
                  .contains("brokerReason="));
      assertThat(String.join("\n", allLogLines())).doesNotContain(marker);
    } finally {
      admin.removeBinding(binding);
      admin.deleteQueue(rejecting.getName());
    }
  }

  @Test
  void
      givenBrokerConnectionRefused_whenPublishPendingMessages_thenRowsReleasedWithSendFailedAndNoSecondBatchClaimed()
          throws IOException {
    // Given: 60 due rows and a broker address that refuses connections
    List<UUID> rows = insertDueRows(60, "{\"seed\":\"refused\"}");
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    CachingConnectionFactory refused = new CachingConnectionFactory("127.0.0.1", closedPort);
    refused.setConnectionTimeout(1000);
    refused.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
    refused.setPublisherReturns(true);
    RabbitTemplate unreachable = new RabbitTemplate(refused);
    unreachable.setMandatory(true);
    OutboxProperties properties =
        new OutboxProperties(true, false, null, 25, 20, null, 30, 5, 60, null);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(unreachable, properties, registry, ROUTING_KEY);

    try {
      // When
      OffsetDateTime beforePoll = databaseNow();
      long started = System.nanoTime();
      int published = publisher.publishPendingMessages();
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      // Then: the poll returns within connection timeout + confirm timeout + 2 s
      assertThat(published).isZero();
      assertThat(elapsed).isLessThan(Duration.ofSeconds(1 + 5 + 2));
      // Then: exactly one batch (the 25 earliest due rows) was claimed and released, due again at
      // once: none of its rows reached the broker (R9.2-GD2-DRAIN)
      assertReleasedAtOnce(rows.subList(0, 25), "send_failed", beforePoll);
      assertThat(
              jdbcTemplate.queryForObject(
                  """
                  SELECT count(*) FROM outbox_messages
                  WHERE status = 'PENDING' AND publish_attempts = 0 AND last_error IS NULL
                    AND id = ANY (?)
                  """,
                  Integer.class,
                  new SqlArrayValue("uuid", rows.subList(25, 60).toArray())))
          .isEqualTo(35);
      assertThat(failures(registry, "send_failed")).isEqualTo(25.0);
      assertThat(warnings()).singleElement().asString().endsWith("sameReasonNotLoggedAtWarn=0");
      assertThat(failureLines())
          .hasSize(25)
          .allSatisfy(line ->
              assertThat(line)
                  .contains("reason=send_failed")
                  .contains("cause=org.springframework.amqp.AmqpConnectException")
                  .contains("java.net.ConnectException"));
      LoggerFactory.getLogger(OutboxIntegrationTest.class)
          .info("R5.1a refused-broker poll returned in {} ms", elapsed.toMillis());
    } finally {
      refused.destroy();
    }
  }

  // ==================== ADAPTIVE ROUND TESTS ====================

  /**
   * Finding F1 (remediation step R5.4b): one scheduled round drains a backlog of several polls
   * without the poll-interval pause between them, so the drain rate is no longer capped at {@code
   * batch-size x max-batches-per-poll} rows per {@code poll-interval}.
   */
  @Test
  void
      givenBacklogOfThreePolls_whenOneScheduledRound_thenEveryRowPublishedWithoutWaitingForThePollInterval() {
    // Given: 1,200 due rows; the production defaults (25 x 20 = 500 rows per poll); a frozen
    // round clock, so no poll counts as slow however loaded the host is (the slow-poll stop is
    // covered by OutboxPublisherTest, which advances the clock explicitly)
    Set<UUID> outboxIds = new HashSet<>(insertDueRows(1_200, "{\"seed\":\"round\"}"));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    long frozenNanos = System.nanoTime();
    OutboxPublisher publisher =
        publisher(
            rabbitTemplate, OutboxProperties.defaults(), registry, ROUTING_KEY, () -> frozenNanos);

    // When: what the scheduler runs once, before it rests poll-interval
    publisher.scheduledPublish();

    // Then: the three polls of one round published every row once, in 48 batches of 25
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED'", Integer.class))
        .isEqualTo(1_200);
    assertThat(registry.get(OutboxPublisher.BATCH_METRIC).timer().count()).isEqualTo(48);
    assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(1_200.0);
    RabbitAdmin admin = new RabbitAdmin(connectionFactory);
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(1_200));
    assertThat(outboxIds).hasSize(1_200);
  }

  // ==================== BROKER OUTAGE TESTS ====================

  /**
   * Findings F4 and F5 (remediation step R5.4b) against a real broker outage: the shared RabbitMQ
   * container is paused (frozen, its port still accepts TCP but the broker never answers) while a
   * publisher with its own connection factory polls. Every row of the batch fails and is released
   * with its backoff, which pushes {@code available_at} forward; the age gauge must still report
   * how long the oldest row has waited since it was created, and the 25 failures must log one WARN
   * line, not 25, while every one is counted. After the broker resumes, the backlog drains and the
   * age falls back to zero. The container is always resumed, also after a failed assertion.
   */
  @Test
  void
      givenBrokerPaused_whenBacklogFailsToPublish_thenAgeGrowsFromCreationOneWarnLineAndDrainedAfterResume()
          throws Exception {
    // Given: 25 rows (one batch) created ten minutes ago and due since then
    List<UUID> rows = insertDueRows(25, "{\"seed\":\"outage\"}");
    jdbcTemplate.update(
        "UPDATE outbox_messages SET created_at = now() - interval '10 minutes',"
            + " available_at = now() - interval '10 minutes'");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    CachingConnectionFactory outageFactory = outageFactory(broker);
    RabbitTemplate template = new RabbitTemplate(outageFactory);
    template.setMandatory(true);
    OutboxProperties properties =
        new OutboxProperties(true, false, null, 25, 20, null, 30, 1, 60, null);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(template, properties, registry, ROUTING_KEY);
    DockerClient docker = DockerClientFactory.instance().client();

    double ageDuringOutage;
    // Destroy the factory whichever phase fails; resume the broker before that
    try {
      OffsetDateTime beforePoll = databaseNow();
      docker.pauseContainerCmd(broker.getContainerId()).exec();
      try {
        // When: one poll during the outage, then a backlog sample
        int published = publisher.publishPendingMessages();
        publisher.sampleBacklog();
        ageDuringOutage =
            registry.get(OutboxPublisher.OLDEST_UNPUBLISHED_AGE_METRIC).gauge().value();

        // Then: nothing was published, every row is due again at once (none reached the broker,
        // R9.2-GD2-DRAIN), the age is measured from creation, not from available_at
        assertThat(published).isZero();
        assertReleasedAtOnce(rows, "send_failed", beforePoll);
        assertThat(ageDuringOutage).isGreaterThanOrEqualTo(600.0);
        assertThat(gaugeValue(registry, OutboxPublisher.BACKLOG_METRIC, "PENDING")).isEqualTo(25.0);
        // Then: every failure counted, one WARN line for the 25, the others at DEBUG
        assertThat(failures(registry, "send_failed")).isEqualTo(25.0);
        assertThat(warnings())
            .singleElement()
            .asString()
            .contains("reason=send_failed")
            .endsWith("sameReasonNotLoggedAtWarn=0");
        assertThat(failureLines()).hasSize(25);
      } finally {
        docker.unpauseContainerCmd(broker.getContainerId()).exec();
      }

      // When: the broker is back; the publisher polls until it reaches the broker again
      await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(250))
          .ignoreExceptions()
          .untilAsserted(() -> {
            publisher.publishPendingMessages();
            assertThat(
                    jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM outbox_messages WHERE status <> 'PUBLISHED'",
                        Integer.class))
                .isZero();
          });
      publisher.sampleBacklog();

      // Then: drained, and the age is back to zero; still one WARN line in total
      assertThat(registry.get(OutboxPublisher.OLDEST_UNPUBLISHED_AGE_METRIC).gauge().value())
          .isZero();
      assertThat(gaugeValue(registry, OutboxPublisher.BACKLOG_METRIC, "PENDING")).isZero();
      assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(25.0);
      assertThat(warnings()).hasSize(1);
      LoggerFactory.getLogger(OutboxIntegrationTest.class)
          .info("R5.4b broker-outage age during outage {} s", ageDuringOutage);
    } finally {
      outageFactory.destroy();
    }
  }

  /**
   * R9.2-GD2-DRAIN (staging game day 2, 2026-12-14): during a long broker outage at an ingest rate
   * below one batch per poll, every poll tries every due row, so the rows' {@code publish_attempts}
   * reach the backoff cap. Each failed poll used to release its rows {@code
   * max-publish-backoff-seconds} (60 s) ahead, so the rows tried in the last minute before the
   * broker accepted connections again stayed unpublished for up to 60 s after it did. Rows that
   * never reached the broker are now due again at once, and the first poll after the broker is
   * reachable publishes every one of them.
   */
  @Test
  void givenRowsAtBackoffCapDuringOutage_whenBrokerBecomesReachable_thenOnePollPublishesEveryRow()
      throws Exception {
    // Given: ten rows of an outage long enough that their next failure reaches the 60 s cap
    insertDueRows(10, "{\"seed\":\"drain\"}");
    jdbcTemplate.update("UPDATE outbox_messages SET publish_attempts = 6");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    CachingConnectionFactory outageFactory = outageFactory(broker);
    RabbitTemplate template = new RabbitTemplate(outageFactory);
    template.setMandatory(true);
    OutboxProperties properties =
        new OutboxProperties(true, false, null, 25, 20, null, 30, 5, 60, null);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(template, properties, registry, ROUTING_KEY);
    DockerClient docker = DockerClientFactory.instance().client();

    try {
      docker.pauseContainerCmd(broker.getContainerId()).exec();
      try {
        // When: three polls during the outage; five new rows arrive before each of the last two
        // (ingest below the 25 rows one failed poll tries)
        for (int poll = 0; poll < 3; poll++) {
          if (poll > 0) {
            insertDueRows(5, "{\"seed\":\"drain-ingest\"}");
          }
          assertThat(publisher.publishPendingMessages()).isZero();
        }

        // Then: every due row was tried at every poll (the ten seeded rows three times, the first
        // five new rows twice, the last five once), all failed as send_failed, and none is held
        // back into the future
        assertThat(
                jdbcTemplate.queryForList(
                    """
                    SELECT publish_attempts || ':' || count(*) FROM outbox_messages
                    WHERE status = 'PENDING' AND last_error = 'send_failed'
                    GROUP BY publish_attempts ORDER BY publish_attempts
                    """,
                    String.class))
            .containsExactly("1:5", "2:5", "9:10");
        assertThat(
                jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM outbox_messages WHERE available_at > now()",
                    Integer.class))
            .isZero();
      } finally {
        docker.unpauseContainerCmd(broker.getContainerId()).exec();
      }

      // When: the broker accepts connections again, and the publisher polls once
      await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(250))
          .ignoreExceptions()
          .until(() -> template.execute(channel -> channel.isOpen()));
      int published = publisher.publishPendingMessages();

      // Then: that one poll published every row
      assertThat(published).isEqualTo(20);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM outbox_messages WHERE status <> 'PUBLISHED'",
                  Integer.class))
          .isZero();
      assertThat(registry.get(OutboxPublisher.PUBLISHED_METRIC).counter().count()).isEqualTo(20.0);
    } finally {
      outageFactory.destroy();
    }
  }

  /**
   * R9.2-GD2-DRAIN: rows released at once do not turn an outage into a hot loop. A round whose poll
   * failed to send ends after that poll's one batch, whatever {@code max-immediate-polls} allows,
   * so the scheduler's {@code poll-interval} still separates two tries of the broker.
   */
  @Test
  void givenBrokerConnectionRefused_whenScheduledRound_thenOneBatchTriedAndItsRowsDueAgainAtOnce()
      throws IOException {
    // Given: 60 due rows, a broker address that refuses connections, up to four immediate polls
    List<UUID> rows = insertDueRows(60, "{\"seed\":\"refused-round\"}");
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    CachingConnectionFactory refused = new CachingConnectionFactory("127.0.0.1", closedPort);
    refused.setConnectionTimeout(1000);
    refused.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
    RabbitTemplate unreachable = new RabbitTemplate(refused);
    OutboxProperties properties =
        new OutboxProperties(true, true, null, 25, 20, 4, 30, 5, 60, null);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher = publisher(unreachable, properties, registry, ROUTING_KEY);

    try {
      // When: one scheduled round
      OffsetDateTime beforeRound = databaseNow();
      publisher.scheduledPublish();

      // Then: one batch was tried and is due again at once; the other 35 rows were not claimed
      assertReleasedAtOnce(rows.subList(0, 25), "send_failed", beforeRound);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM outbox_messages WHERE publish_attempts = 0", Integer.class))
          .isEqualTo(35);
      assertThat(failures(registry, "send_failed")).isEqualTo(25.0);
    } finally {
      refused.destroy();
    }
  }

  // ==================== STORE TESTS ====================

  @Test
  void givenClaimedRow_whenReleaseForRetry_thenPendingWithReasonAndDelayedAvailability() {
    // Given
    UUID aggregateId = UUID.randomUUID();
    UUID outboxId = insertOutboxMessage(aggregateId, "{\"eventId\":\"" + aggregateId + "\"}");
    assertThat(outboxStore.claimBatch(lockOwner, 30, 1))
        .extracting(OutboxMessage::id)
        .containsExactly(outboxId);

    // When
    OffsetDateTime beforeRelease = databaseNow();
    boolean foreignRelease =
        outboxStore.releaseForRetry(outboxId, "another-owner", 60, PublishFailure.CONFIRM_TIMEOUT);
    boolean released =
        outboxStore.releaseForRetry(outboxId, lockOwner, 60, PublishFailure.NEGATIVE_CONFIRM);

    // Then: only the lease owner can release; the row waits for its retry with the reason
    assertThat(foreignRelease).isFalse();
    assertThat(released).isTrue();
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            """
            SELECT status, last_error, locked_by,
              available_at >= ?::timestamptz + interval '60 seconds'
                AND available_at <= now() + interval '60 seconds' AS delayed
            FROM outbox_messages WHERE id = ?
            """,
            beforeRelease,
            outboxId);
    assertThat(row)
        .containsEntry("status", "PENDING")
        .containsEntry("last_error", "negative_confirm")
        .containsEntry("locked_by", null)
        .containsEntry("delayed", true);
  }

  @Test
  void givenRowLeasedByAnotherOwner_whenClaimBatch_thenNextRowClaimed() {
    // Given
    UUID aggregateId1 = UUID.randomUUID();
    UUID aggregateId2 = UUID.randomUUID();
    UUID outboxId1 = insertOutboxMessage(aggregateId1, "{\"eventId\":\"" + aggregateId1 + "\"}");
    UUID outboxId2 = insertOutboxMessage(aggregateId2, "{\"eventId\":\"" + aggregateId2 + "\"}");
    jdbcTemplate.update(
        "UPDATE outbox_messages SET available_at = now() - interval '1 minute' WHERE id = ?",
        outboxId1);

    // When: owner A claims one row, then owner B claims one row
    List<OutboxMessage> claimedByA = outboxStore.claimBatch("lock-owner-a", 30, 1);
    List<OutboxMessage> claimedByB = outboxStore.claimBatch("lock-owner-b", 30, 1);

    // Then: B skips the row A holds and takes the next one
    assertThat(claimedByA).extracting(OutboxMessage::id).containsExactly(outboxId1);
    assertThat(claimedByB).extracting(OutboxMessage::id).containsExactly(outboxId2);
  }

  @Test
  void
      givenExpiredInFlightLease_whenRecoverExpiredLeases_thenRowPendingWithLeaseExpiredReasonAndClaimable() {
    // Given: a row leased by a publisher that crashed; its lease expired a second ago
    UUID aggregateId = UUID.randomUUID();
    UUID outboxId = insertOutboxMessage(aggregateId, "{\"eventId\":\"" + aggregateId + "\"}");
    assertThat(outboxStore.claimBatch("crashed-owner", 30, 1)).hasSize(1);
    jdbcTemplate.update(
        "UPDATE outbox_messages SET locked_until = now() - interval '1 second' WHERE id = ?",
        outboxId);

    // When
    int recovered = outboxStore.recoverExpiredLeases(25);

    // Then: the row is PENDING again with the recovery reason
    assertThat(recovered).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, locked_by, locked_until, last_error FROM outbox_messages WHERE id = ?",
                outboxId))
        .containsEntry("status", "PENDING")
        .containsEntry("locked_by", null)
        .containsEntry("locked_until", null)
        .containsEntry("last_error", "lease_expired");
    // Then: it is claimable at once, for its second attempt
    List<OutboxMessage> reclaimed = outboxStore.claimBatch(lockOwner, 30, 25);
    assertThat(reclaimed).extracting(OutboxMessage::id).containsExactly(outboxId);
    assertThat(reclaimed.getFirst().publishAttempts()).isEqualTo(2);
  }

  // ==================== QUEUE BOUND TESTS ====================

  /**
   * Audit M-15 and remediation step R5.2: the production queue is bounded by a RabbitMQ policy (the
   * {@code hookrelay-events} policy of {@code config/rabbitmq/definitions.json}, here with {@code
   * max-length} 1), never by queue arguments. With {@code overflow=reject-publish} the broker nacks
   * the publishes it cannot hold, and the outbox keeps those rows PENDING with {@code
   * negative_confirm} until the queue has room again.
   */
  @Test
  void
      givenMaxLengthOneRejectPublishPolicy_whenPublishingThreeOutboxRows_thenOneIsPublishedAndTwoStayPendingWithNegativeConfirm() {
    String vhost = connectionFactory.getVirtualHost();
    RabbitAdmin admin = new RabbitAdmin(connectionFactory);

    // Given: without a policy the queue is unbounded, so the same three rows are all accepted
    List<UUID> unbounded = insertDueRows(3, "{\"seed\":\"unbounded\"}");
    assertThat(outboxPublisher.publishPendingMessages()).isEqualTo(3);
    assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(3);
    jdbcTemplate.update(
        "DELETE FROM outbox_messages WHERE id = ANY (?)",
        new SqlArrayValue("uuid", unbounded.toArray()));
    admin.purgeQueue(QUEUE);

    // Given: the policy bounds the queue to one message and rejects further publishes
    SharedContainers.setQueuePolicy(
        vhost,
        QUEUE_POLICY,
        "^hookrelay\\.events\\.ingested\\.v1$",
        "{\"max-length\":1,\"overflow\":\"reject-publish\"}");
    try {
      awaitQueuePolicy(vhost, QUEUE_POLICY);
      List<UUID> rows = insertDueRows(3, "{\"seed\":\"bounded\"}");

      // When
      OffsetDateTime beforePoll = databaseNow();
      int published = outboxPublisher.publishPendingMessages();

      // Then: the broker took the first row and nacked the two others, which wait in PostgreSQL
      assertThat(published).isEqualTo(1);
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT id FROM outbox_messages WHERE status = 'PUBLISHED'", UUID.class))
          .containsExactly(rows.getFirst());
      assertReleased(rows.subList(1, 3), "negative_confirm", beforePoll);
      assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(1);

      // When: the policy is cleared, the next polls publish the two rows after their backoff
      SharedContainers.clearPolicy(vhost, QUEUE_POLICY);
      awaitQueuePolicy(vhost, "");
      await()
          .atMost(Duration.ofSeconds(20))
          .pollInterval(Duration.ofMillis(250))
          .untilAsserted(() -> {
            outboxPublisher.publishPendingMessages();
            assertThat(
                    jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM outbox_messages WHERE status = 'PUBLISHED'",
                        Integer.class))
                .isEqualTo(3);
          });

      // Then
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM outbox_messages WHERE status <> 'PUBLISHED'",
                  Integer.class))
          .isZero();
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(3));
    } finally {
      clearPolicyIfPresent(vhost);
    }
  }

  // ==================== BROKER TESTS ====================

  @Test
  void givenBrokerConnection_whenSentDirectly_thenReceivedUnchanged() {
    // Given: RabbitMQ connectivity independent of the OutboxPublisher
    String testPayload = "{\"test\":\"direct-publish\"}";

    // When
    rabbitTemplate.convertAndSend(
        EXCHANGE, ROUTING_KEY, testPayload.getBytes(StandardCharsets.UTF_8));

    // Then
    Message received = rabbitTemplate.receive(QUEUE, 15000);
    assertThat(received).isNotNull();
    assertThat(new String(received.getBody(), StandardCharsets.UTF_8)).isEqualTo(testPayload);
  }

  // ==================== HELPERS ====================

  private OutboxPublisher publisher(
      RabbitTemplate template,
      OutboxProperties properties,
      SimpleMeterRegistry registry,
      String routingKey) {
    return new OutboxPublisher(outboxStore, template, properties, registry, EXCHANGE, routingKey);
  }

  /** As {@link #publisher}, with {@code nanoTime} as the round's monotonic clock. */
  private OutboxPublisher publisher(
      RabbitTemplate template,
      OutboxProperties properties,
      SimpleMeterRegistry registry,
      String routingKey,
      LongSupplier nanoTime) {
    return new OutboxPublisher(
        outboxStore, template, properties, registry, EXCHANGE, routingKey, nanoTime);
  }

  /**
   * A connection factory of its own for {@code broker}, with short connection, handshake and RPC
   * timeouts, so a poll against the paused broker fails within about a second.
   */
  private CachingConnectionFactory outageFactory(RabbitMQContainer broker) {
    CachingConnectionFactory factory =
        new CachingConnectionFactory(broker.getHost(), broker.getAmqpPort());
    factory.setUsername(broker.getAdminUsername());
    factory.setPassword(broker.getAdminPassword());
    factory.setVirtualHost(connectionFactory.getVirtualHost());
    factory.setConnectionTimeout(1000);
    factory.getRabbitConnectionFactory().setHandshakeTimeout(1000);
    factory.getRabbitConnectionFactory().setChannelRpcTimeout(2000);
    factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
    factory.setPublisherReturns(true);
    return factory;
  }

  /** The database clock, as the fixed reference a later release's {@code now()} cannot precede. */
  private OffsetDateTime databaseNow() {
    return jdbcTemplate.queryForObject("SELECT now()", OffsetDateTime.class);
  }

  private UUID insertOutboxMessage(UUID aggregateId, String payload) {
    UUID id = UUID.randomUUID();
    jdbcTemplate.update(
        """
        INSERT INTO outbox_messages (id, project_id, aggregate_id, message_type, payload, status, publish_attempts, available_at, created_at)
        VALUES (?, ?, ?, 'EVENT_INGESTED', ?::jsonb, 'PENDING', 0, now(), now())
        """,
        id,
        projectId,
        aggregateId,
        payload);
    return id;
  }

  /** Inserts {@code count} due rows, 10 ms apart, and returns their ids in due order. */
  private List<UUID> insertDueRows(int count, String payload) {
    return jdbcTemplate.queryForList(
        """
        WITH inserted AS (
          INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
            available_at,created_at)
          SELECT gen_random_uuid(), ?, gen_random_uuid(), 'EVENT_INGESTED', ?::jsonb, 'PENDING',
            clock_timestamp() - interval '1 hour' + g * interval '10 milliseconds',
            clock_timestamp() - interval '1 hour' + g * interval '10 milliseconds'
          FROM generate_series(1, ?) g
          RETURNING id, available_at)
        SELECT id FROM inserted ORDER BY available_at
        """,
        UUID.class,
        projectId,
        payload,
        count);
  }

  /** Waits until the broker applies {@code policy} (empty: none) to the production queue. */
  private static void awaitQueuePolicy(String vhost, String policy) {
    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(100))
        .untilAsserted(
            () -> assertThat(SharedContainers.queuePolicy(vhost, QUEUE)).isEqualTo(policy));
  }

  /** Leaves the class's virtual host without the test policy, also after a failed assertion. */
  private static void clearPolicyIfPresent(String vhost) {
    if (!SharedContainers.queuePolicy(vhost, QUEUE).isEmpty()) {
      SharedContainers.clearPolicy(vhost, QUEUE_POLICY);
    }
  }

  /**
   * Each row is PENDING, unleased, attempted once, with {@code reason}, and due one first-attempt
   * backoff (1 s, no jitter) after its release (see {@link #assertReleasedAfter}).
   */
  private void assertReleased(List<UUID> ids, String reason, OffsetDateTime releasedNotBefore) {
    assertReleasedAfter(ids, reason, releasedNotBefore, 1);
  }

  /**
   * Each row is PENDING, unleased, attempted once, with {@code reason}, and due again at once: it
   * never reached the broker (R9.2-GD2-DRAIN; see {@link #assertReleasedAfter}).
   */
  private void assertReleasedAtOnce(
      List<UUID> ids, String reason, OffsetDateTime releasedNotBefore) {
    assertReleasedAfter(ids, reason, releasedNotBefore, 0);
  }

  /**
   * Each row is PENDING, unleased, attempted once, with {@code reason}, and due {@code
   * delaySeconds} after its release. The release ran after {@code releasedNotBefore} and before
   * this query, so {@code available_at} lies in [{@code releasedNotBefore} + delay, {@code now()} +
   * delay] however long the poll or the assertions took.
   */
  private void assertReleasedAfter(
      List<UUID> ids, String reason, OffsetDateTime releasedNotBefore, int delaySeconds) {
    for (UUID id : ids) {
      assertThat(
              jdbcTemplate.queryForMap(
                  """
                  SELECT status, last_error, locked_by, locked_until, publish_attempts,
                    available_at >= ?::timestamptz + ? * interval '1 second'
                      AND available_at <= now() + ? * interval '1 second' AS delayed
                  FROM outbox_messages WHERE id = ?
                  """,
                  releasedNotBefore,
                  delaySeconds,
                  delaySeconds,
                  id))
          .as("outbox row %s", id)
          .containsEntry("status", "PENDING")
          .containsEntry("last_error", reason)
          .containsEntry("locked_by", null)
          .containsEntry("locked_until", null)
          .containsEntry("publish_attempts", 1)
          .containsEntry("delayed", true);
    }
  }

  private static double gaugeValue(SimpleMeterRegistry registry, String name, String status) {
    return registry.get(name).tag("status", status).gauge().value();
  }

  /** The class's settings with the scheduled entry point enabled. */
  private OutboxProperties scheduled() {
    return new OutboxProperties(
        true,
        true,
        outboxProperties.pollInterval(),
        outboxProperties.batchSize(),
        outboxProperties.maxBatchesPerPoll(),
        outboxProperties.maxImmediatePolls(),
        outboxProperties.leaseSeconds(),
        outboxProperties.confirmTimeoutSeconds(),
        outboxProperties.maxPublishBackoffSeconds(),
        outboxProperties.metricsSampleInterval());
  }

  private static Timer loopDuration(SimpleMeterRegistry registry) {
    return registry.get("hookrelay.scheduler.loop.duration").tag("loop", "outbox").timer();
  }

  private static double loopFailures(SimpleMeterRegistry registry) {
    return registry
        .get("hookrelay.scheduler.loop.failures")
        .tag("loop", "outbox")
        .counter()
        .count();
  }

  private static double loopLastSuccess(SimpleMeterRegistry registry) {
    return registry
        .get("hookrelay.scheduler.loop.last_success")
        .tag("loop", "outbox")
        .gauge()
        .value();
  }

  private static double failures(SimpleMeterRegistry registry, String reason) {
    return registry
        .get(OutboxPublisher.PUBLISH_FAILURES_METRIC)
        .tag("reason", reason)
        .counter()
        .count();
  }

  private List<String> warnings() {
    return publisherLogs.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  /** Every "not published" line of the publisher, at WARN or DEBUG, in order. */
  private List<String> failureLines() {
    return publisherLogs.list.stream()
        .map(ILoggingEvent::getFormattedMessage)
        .filter(line -> line.startsWith("Outbox row not published"))
        .toList();
  }

  private List<String> allLogLines() {
    return publisherLogs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }
}
