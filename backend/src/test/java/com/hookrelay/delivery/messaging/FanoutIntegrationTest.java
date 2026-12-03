package com.hookrelay.delivery.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.delivery.application.RejectedNotification;
import com.hookrelay.delivery.domain.FanoutRejection;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.rabbitmq.client.Channel;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class FanoutIntegrationTest extends AbstractHookRelayIntegrationTest {
  private static final String QUEUE = "hookrelay.events.ingested.v1";
  private static final String DLQ = "hookrelay.events.ingested.dlq";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    // The publisher bean is injected below; the test profile disables the outbox by default.
    r.add("hookrelay.outbox.enabled", () -> "true");
    r.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    r.add("hookrelay.fanout.enabled", () -> "false");
    r.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired DataSource source;
  @Autowired ObjectMapper mapper;
  @Autowired EventIngestionService ingestion;
  @Autowired EventFanoutService service;
  @Autowired FanoutStore fanouts;
  @Autowired EventNotificationParser parser;
  @Autowired ConnectionFactory connections;
  @Autowired RabbitTemplate rabbitTemplate;
  @Autowired OutboxPublisher publisher;
  @Autowired FanoutProperties properties;
  @Autowired DeliveryPolicyProvider policies;
  @Autowired MeterRegistry meterRegistry;
  private RabbitAdmin admin;
  private FanoutConsumer consumer;
  private SimpleMeterRegistry metrics;
  private ListAppender<ILoggingEvent> consumerLogs;
  private boolean brokerInitialized;
  private UUID project;
  private UUID foreignProject;

  @BeforeEach
  void setup() {
    admin = new RabbitAdmin(connections);
    admin.initialize();
    brokerInitialized = true;
    admin.purgeQueue(QUEUE);
    admin.purgeQueue(DLQ);
    metrics = new SimpleMeterRegistry();
    consumerLogs = new ListAppender<>();
    consumerLogs.start();
    ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).addAppender(consumerLogs);
    UUID org = UUID.randomUUID();
    project = UUID.randomUUID();
    foreignProject = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,'fanout-test')", org);
    for (UUID id : List.of(project, foreignProject))
      jdbc.update(
          "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
          id,
          org,
          id.toString());
  }

  @AfterEach
  void cleanup() {
    try {
      if (consumer != null) {
        consumer.stop();
        consumer.destroy();
      }
      // Criterion of remediation step R5.5: every body this class froze is the codec's output
      assertEveryFrozenBodyIsCodecOutput();
    } finally {
      // Undo only what setup reached, so a setup failure stays the reported one
      if (consumerLogs != null) {
        ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).detachAppender(consumerLogs);
        consumerLogs.stop();
      }
      deleteEverything();
    }
  }

  private void deleteEverything() {
    try {
      if (brokerInitialized) {
        admin.purgeQueue(QUEUE);
        admin.purgeQueue(DLQ);
      }
    } finally {
      if (metrics != null) metrics.close();
      deleteRows();
    }
  }

  private void deleteRows() {
    for (String table :
        List.of(
            "fanout_rejections",
            "deliveries",
            "event_fanouts",
            "outbox_messages",
            "events",
            "endpoint_dispatch_controls",
            "endpoint_subscriptions",
            "endpoint_audit_events",
            "endpoints",
            "api_keys",
            "projects",
            "organizations")) jdbc.execute("DELETE FROM " + table);
  }

  private UUID endpoint(
      UUID owner, String eventType, boolean enabled, boolean deletedSubscription) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version,enabled)
        VALUES (?,?,?,'synthetic',?,'v1',?)
        """,
        id,
        owner,
        "https://8.8.8.8/" + id,
        new byte[12],
        enabled);
    jdbc.update(
        """
        INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type,deleted_at) VALUES (?,?,?,?)
        """,
        UUID.randomUUID(),
        id,
        eventType,
        deletedSubscription ? Timestamp.from(Instant.now()) : null);
    return id;
  }

  private UUID event() {
    return event(project);
  }

  private UUID event(UUID owner) {
    return ingestion
        .accept(
            owner,
            new CreateEventRequest("test.created", mapper.readTree("{\"trusted\":true}")),
            null)
        .eventId();
  }

  private Message notification(UUID id) {
    return notification(project, id);
  }

  private Message notification(UUID owner, UUID id) {
    return jdbc.queryForObject(
        "SELECT id,payload::text FROM outbox_messages WHERE project_id=? AND aggregate_id=?",
        (rs, row) -> {
          var props = new MessageProperties();
          props.setContentType("application/json");
          props.setMessageId(rs.getString("id"));
          return new Message(rs.getString("payload").getBytes(StandardCharsets.UTF_8), props);
        },
        owner,
        id);
  }

  /** A second session holding the event row {@code FOR UPDATE}; close or commit to release. */
  private Connection lockEvent(UUID owner, UUID id) throws SQLException {
    Connection blocking = source.getConnection();
    try {
      blocking.setAutoCommit(false);
      try (var lock =
          blocking.prepareStatement(
              "SELECT id FROM events WHERE project_id=? AND id=? FOR UPDATE")) {
        lock.setObject(1, owner);
        lock.setObject(2, id);
        lock.executeQuery().close();
      }
    } catch (SQLException | RuntimeException failure) {
      // The caller owns the connection only once the lock is held
      try {
        blocking.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return blocking;
  }

  private QueueInformation queue() {
    return admin.getQueueInfo(QUEUE);
  }

  private void awaitConsumers(int consumers) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(queue().getConsumerCount()).isEqualTo(consumers));
  }

  private void awaitDlq(int messages) {
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isEqualTo(messages));
  }

  private FanoutProperties withContentionMaxRedeliveries(int requeues) {
    return new FanoutProperties(
        properties.enabled(),
        properties.rolloutReviewed(),
        properties.acceptEventsFrom(),
        properties.concurrency(),
        properties.prefetch(),
        requeues);
  }

  private List<Map<String, Object>> rejections() {
    return jdbc.queryForList(
        """
        SELECT project_id, outbox_id, event_id, message_id, reason, detail, body_bytes,
          redelivered, consumer_instance
        FROM fanout_rejections ORDER BY rejected_at, id
        """);
  }

  private double rejectionCount(FanoutRejection.Reason reason) {
    return metrics
        .get("hookrelay.fanout.rejections")
        .tag("reason", reason.name())
        .counter()
        .count();
  }

  /**
   * The listener increments the reason counter after {@code basicReject}, so neither the DLQ depth
   * nor the rejection row synchronizes with it: wait for the counter itself.
   */
  private void awaitRejectionCount(FanoutRejection.Reason reason, int expected) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(rejectionCount(reason)).isEqualTo(expected));
  }

  private void assertEveryFrozenBodyIsCodecOutput() {
    jdbc.query(
        """
        SELECT f.body, e.id, e.event_type, e.created_at, e.payload::text AS payload
        FROM event_fanouts f JOIN events e ON e.project_id = f.project_id AND e.id = f.event_id
        """,
        rs -> {
          byte[] expected =
              FanoutBodyCodec.encode(
                  mapper,
                  rs.getObject("id", UUID.class),
                  rs.getString("event_type"),
                  rs.getTimestamp("created_at").toInstant(),
                  rs.getString("payload"));
          assertThat(rs.getBytes("body"))
              .as("frozen body of %s", rs.getString("id"))
              .isEqualTo(expected);
        });
  }

  /**
   * The five-field body that producers before remediation step R5.1b wrote (envelope version 1
   * without {@code schemaVersion}), built from the stored event with the same record shape and
   * mapper the producer used. Ingestion now writes the version 2 body, which carries no type, time
   * or data to tamper with; tests of those checks, and backlogs written before Release B, use this.
   */
  private String legacyBody(UUID event) {
    return jdbc.queryForObject(
        "SELECT event_type,payload::text AS data,created_at FROM events WHERE project_id=? AND id=?",
        (rs, row) ->
            mapper.writeValueAsString(
                new LegacyEnvelope(
                    event,
                    project,
                    rs.getString("event_type"),
                    mapper.readTree(rs.getString("data")),
                    rs.getTimestamp("created_at").toInstant())),
        project,
        event);
  }

  private Message legacyNotification(UUID event) {
    return new Message(
        legacyBody(event).getBytes(StandardCharsets.UTF_8),
        notification(event).getMessageProperties());
  }

  /** The version 2 body Release B writes (ADR-021): identity only. */
  private String thinBody(UUID outboxId, UUID event) {
    var thin = mapper.createObjectNode();
    thin.put("schemaVersion", 2);
    thin.put("eventId", event.toString());
    thin.put("projectId", project.toString());
    thin.put("outboxId", outboxId.toString());
    return mapper.writeValueAsString(thin);
  }

  private void start() {
    consumer =
        new FanoutConsumer(connections, parser, service, fanouts, properties, metrics, QUEUE);
    consumer.start();
  }

  /** A fan-out service whose database refuses connections (a closed local port). */
  private EventFanoutService unreachableFanoutService() throws IOException {
    int closedPort;
    try (var socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    var unreachable =
        new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:" + closedPort + "/hookrelay?connectTimeout=2",
            "unreachable",
            "unreachable");
    var unreachableJdbc = new JdbcTemplate(unreachable);
    var unreachableTransactions = new DataSourceTransactionManager(unreachable);
    return new EventFanoutService(
        unreachableJdbc,
        mapper,
        new FanoutStore(unreachableJdbc, new TransactionTemplate(unreachableTransactions)),
        unreachableTransactions,
        properties,
        policies,
        metrics);
  }

  private void send(Message message) {
    rabbitTemplate.send("hookrelay.events", "events.ingested", message);
  }

  private long count(String table) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
  }

  private double outcomes(String outcome) {
    var counter = metrics.find("hookrelay.fanout.messages").tag("outcome", outcome).counter();
    return counter == null ? 0 : counter.count();
  }

  private void processed(int number) {
    await()
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() ->
            assertThat(outcomes("created") + outcomes("duplicate") + outcomes("rejected"))
                .isEqualTo(number));
  }

  @Test
  void editsAfterSelectionDoNotChangeTheSnapshotEvenBeforeCommit() throws Exception {
    UUID event = event();
    UUID selected = endpoint(project, "test.created", true, false);
    var notification = parser.parse(notification(event));
    jdbc.execute(
        """
        CREATE FUNCTION test_pause_fanout() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          PERFORM set_config('lock_timeout','0',true);
          PERFORM pg_advisory_xact_lock(7182);
          RETURN NEW;
        END $$
        """);
    jdbc.execute(
        "CREATE TRIGGER test_pause BEFORE INSERT ON deliveries FOR EACH ROW EXECUTE FUNCTION test_pause_fanout()");
    try (Connection blocker = source.getConnection();
        var executor = Executors.newSingleThreadExecutor()) {
      try (var lock = blocker.createStatement()) {
        lock.execute("SELECT pg_advisory_lock(7182)");
      }
      try {
        var result = executor.submit(() -> service.process(notification));
        await()
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() ->
                assertThat(
                        jdbc.queryForObject(
                            "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid=7182 AND NOT granted",
                            Integer.class))
                    .isEqualTo(1));
        jdbc.update(
            "UPDATE endpoints SET enabled=false,url='https://8.8.4.4/changed' WHERE project_id=? AND id=?",
            project,
            selected);
        jdbc.update(
            "UPDATE endpoint_subscriptions SET deleted_at=clock_timestamp() WHERE endpoint_id=?",
            selected);
        endpoint(project, "test.created", true, false);
        try (var lock = blocker.createStatement()) {
          lock.execute("SELECT pg_advisory_unlock(7182)");
        }
        assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(EventFanoutService.Result.CREATED);
        assertThat(
                jdbc.queryForObject(
                    "SELECT endpoint_id FROM deliveries WHERE project_id=? AND event_id=?",
                    UUID.class,
                    project,
                    event))
            .isEqualTo(selected);
        assertThat(
                jdbc.queryForObject(
                    "SELECT destination_url FROM deliveries WHERE project_id=? AND event_id=?",
                    String.class,
                    project,
                    event))
            .isEqualTo("https://8.8.8.8/" + selected);
      } finally {
        try (var lock = blocker.createStatement()) {
          lock.execute("SELECT pg_advisory_unlock_all()");
        }
      }
    } finally {
      jdbc.execute("DROP TRIGGER test_pause ON deliveries");
      jdbc.execute("DROP FUNCTION test_pause_fanout()");
    }
  }

  @Test
  void reconciliationReportsOnlyOldPublishedMissingSnapshotsInTheProject() {
    UUID event = event();
    assertThat(fanouts.findPublishedWithoutSnapshot(project, 10)).isEmpty();
    jdbc.update(
        "UPDATE outbox_messages SET status='PUBLISHED',published_at=clock_timestamp()-interval '2 minutes' WHERE project_id=? AND aggregate_id=?",
        project,
        event);
    assertThat(fanouts.findPublishedWithoutSnapshot(project, 10)).containsExactly(event);
    assertThat(fanouts.findPublishedWithoutSnapshot(foreignProject, 10)).isEmpty();
    service.process(parser.parse(notification(event)));
    assertThat(fanouts.findPublishedWithoutSnapshot(project, 10)).isEmpty();
    assertThatThrownBy(() -> fanouts.findPublishedWithoutSnapshot(project, 101))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenFannedOutEventWithPurgedOutboxRow_whenLateRedelivery_thenAcknowledgedAsDuplicate() {
    // Given: a fanned-out event older than the shortest outbox-published-age, whose PUBLISHED
    // outbox row retention rule R1 has since deleted
    UUID event = fannedOut(true);
    Message message = notification(event);
    jdbc.update(
        "DELETE FROM outbox_messages WHERE project_id=? AND aggregate_id=?", project, event);
    var foreign = (ObjectNode) mapper.readTree(message.getBody());
    foreign.put("projectId", foreignProject.toString());

    // When: the broker redelivers the notification late
    EventFanoutService.Result result = service.process(parser.parse(message));

    // Then: completed work is a duplicate, not UNKNOWN_IDENTITY, and nothing new is written
    assertThat(result).isEqualTo(EventFanoutService.Result.DUPLICATE);
    assertThat(count("deliveries")).isEqualTo(1);
    assertThat(count("event_fanouts")).isEqualTo(1);
    // Then: the same IDs claimed for another project still find nothing there
    assertUnknownIdentity(
        new Message(mapper.writeValueAsBytes(foreign), message.getMessageProperties()));
  }

  @Test
  void givenPurgedOutboxRowOfYoungFannedOutEvent_whenRedelivered_thenUnknownIdentity() {
    // Given: a fanned-out event younger than the shortest outbox-published-age whose outbox row is
    // gone: retention cannot have purged it, so the ID is not a purged one
    UUID event = fannedOut(false);
    Message message = notification(event);
    jdbc.update(
        "DELETE FROM outbox_messages WHERE project_id=? AND aggregate_id=?", project, event);

    // When / Then
    assertUnknownIdentity(message);
    assertThat(count("deliveries")).isEqualTo(1);
  }

  @Test
  void
      givenOutboxIdOfAnotherFannedOutEventInTheProject_whenNotificationNamesOldEvent_thenUnknownIdentity() {
    // Given: two old fanned-out events; the notification names the first with the outbox ID of
    // the second, which still exists: a mismatch, not a purge
    UUID named = fannedOut(true);
    UUID other = fannedOut(true);
    UUID otherOutbox = outboxId(project, other);

    // When / Then
    assertUnknownIdentity(thinNotification(otherOutbox, named));
  }

  @Test
  void
      givenOutboxIdExistingUnderAnotherProject_whenNotificationNamesOldFannedOutEvent_thenUnknownIdentity() {
    // Given: an old fanned-out event of the project, and an outbox row of another project's event:
    // the notification names the project's event with that foreign outbox ID
    UUID named = fannedOut(true);
    UUID foreignEvent = event(foreignProject);
    UUID foreignOutbox = outboxId(foreignProject, foreignEvent);

    // When / Then: an ID present in any project is an identity mismatch
    assertUnknownIdentity(thinNotification(foreignOutbox, named));
    assertThat(count("deliveries")).isEqualTo(1);
  }

  /**
   * An event of the project with one subscribed endpoint, fanned out once; when {@code old},
   * created two hours ago (before fan-out, so the frozen body matches), past the shortest
   * outbox-published-age (1 h).
   */
  private UUID fannedOut(boolean old) {
    UUID event = event();
    if (old) {
      jdbc.update(
          "UPDATE events SET created_at = created_at - interval '2 hours'"
              + " WHERE project_id=? AND id=?",
          project,
          event);
    }
    endpoint(project, "test.created", true, false);
    assertThat(service.process(parser.parse(notification(event))))
        .isEqualTo(EventFanoutService.Result.CREATED);
    return event;
  }

  private UUID outboxId(UUID owner, UUID event) {
    return jdbc.queryForObject(
        "SELECT id FROM outbox_messages WHERE project_id=? AND aggregate_id=?",
        UUID.class,
        owner,
        event);
  }

  /** A version 2 notification of the project with {@code outboxId} as body field and message ID. */
  private Message thinNotification(UUID outboxId, UUID event) {
    var props = new MessageProperties();
    props.setContentType("application/json");
    props.setMessageId(outboxId.toString());
    return new Message(thinBody(outboxId, event).getBytes(StandardCharsets.UTF_8), props);
  }

  private void assertUnknownIdentity(Message message) {
    assertThatThrownBy(() -> service.process(parser.parse(message))).hasMessage("UNKNOWN_IDENTITY");
  }

  @Test
  void
      givenPublishedEventWithoutFanout_whenOutboxRowReturnedToPublisher_thenFannedOutAndReconciled() {
    // Given: an event whose notification was published two minutes ago and rejected (no fan-out),
    // as reconciliation reports it
    UUID event = event();
    endpoint(project, "test.created", true, false);
    jdbc.update(
        "UPDATE outbox_messages SET status='PUBLISHED',published_at=clock_timestamp()-interval"
            + " '2 minutes' WHERE project_id=? AND aggregate_id=?",
        project,
        event);
    assertThat(fanouts.findPublishedWithoutSnapshot(project, 100)).containsExactly(event);
    start();

    // When: the README's operator procedure returns the row to the publisher, which republishes
    int returned =
        jdbc.update(
            """
            UPDATE outbox_messages SET status = 'PENDING', available_at = now(), published_at = NULL
            WHERE project_id = ? AND aggregate_id = ? AND status = 'PUBLISHED'
            """,
            project,
            event);
    publisher.publishPendingMessages();
    processed(1);

    // Then: the event fans out once and reconciliation no longer reports it
    assertThat(returned).isEqualTo(1);
    assertThat(outcomes("created")).isEqualTo(1);
    assertThat(fanouts.find(project, event)).isPresent();
    assertThat(count("deliveries")).isEqualTo(1);
    jdbc.update(
        "UPDATE outbox_messages SET published_at=clock_timestamp()-interval '2 minutes'"
            + " WHERE project_id=? AND aggregate_id=?",
        project,
        event);
    assertThat(fanouts.findPublishedWithoutSnapshot(project, 100)).isEmpty();
  }

  @Test
  void selectsCurrentSubscriptionsAndFreezesDatabasePayloadAndDestination() {
    UUID event = event(); // Subscriptions added after ingestion still qualify.
    UUID eligible = endpoint(project, "test.created", true, false);
    endpoint(project, "test.created", false, false);
    endpoint(project, "test.created", true, true);
    endpoint(project, "test.other", true, false);
    endpoint(foreignProject, "test.created", true, false);
    UUID deleted = endpoint(project, "test.created", true, false);
    jdbc.update(
        "UPDATE endpoints SET deleted_at=clock_timestamp() WHERE project_id=? AND id=?",
        project,
        deleted);
    Message message = notification(event);
    // Only a version 1 body carries data a broker message could alter (ingestion writes version 2)
    var altered = (ObjectNode) mapper.readTree(legacyNotification(event).getBody());
    altered.set("data", mapper.readTree("{\"untrusted\":true}"));
    service.process(
        parser.parse(
            new Message(mapper.writeValueAsBytes(altered), message.getMessageProperties())));
    assertThat(count("deliveries")).isEqualTo(1);
    assertThat(count("delivery_cycles")).isEqualTo(1);
    var snapshot = fanouts.find(project, event).orElseThrow();
    var body = mapper.readTree(snapshot.body());
    assertThat(body.path("data").path("trusted").asBoolean()).isTrue();
    assertThat(body.has("projectId")).isFalse();
    assertThat(snapshot.recipientCount()).isEqualTo(1);
    endpoint(project, "test.created", true, false);
    jdbc.update(
        "UPDATE endpoints SET url='https://8.8.4.4/new',enabled=false WHERE project_id=? AND id=?",
        project,
        eligible);
    assertThat(service.process(parser.parse(message)))
        .isEqualTo(EventFanoutService.Result.DUPLICATE);
    assertThat(count("deliveries")).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT destination_url FROM deliveries WHERE project_id=? AND event_id=?",
                String.class,
                project,
                event))
        .isEqualTo("https://8.8.8.8/" + eligible);
    assertThat(fanouts.find(project, event).orElseThrow().body()).isEqualTo(snapshot.body());
  }

  @Test
  void givenVersionTwoNotification_whenProcess_thenFanoutUsesDatabaseTypeAndCreatedAt() {
    // Given: an ingested event, one subscribed endpoint, and the thin envelope Release B will
    // publish ({schemaVersion, eventId, projectId, outboxId}; no type, time or data)
    UUID event = event();
    UUID subscribed = endpoint(project, "test.created", true, false);
    endpoint(project, "test.other", true, false);
    Map<String, Object> stored =
        jdbc.queryForMap(
            """
            SELECT o.id AS outbox_id, e.event_type, e.created_at
            FROM outbox_messages o JOIN events e ON e.project_id = o.project_id AND e.id = o.aggregate_id
            WHERE o.project_id=? AND o.aggregate_id=?
            """,
            project,
            event);
    UUID outboxId = (UUID) stored.get("outbox_id");
    var thin = mapper.createObjectNode();
    thin.put("schemaVersion", 2);
    thin.put("eventId", event.toString());
    thin.put("projectId", project.toString());
    thin.put("outboxId", outboxId.toString());
    var props = new MessageProperties();
    props.setContentType("application/json");
    props.setMessageId(outboxId.toString());
    start();

    // When: it travels through the broker to the consumer
    send(new Message(mapper.writeValueAsBytes(thin), props));
    processed(1);

    // Then: fan-out matched subscriptions and froze the body with the database's type and time
    assertThat(outcomes("created")).isEqualTo(1);
    assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
    assertThat(
            jdbc.queryForList(
                "SELECT endpoint_id FROM deliveries WHERE project_id=? AND event_id=?",
                UUID.class,
                project,
                event))
        .containsExactly(subscribed);
    var body = mapper.readTree(fanouts.find(project, event).orElseThrow().body());
    assertThat(body.path("eventType").asString()).isEqualTo(stored.get("event_type"));
    assertThat(Instant.parse(body.path("createdAt").asString()))
        .isEqualTo(((Timestamp) stored.get("created_at")).toInstant());
    assertThat(body.path("data").path("trusted").asBoolean()).isTrue();
  }

  @ParameterizedTest(name = "{displayName} [{index}]")
  @ValueSource(
      strings = {
        "{\"trusted\":true}",
        "{\"z\":1,\"a\":[1.10,1e2,-0.0,1E-7,1.0E-7,12345678901234567890123,0.1],\"n\":null}",
        "{\"s\":\"quote\\\" backslash\\\\ tab\\t é 😀 \\u2028 \\u0001\",\"o\":{\"k\":[]}}",
        "{\"big\":1e999,\"small\":1e-1000,\"rate\":1234567890.123456789012345}",
        "{\"e\":{},\"deep\":{\"x\":{\"y\":{\"z\":[[1],[2.50]]}}}}"
      })
  void givenAnyNotification_whenProcess_thenStoredBodyEqualsCodecOutputForStoredPayload(
      String data) {
    // Given: an event with numbers, strings and nesting that PostgreSQL renders differently from
    // the request (key order, spacing, plain-notation numbers)
    UUID event =
        ingestion
            .accept(project, new CreateEventRequest("test.created", mapper.readTree(data)), null)
            .eventId();
    endpoint(project, "test.created", true, false);

    // When
    service.process(parser.parse(notification(event)));

    // Then: the frozen body is byte for byte what ingestion predicted from payload::text
    var stored =
        jdbc.queryForMap(
            "SELECT event_type, created_at, payload::text AS payload FROM events"
                + " WHERE project_id=? AND id=?",
            project,
            event);
    byte[] predicted =
        FanoutBodyCodec.encode(
            mapper,
            event,
            (String) stored.get("event_type"),
            ((Timestamp) stored.get("created_at")).toInstant(),
            (String) stored.get("payload"));
    assertThat(fanouts.find(project, event).orElseThrow().body()).isEqualTo(predicted);
  }

  @Test
  void givenMixedBacklogOfLegacyAndVersionTwoRows_whenPublisherDrains_thenEveryEventFansOutOnce() {
    // Given: 40 PENDING outbox rows (more than one 25-row batch) alternating the legacy five-field
    // body, which rows written before Release B still hold during a rolling deploy, and the
    // version 2 body Release B writes; one subscribed endpoint
    UUID subscribed = endpoint(project, "test.created", true, false);
    List<UUID> events = new ArrayList<>();
    for (int index = 0; index < 40; index++) {
      UUID event = event();
      UUID outboxId =
          jdbc.queryForObject(
              "SELECT id FROM outbox_messages WHERE project_id=? AND aggregate_id=?",
              UUID.class,
              project,
              event);
      jdbc.update(
          "UPDATE outbox_messages SET payload=?::jsonb WHERE project_id=? AND id=?",
          index % 2 == 0 ? legacyBody(event) : thinBody(outboxId, event),
          project,
          outboxId);
      events.add(event);
    }
    start();

    // When: the outbox publisher drains the backlog through the broker to the fan-out consumer
    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> {
          publisher.publishPendingMessages();
          return jdbc.queryForObject(
                  "SELECT count(*) FROM outbox_messages WHERE project_id=? AND status<>'PUBLISHED'",
                  Integer.class,
                  project)
              == 0;
        });
    processed(40);

    // Then: every event fanned out exactly once; nothing was rejected or dead-lettered
    assertThat(outcomes("created")).isEqualTo(40);
    assertThat(outcomes("rejected")).isZero();
    assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
    assertThat(
            jdbc.queryForList(
                "SELECT event_id FROM deliveries WHERE project_id=? AND endpoint_id=?",
                UUID.class,
                project,
                subscribed))
        .containsExactlyInAnyOrderElementsOf(events);
    // Then: each frozen body comes from PostgreSQL, whichever envelope announced the event
    for (UUID event : events) {
      Timestamp created =
          jdbc.queryForObject(
              "SELECT created_at FROM events WHERE project_id=? AND id=?",
              Timestamp.class,
              project,
              event);
      var body = mapper.readTree(fanouts.find(project, event).orElseThrow().body());
      assertThat(body.path("eventId").asString()).isEqualTo(event.toString());
      assertThat(body.path("eventType").asString()).isEqualTo("test.created");
      assertThat(Instant.parse(body.path("createdAt").asString())).isEqualTo(created.toInstant());
      assertThat(body.path("data").path("trusted").asBoolean()).isTrue();
    }
  }

  @Test
  void givenFanout_whenCyclesInspected_thenPolicyVersionV2AndMaxAttemptsFromProvider() {
    // Given: one subscribed endpoint, fan-out through the broker consumer
    UUID event = event();
    endpoint(project, "test.created", true, false);
    start();

    // When
    send(notification(event));
    processed(1);

    // Then: the delivery row and its cycle 0 carry the provider's policy (ADR-018)
    assertThat(policies.current().version()).isEqualTo("v2");
    assertThat(policies.current().maxAttempts()).isEqualTo(8);
    Map<String, Object> delivery =
        jdbc.queryForMap(
            """
            SELECT policy_version, max_attempts,
              extract(epoch FROM cycle_deadline - cycle_started_at)::bigint AS horizon_seconds
            FROM deliveries WHERE project_id=? AND event_id=?
            """,
            project,
            event);
    assertThat(delivery)
        .containsEntry("policy_version", "v2")
        .containsEntry("max_attempts", 8)
        .containsEntry("horizon_seconds", 86_400L);
    Map<String, Object> cycle =
        jdbc.queryForMap(
            """
            SELECT c.cycle_number, c.policy_version, c.max_attempts,
              extract(epoch FROM c.deadline - c.started_at)::bigint AS horizon_seconds
            FROM delivery_cycles c JOIN deliveries d
              ON d.project_id=c.project_id AND d.id=c.delivery_id
            WHERE d.project_id=? AND d.event_id=?
            """,
            project,
            event);
    assertThat(cycle)
        .containsEntry("cycle_number", 0)
        .containsEntry("policy_version", "v2")
        .containsEntry("max_attempts", 8)
        .containsEntry("horizon_seconds", 86_400L);
  }

  @Test
  void zeroRecipientCommitRemainsFinalOnBrokerRedelivery() {
    UUID event = event();
    Message message = notification(event);
    start();
    send(message);
    processed(1);
    endpoint(project, "test.created", true, false);
    send(message);
    processed(2);
    assertThat(fanouts.find(project, event).orElseThrow().recipientCount()).isZero();
    assertThat(count("deliveries")).isZero();
    assertThat(outcomes("duplicate")).isEqualTo(1);
  }

  @Test
  void publisherAndConcurrentConsumersMaterializeOnlyOneInitialDelivery() {
    UUID event = event();
    endpoint(project, "test.created", true, false);
    Message message = notification(event);
    start();
    publisher.publishPendingMessages();
    for (int i = 0; i < 9; i++) send(message);
    processed(10);
    assertThat(count("deliveries")).isEqualTo(1);
    assertThat(count("delivery_cycles")).isEqualTo(1);
    assertThat(outcomes("created")).isEqualTo(1);
    assertThat(outcomes("duplicate")).isEqualTo(9);
  }

  @Test
  void simultaneousTransactionsSerializeOnEventLock() throws Exception {
    UUID event = event();
    endpoint(project, "test.created", true, false);
    var input = parser.parse(notification(event));
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(4)) {
      var tasks = new ArrayList<Future<EventFanoutService.Result>>();
      for (int i = 0; i < 4; i++)
        tasks.add(
            executor.submit(() -> {
              start.await();
              return service.process(input);
            }));
      start.countDown();
      int created = 0;
      for (var task : tasks)
        if (task.get(20, TimeUnit.SECONDS) == EventFanoutService.Result.CREATED) created++;
      assertThat(created).isEqualTo(1);
      assertThat(count("deliveries")).isEqualTo(1);
    }
  }

  @Test
  void committedFanoutSurvivesChannelCrashBeforeAcknowledgement() throws Exception {
    UUID event = event();
    endpoint(project, "test.created", true, false);
    Message message = notification(event);
    send(message);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(1));
    var client = new com.rabbitmq.client.ConnectionFactory();
    client.setHost(SharedContainers.rabbitmq().getHost());
    client.setPort(SharedContainers.rabbitmq().getAmqpPort());
    client.setVirtualHost(connections.getVirtualHost());
    var connection = client.newConnection();
    Channel channel = connection.createChannel();
    var received = channel.basicGet(QUEUE, false);
    assertThat(received).isNotNull();
    service.process(parser.parse(message)); // durable DB commit; intentionally no broker ACK
    channel.close();
    connection.close();
    start();
    processed(1);
    assertThat(outcomes("duplicate")).isEqualTo(1);
    assertThat(count("deliveries")).isEqualTo(1);
  }

  @Test
  void acknowledgementObservesCommitOnIndependentConnection() throws Exception {
    UUID event = event();
    endpoint(project, "test.created", true, false);
    Message message = notification(event);
    send(message);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(1));
    var client = new com.rabbitmq.client.ConnectionFactory();
    client.setHost(SharedContainers.rabbitmq().getHost());
    client.setPort(SharedContainers.rabbitmq().getAmqpPort());
    client.setVirtualHost(connections.getVirtualHost());
    var connection = client.newConnection();
    Channel channel = connection.createChannel();
    try {
      var received = channel.basicGet(QUEUE, false);
      assertThat(received).isNotNull();
      message.getMessageProperties().setDeliveryTag(received.getEnvelope().getDeliveryTag());
      var acknowledged = new AtomicBoolean();
      Channel observed =
          (Channel)
              java.lang.reflect.Proxy.newProxyInstance(
                  Channel.class.getClassLoader(),
                  new Class<?>[] {Channel.class},
                  (proxy, method, args) -> {
                    if (method.getName().equals("basicAck")) {
                      assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                          .isFalse();
                      try (Connection independent = source.getConnection();
                          var query =
                              independent.prepareStatement(
                                  "SELECT count(*) FROM event_fanouts WHERE project_id=? AND event_id=?")) {
                        query.setObject(1, project);
                        query.setObject(2, event);
                        try (var result = query.executeQuery()) {
                          result.next();
                          assertThat(result.getInt(1)).isEqualTo(1);
                        }
                      }
                      assertThat(args[1]).isEqualTo(false);
                      acknowledged.set(true);
                    }
                    try {
                      return method.invoke(channel, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                      throw e.getCause();
                    }
                  });
      start();
      consumer.onMessage(message, observed);
      assertThat(acknowledged).isTrue();
      assertThat(outcomes("created")).isEqualTo(1);
    } finally {
      channel.close();
      connection.close();
    }
  }

  // ==================== LOGGING (R6.2) ====================

  /**
   * The listener's lines carry the notification's identifiers in the MDC, and the listener thread
   * leaves the message with an empty MDC even when something put a stray entry on it (ADR-022): the
   * container's threads are pooled and run one message after another.
   */
  @Test
  void givenRejectedNotification_whenOnMessage_thenLinesCarryIdsAndThreadMdcClearedAfterwards()
      throws Exception {
    // Given: a historical event's notification taken off the queue on a channel of this test
    UUID event = event();
    Message message = notification(event);
    jdbc.update(
        "UPDATE events SET created_at='1999-01-01T00:00:00Z' WHERE project_id=? AND id=?",
        project,
        event);
    send(message);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isEqualTo(1));
    var client = new com.rabbitmq.client.ConnectionFactory();
    client.setHost(SharedContainers.rabbitmq().getHost());
    client.setPort(SharedContainers.rabbitmq().getAmqpPort());
    client.setVirtualHost(connections.getVirtualHost());
    ListAppender<ILoggingEvent> lines =
        new ListAppender<>() {
          @Override
          protected void append(ILoggingEvent line) {
            line.prepareForDeferredProcessing();
            super.append(line);
          }
        };
    lines.start();
    ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).addAppender(lines);
    var connection = client.newConnection();
    Channel channel = connection.createChannel();
    try {
      var received = channel.basicGet(QUEUE, false);
      assertThat(received).isNotNull();
      message.getMessageProperties().setDeliveryTag(received.getEnvelope().getDeliveryTag());
      start();
      MDC.put("stray", "left-by-an-earlier-task");

      // When
      consumer.onMessage(message, channel);

      // Then: the rejection line names the notification; nothing is left on the thread
      String outboxId = message.getMessageProperties().getMessageId();
      assertThat(lines.list)
          .filteredOn(
              line -> line.getFormattedMessage().startsWith("Fan-out notification rejected"))
          .singleElement()
          .satisfies(line ->
              assertThat(line.getMDCPropertyMap())
                  .containsEntry("outboxId", outboxId)
                  .containsEntry("projectId", project.toString())
                  .containsEntry("eventId", event.toString()));
      assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    } finally {
      MDC.clear();
      ((Logger) LoggerFactory.getLogger(FanoutConsumer.class)).detachAppender(lines);
      lines.stop();
      channel.close();
      connection.close();
    }
    assertThat(rejectionCount(FanoutRejection.Reason.HISTORICAL_EVENT)).isEqualTo(1);
  }

  // ==================== METRICS (R6.1) ====================

  /**
   * The rejection reason is carried by {@code hookrelay.fanout.rejections{reason}} (R5.5); {@code
   * hookrelay.fanout.messages{outcome=rejected}} counts the same rejections without a reason, so
   * both meters always agree and no fact is emitted twice per reason (ADR-022).
   */
  @Test
  void givenHistoricalEvent_whenConsumed_thenRejectedCounterCarriesReasonTag() {
    // Given: an event created before the reviewed acceptance cutoff, and a running consumer
    UUID event = event();
    Message message = notification(event);
    jdbc.update(
        "UPDATE events SET created_at='1999-01-01T00:00:00Z' WHERE project_id=? AND id=?",
        project,
        event);
    start();

    // When
    send(message);
    processed(1);

    // Then: exactly one rejection, tagged with its reason, and the consumer kept running
    awaitDlq(1);
    assertThat(rejectionCount(FanoutRejection.Reason.HISTORICAL_EVENT)).isEqualTo(1);
    double allReasons = 0;
    for (FanoutRejection.Reason reason : FanoutRejection.Reason.values()) {
      allReasons += rejectionCount(reason);
    }
    assertThat(allReasons).isEqualTo(1);
    assertThat(outcomes("rejected")).isEqualTo(allReasons);
    assertThat(metrics.get("hookrelay.fanout.paused").gauge().value()).isZero();
  }

  @Test
  void givenTwoSubscribedEndpoints_whenFannedOut_thenRecipientsSummaryRecordsTwo() {
    // Given: two subscribed endpoints and one event; the application's registry
    endpoint(project, "test.created", true, false);
    endpoint(project, "test.created", true, false);
    UUID event = event();
    DistributionSummary recipients = meterRegistry.find("hookrelay.fanout.recipients").summary();
    long countBefore = recipients == null ? 0 : recipients.count();
    double totalBefore = recipients == null ? 0 : recipients.totalAmount();

    // When
    EventFanoutService.Result result = service.process(parser.parse(notification(event)));

    // Then: the committed fan-out recorded its recipient count
    assertThat(result).isEqualTo(EventFanoutService.Result.CREATED);
    DistributionSummary after = meterRegistry.get("hookrelay.fanout.recipients").summary();
    assertThat(after.count()).isEqualTo(countBefore + 1);
    assertThat(after.totalAmount()).isEqualTo(totalBefore + 2);
  }

  @Test
  void givenDatabaseUnreachable_whenOnMessage_thenPausedGaugeReportsOne() throws Exception {
    // Given: a consumer whose fan-out service cannot reach its database
    UUID event = event();
    consumer =
        new FanoutConsumer(
            connections, parser, unreachableFanoutService(), fanouts, properties, metrics, QUEUE);
    consumer.start();
    assertThat(metrics.get("hookrelay.fanout.paused").gauge().value()).isZero();

    // When
    send(notification(event));

    // Then: the infrastructure failure pauses the container and the gauge reports it
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> {
          assertThat(outcomes("transient_failure")).isPositive();
          assertThat(queue().getConsumerCount()).isZero();
          assertThat(metrics.get("hookrelay.fanout.paused").gauge().value()).isEqualTo(1.0);
        });
  }

  // ==================== FAILURE CLASSIFICATION AND PAUSE SCOPE (R5.5) ====================

  /**
   * Replaces {@code databaseLockFailurePausesAndRedeliversInsteadOfPoisoningMessage}, which pinned
   * the old behaviour (a held event lock paused the whole container, {@code transient_failure ==
   * 1}). A lock timeout is per-message contention (audit M-16): the message is requeued, the
   * consumers stay up and another tenant's event fans out meanwhile.
   */
  @Test
  void
      givenEventRowLockHeldBeyondLockTimeout_whenOnMessage_thenRequeuedWithoutPausingAndProcessedAfterRelease()
          throws Exception {
    // Given: an event whose row another session holds FOR UPDATE, and another tenant's free event
    UUID event = event();
    endpoint(project, "test.created", true, false);
    UUID other = event(foreignProject);
    endpoint(foreignProject, "test.created", true, false);
    start();
    awaitConsumers(properties.concurrency());
    try (Connection blocking = lockEvent(project, event)) {
      // When: the locked event's notification waits out lock_timeout (2 s) at least once
      send(notification(event));
      await()
          .atMost(Duration.ofSeconds(20))
          .untilAsserted(() -> assertThat(outcomes("contention_requeued")).isPositive());
      send(notification(foreignProject, other));

      // Then: the other tenant's event fans out while the lock is still held; nothing paused,
      // nothing was dead-lettered or recorded as rejected
      await()
          .atMost(Duration.ofSeconds(20))
          .untilAsserted(() -> assertThat(fanouts.find(foreignProject, other)).isPresent());
      assertThat(queue().getConsumerCount()).isEqualTo(properties.concurrency());
      assertThat(outcomes("transient_failure")).isZero();
      assertThat(fanouts.find(project, event)).isEmpty();
      assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
      blocking.commit();
    }

    // Then: after the release the requeued notification is processed
    await()
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(outcomes("created")).isEqualTo(2));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE project_id=? AND event_id=?",
                Integer.class,
                project,
                event))
        .isEqualTo(1);
    assertThat(outcomes("transient_failure")).isZero();
    assertThat(outcomes("rejected")).isZero();
    assertThat(queue().getConsumerCount()).isEqualTo(properties.concurrency());
    assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
    assertThat(count("fanout_rejections")).isZero();
  }

  @Test
  void
      givenContentionPersistsBeyondMaxRedeliveries_whenOnMessage_thenRejectedWithContentionExhaustedRecord()
          throws Exception {
    // Given: a consumer that requeues a contended message at most 3 times, and an event whose row
    // stays locked throughout
    UUID event = event();
    endpoint(project, "test.created", true, false);
    Message message = notification(event);
    String outboxId = message.getMessageProperties().getMessageId();
    consumer =
        new FanoutConsumer(
            connections,
            parser,
            service,
            fanouts,
            withContentionMaxRedeliveries(3),
            metrics,
            QUEUE);
    consumer.start();
    try (Connection blocking = lockEvent(project, event)) {
      // When
      send(message);

      // Then: three requeues, then the fourth contention failure dead-letters it
      awaitDlq(1);
      // Each requeue is counted after its basicNack, so wait for the counter too
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(outcomes("contention_requeued")).isEqualTo(3));
      assertThat(outcomes("transient_failure")).isZero();
      assertThat(queue().getConsumerCount()).isEqualTo(properties.concurrency());
      blocking.rollback();
    }
    assertThat(rejections())
        .singleElement()
        .satisfies(row -> {
          assertThat(row)
              .containsEntry("reason", "CONTENTION_EXHAUSTED")
              .containsEntry("project_id", project)
              .containsEntry("event_id", event)
              .containsEntry("outbox_id", UUID.fromString(outboxId))
              .containsEntry("message_id", outboxId)
              .containsEntry("detail", CannotAcquireLockException.class.getName())
              .containsEntry("body_bytes", message.getBody().length)
              .containsEntry("redelivered", true);
          assertThat((String) row.get("consumer_instance")).matches("[A-Za-z0-9._:-]{1,80}");
        });
    awaitRejectionCount(FanoutRejection.Reason.CONTENTION_EXHAUSTED, 1);
    // The event keeps its row and outbox row and has no fan-out: reconciliation can find it
    assertThat(fanouts.find(project, event)).isEmpty();
    assertThat(count("events")).isEqualTo(1);
  }

  @Test
  void givenMoreContendedMessagesThanTracked_whenOnMessage_thenEvictionCountedAndBothFanOutLater()
      throws Exception {
    // Given: a consumer that tracks the requeue count of one message ID only, and two events whose
    // rows stay locked, so their contended notifications keep displacing each other
    UUID first = event();
    UUID second = event();
    endpoint(project, "test.created", true, false);
    consumer =
        new FanoutConsumer(
            connections,
            parser,
            service,
            fanouts,
            withContentionMaxRedeliveries(100),
            metrics,
            QUEUE,
            1);
    consumer.start();
    try (Connection lockFirst = lockEvent(project, first);
        Connection lockSecond = lockEvent(project, second)) {
      // When
      send(notification(first));
      send(notification(second));

      // Then: tracking the second ID evicted the first one (and back), counted on the meter
      await()
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(outcomes("requeue_count_evicted")).isPositive());
      assertThat(outcomes("rejected")).isZero();
      lockFirst.rollback();
      lockSecond.rollback();
    }

    // Then: eviction only forgets a count; both notifications fan out once the locks are gone
    await()
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(outcomes("created")).isEqualTo(2));
    assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
  }

  @Test
  void givenDatabaseUnreachable_whenOnMessage_thenConsumerPausesAndMessageStaysUnacked()
      throws Exception {
    // Given: a fan-out service whose database refuses connections (a closed local port)
    UUID event = event();
    Message message = notification(event);
    int closedPort;
    try (var socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    var unreachable =
        new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:" + closedPort + "/hookrelay?connectTimeout=2",
            "unreachable",
            "unreachable");
    var unreachableJdbc = new JdbcTemplate(unreachable);
    var unreachableTransactions = new DataSourceTransactionManager(unreachable);
    var unreachableService =
        new EventFanoutService(
            unreachableJdbc,
            mapper,
            new FanoutStore(unreachableJdbc, new TransactionTemplate(unreachableTransactions)),
            unreachableTransactions,
            properties,
            policies,
            metrics);
    consumer =
        new FanoutConsumer(
            connections, parser, unreachableService, fanouts, properties, metrics, QUEUE);
    consumer.start();

    // When
    send(message);

    // Then: an infrastructure failure pauses the whole container; the message stays queued
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(outcomes("transient_failure")).isPositive());
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> {
          QueueInformation info = queue();
          assertThat(info.getConsumerCount()).isZero();
          assertThat(info.getMessageCount()).isEqualTo(1);
        });
    assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
    assertThat(outcomes("rejected")).isZero();
    assertThat(outcomes("contention_requeued")).isZero();
    assertThat(count("fanout_rejections")).isZero();
  }

  // ==================== DURABLE REJECTION RECORDS (R5.5) ====================

  @Test
  void givenRejectionInsertFails_whenReject_thenMessageStaysUnackedAndConsumerPauses() {
    // Given: fanout_rejections refuses every insert
    UUID event = event();
    Message valid = notification(event);
    jdbc.execute(
        "ALTER TABLE fanout_rejections ADD CONSTRAINT test_refuse_records CHECK (body_bytes < 0)"
            + " NOT VALID");
    try {
      start();

      // When: a malformed notification is rejected
      send(new Message("not json".getBytes(StandardCharsets.UTF_8), valid.getMessageProperties()));

      // Then: without a record there is no reject; the message stays queued, consumers paused
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(outcomes("rejection_record_failure")).isPositive());
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> {
            QueueInformation info = queue();
            assertThat(info.getConsumerCount()).isZero();
            assertThat(info.getMessageCount()).isEqualTo(1);
          });
      assertThat(outcomes("rejected")).isZero();
      assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
      assertThat(count("fanout_rejections")).isZero();
    } finally {
      jdbc.execute("ALTER TABLE fanout_rejections DROP CONSTRAINT test_refuse_records");
    }

    // Then: once a record can be written, the restarted consumer records and rejects it
    awaitDlq(1);
    assertThat(rejections())
        .singleElement()
        .satisfies(row ->
            assertThat(row)
                .containsEntry("reason", "MALFORMED")
                .containsEntry("redelivered", true));
  }

  @Test
  void
      givenExhaustedContentionAndRejectionInsertFails_whenRedelivered_thenCountStaysExhaustedAndNotRequeuedAgain()
          throws Exception {
    // Given: a consumer that requeues a contended message at most once, an event whose row stays
    // locked throughout, and fanout_rejections refusing every insert (CodeRabbit PR #32 X2)
    UUID event = event();
    endpoint(project, "test.created", true, false);
    Message message = notification(event);
    consumer =
        new FanoutConsumer(
            connections,
            parser,
            service,
            fanouts,
            withContentionMaxRedeliveries(1),
            metrics,
            QUEUE);
    jdbc.execute(
        "ALTER TABLE fanout_rejections ADD CONSTRAINT test_refuse_records CHECK (body_bytes < 0)"
            + " NOT VALID");
    try (Connection blocking = lockEvent(project, event)) {
      try {
        consumer.start();

        // When: one requeue, then the exhausted second failure cannot be recorded (the consumer
        // pauses with the message unacked) and the restarted consumer receives it again
        send(message);
        await()
            .atMost(Duration.ofSeconds(40))
            .untilAsserted(
                () -> assertThat(outcomes("rejection_record_failure")).isGreaterThanOrEqualTo(2));

        // Then: the redelivery was still exhausted, so it was not requeued a second time
        assertThat(outcomes("contention_requeued")).isEqualTo(1);
        assertThat(outcomes("rejected")).isZero();
        assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isZero();
      } finally {
        jdbc.execute("ALTER TABLE fanout_rejections DROP CONSTRAINT test_refuse_records");
      }

      // Then: once a record can be written, the next redelivery is rejected without a requeue
      awaitDlq(1);
      assertThat(outcomes("contention_requeued")).isEqualTo(1);
      blocking.rollback();
    }
    assertThat(rejections())
        .singleElement()
        .satisfies(row -> assertThat(row).containsEntry("reason", "CONTENTION_EXHAUSTED"));
    assertThat(fanouts.find(project, event)).isEmpty();
  }

  @Test
  void givenHistoricalEvent_whenRejected_thenRecordCarriesProjectAndEventIds() {
    // Given: an event created before the reviewed acceptance cutoff
    UUID event = event();
    Message message = notification(event);
    jdbc.update(
        "UPDATE events SET created_at='1999-01-01T00:00:00Z' WHERE project_id=? AND id=?",
        project,
        event);
    start();

    // When
    send(message);
    processed(1);

    // Then
    awaitDlq(1);
    String outboxId = message.getMessageProperties().getMessageId();
    assertThat(rejections())
        .singleElement()
        .satisfies(row ->
            assertThat(row)
                .containsEntry("reason", "HISTORICAL_EVENT")
                .containsEntry("project_id", project)
                .containsEntry("event_id", event)
                .containsEntry("outbox_id", UUID.fromString(outboxId))
                .containsEntry("message_id", outboxId)
                .containsEntry("detail", null)
                .containsEntry("redelivered", false));
    awaitRejectionCount(FanoutRejection.Reason.HISTORICAL_EVENT, 1);
    assertThat(count("event_fanouts")).isZero();
  }

  @Test
  void
      givenStoredEventExpandingBeyondBodyCap_whenFanout_thenInvariantFailureRecordedAndDeadLettered() {
    // Given: an event row written before ingestion checked the frozen body (remediation step
    // R5.5): 1,000 copies of 1e300, which PostgreSQL renders with 301 digits each
    UUID event = event();
    endpoint(project, "test.created", true, false);
    String values = String.join(",", Collections.nCopies(1000, "1e300"));
    jdbc.update(
        "UPDATE events SET payload=?::jsonb WHERE project_id=? AND id=?",
        "{\"values\":[" + values + "]}",
        project,
        event);
    start();

    // When
    send(notification(event));
    processed(1);

    // Then: the body exceeds its cap, which retrying cannot change; the reject is recorded first
    awaitDlq(1);
    assertThat(rejections())
        .singleElement()
        .satisfies(row ->
            assertThat(row)
                .containsEntry("reason", "INVARIANT_FAILURE")
                .containsEntry("detail", IllegalArgumentException.class.getName())
                .containsEntry("event_id", event)
                .containsEntry("project_id", project));
    awaitRejectionCount(FanoutRejection.Reason.INVARIANT_FAILURE, 1);
    assertThat(count("event_fanouts")).isZero();
    assertThat(count("deliveries")).isZero();
  }

  @Test
  void
      givenMalformedOversizedForeignMismatchedAndLegacyNotifications_whenRejected_thenDlqAndDurableRejectionRowsRecorded() {
    UUID event = event();
    Message valid = notification(event);
    var foreign = (ObjectNode) mapper.readTree(valid.getBody());
    foreign.put("projectId", foreignProject.toString());
    var foreignLegacy = (ObjectNode) mapper.readTree(legacyNotification(event).getBody());
    foreignLegacy.put("projectId", foreignProject.toString());
    // Type and time are compared only for version 1, the only body that carries them
    var mismatch = (ObjectNode) mapper.readTree(legacyNotification(event).getBody());
    mismatch.put("eventType", "test.wrong");
    for (var identity : List.of(foreign, foreignLegacy))
      assertThatThrownBy(() ->
              service.process(
                  parser.parse(
                      new Message(
                          mapper.writeValueAsBytes(identity), valid.getMessageProperties()))))
          .hasMessage("UNKNOWN_IDENTITY");
    assertThatThrownBy(() ->
            service.process(
                parser.parse(
                    new Message(mapper.writeValueAsBytes(mismatch), valid.getMessageProperties()))))
        .hasMessage("METADATA_MISMATCH");
    start();
    send(new Message("not json".getBytes(StandardCharsets.UTF_8), valid.getMessageProperties()));
    send(new Message(new byte[1024 * 1024 + 1], valid.getMessageProperties()));
    send(new Message(mapper.writeValueAsBytes(foreign), valid.getMessageProperties()));
    send(new Message(mapper.writeValueAsBytes(foreignLegacy), valid.getMessageProperties()));
    send(new Message(mapper.writeValueAsBytes(mismatch), valid.getMessageProperties()));
    send(
        new Message(
            "{\"endpointId\":\"legacy\"}".getBytes(StandardCharsets.UTF_8),
            valid.getMessageProperties()));
    processed(6);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(admin.getQueueInfo(DLQ).getMessageCount()).isEqualTo(6));
    assertThat(count("event_fanouts")).isZero();
    assertThat(count("deliveries")).isZero();

    // Then: every reject left one durable row (remediation step R5.5)
    String messageId = valid.getMessageProperties().getMessageId();
    List<Map<String, Object>> rows = rejections();
    assertThat(rows)
        .extracting(row -> row.get("reason"))
        .containsExactlyInAnyOrder(
            "MALFORMED",
            "TOO_LARGE",
            "UNKNOWN_IDENTITY",
            "UNKNOWN_IDENTITY",
            "METADATA_MISMATCH",
            "MALFORMED");
    assertThat(rows)
        .allSatisfy(row -> {
          assertThat(row)
              .containsEntry("message_id", messageId)
              .containsEntry("detail", null)
              .containsEntry("redelivered", false);
          assertThat((String) row.get("consumer_instance")).matches("[A-Za-z0-9._:-]{1,80}");
        });
    // Then: an unreadable body leaves only the message ID; a parsed one names what it claimed
    assertThat(rows)
        .filteredOn(row -> List.of("MALFORMED", "TOO_LARGE").contains(row.get("reason")))
        .hasSize(3)
        .allSatisfy(row ->
            assertThat(row)
                .containsEntry("project_id", null)
                .containsEntry("event_id", null)
                .containsEntry("outbox_id", null));
    assertThat(rows)
        .filteredOn(row -> "TOO_LARGE".equals(row.get("reason")))
        .singleElement()
        .satisfies(row -> assertThat(row).containsEntry("body_bytes", 1024 * 1024 + 1));
    assertThat(rows)
        .filteredOn(row -> "UNKNOWN_IDENTITY".equals(row.get("reason")))
        .hasSize(2)
        .allSatisfy(row ->
            assertThat(row)
                .containsEntry("project_id", foreignProject)
                .containsEntry("event_id", event)
                .containsEntry("outbox_id", UUID.fromString(messageId)));
    assertThat(rows)
        .filteredOn(row -> "METADATA_MISMATCH".equals(row.get("reason")))
        .singleElement()
        .satisfies(row -> assertThat(row).containsEntry("project_id", project));
    awaitRejectionCount(FanoutRejection.Reason.MALFORMED, 2);
    awaitRejectionCount(FanoutRejection.Reason.UNKNOWN_IDENTITY, 2);
    // Then: no payload, broker body or SQL in the rows or in the consumer's log lines
    List<String> markers = List.of("trusted", "not json", "endpointId", "test.wrong", "SELECT");
    for (Map<String, Object> row : rows)
      for (Object value : row.values()) assertThat(String.valueOf(value)).doesNotContain(markers);
    assertThat(consumerLogs.list)
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line.getFormattedMessage()).doesNotContain(markers));
  }

  @Test
  void failedMaterializationRollsBackDeliveriesCyclesAndMarker() {
    UUID event = event();
    endpoint(project, "test.created", true, false);
    // Simulate a database invariant failure after the set-based delivery/cycle INSERT.
    jdbc.execute(
        "ALTER TABLE event_fanouts ADD CONSTRAINT test_reject_marker CHECK (recipient_count<0)");
    try {
      assertThatThrownBy(() -> service.process(parser.parse(notification(event))))
          .isInstanceOf(DataIntegrityViolationException.class);
      assertThat(count("deliveries")).isZero();
      assertThat(count("delivery_cycles")).isZero();
      assertThat(count("event_fanouts")).isZero();
    } finally {
      jdbc.execute("ALTER TABLE event_fanouts DROP CONSTRAINT test_reject_marker");
    }
    service.process(parser.parse(notification(event)));
    assertThat(count("deliveries")).isEqualTo(1);
  }

  @Test
  void refusesOversizedLegacyProjectWithoutPartialFanout() {
    UUID event = event();
    jdbc.update(
        """
        WITH e AS (INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version)
          SELECT gen_random_uuid(),?,'https://8.8.8.8/legacy/' || n,'synthetic',?,'v1' FROM generate_series(1,1001) n RETURNING id)
        INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type) SELECT gen_random_uuid(),id,'test.created' FROM e
        """,
        project,
        new byte[12]);
    assertThatThrownBy(() -> service.process(parser.parse(notification(event))))
        .isInstanceOf(IllegalStateException.class);
    assertThat(count("deliveries")).isZero();
    assertThat(count("delivery_cycles")).isZero();
    assertThat(count("event_fanouts")).isZero();
  }

  @Test
  void rejectsEventsBeforeReviewedCutoffWithoutCreatingSuppressionMarkers() {
    UUID event = event();
    Message message = notification(event);
    jdbc.update(
        "UPDATE events SET created_at='1999-01-01T00:00:00Z' WHERE project_id=? AND id=?",
        project,
        event);
    // A version 1 body names the old creation time; the version 2 body is checked against the row
    var old = (ObjectNode) mapper.readTree(legacyNotification(event).getBody());
    assertThat(old.path("createdAt").asString()).isEqualTo("1999-01-01T00:00:00Z");
    for (Message historical :
        List.of(
            new Message(mapper.writeValueAsBytes(old), message.getMessageProperties()), message))
      assertThatThrownBy(() -> service.process(parser.parse(historical)))
          .isInstanceOf(RejectedNotification.class)
          .hasMessage("HISTORICAL_EVENT");
    assertThat(count("event_fanouts")).isZero();
  }

  /** Field for field the message record the producer serialized before Release B. */
  private record LegacyEnvelope(
      UUID eventId, UUID projectId, String eventType, JsonNode data, Instant createdAt) {}
}
