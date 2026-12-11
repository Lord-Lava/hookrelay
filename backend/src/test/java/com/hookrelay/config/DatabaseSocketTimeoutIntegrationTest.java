package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hookrelay.api.ApiExceptionHandler;
import com.hookrelay.common.DatabaseUnavailability;
import com.hookrelay.delivery.messaging.FanoutConsumer;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.outbox.OutboxPublisher;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.ObjectMapper;

/**
 * The pgjdbc socket read timeout of the application pool (defect R9.1-D1, step R3.4 follow-up).
 *
 * <p>The outage is the shared PostgreSQL container frozen with {@code docker pause} ({@link
 * ContainerPause}): the port proxy still accepts TCP, but the server never answers, so a statement
 * already sent on an open connection waits for a reply that does not come. Neither PostgreSQL's
 * {@code statement_timeout} or {@code lock_timeout} (the server is frozen) nor a JDBC query timeout
 * (its cancel request is not answered either) ends that wait; only the driver's {@code
 * socketTimeout} does. The context sets {@code DB_SOCKET_TIMEOUT_SECONDS} to {@link
 * #SOCKET_TIMEOUT} so the tests run in seconds.
 *
 * <p>The fan-out scenario is made deterministic by holding the event's row lock from a connection
 * outside the pool: the listener's fan-out transaction is then provably waiting inside a statement
 * (visible in {@code pg_stat_activity}) when the database freezes, which is the state the R9.1
 * thread dump showed. Without the socket timeout the listener blocks until the database answers
 * again.
 */
class DatabaseSocketTimeoutIntegrationTest extends AbstractHookRelayIntegrationTest {

  /** The test context's socket timeout; longer than the fan-out's 2 s {@code lock_timeout}. */
  private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(3);

  /** Slack for exception handling, the rollback and the consumer's stop after the timeout. */
  private static final Duration MARGIN = Duration.ofSeconds(5);

  private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(60);
  private static final String QUEUE = "hookrelay.events.ingested.v1";
  private static final String DLQ = "hookrelay.events.ingested.dlq";
  private static final String EVENT_TYPE = "socket.timeout.checked";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("DB_SOCKET_TIMEOUT_SECONDS", () -> Long.toString(SOCKET_TIMEOUT.toSeconds()));
    registry.add("hookrelay.outbox.enabled", () -> "true");
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "false");
    registry.add("hookrelay.outbox.poll-interval", () -> "3600000");
    registry.add("hookrelay.fanout.enabled", () -> "true");
    registry.add("hookrelay.fanout.rollout-reviewed", () -> "true");
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private EventIngestionService ingestion;
  @Autowired private ObjectMapper mapper;
  @Autowired private RabbitTemplate rabbit;
  @Autowired private OutboxPublisher publisher;
  @Autowired private FanoutConsumer consumer;
  @Autowired private MeterRegistry meters;
  @Autowired private Flyway flyway;
  @Autowired private ApiExceptionHandler exceptionHandler;

  @Value("${spring.datasource.url}")
  private String databaseUrl;

  @Value("${spring.datasource.username}")
  private String databaseUser;

  @Value("${spring.datasource.password}")
  private String databasePassword;

  private RabbitAdmin admin;

  @BeforeEach
  void stopListenerAndEmptyQueues() {
    consumer.stop();
    admin = new RabbitAdmin(rabbit);
    admin.initialize();
    admin.purgeQueue(QUEUE);
    admin.purgeQueue(DLQ);
  }

  @AfterEach
  void stopListener() {
    consumer.stop();
  }

  // ==================== CONFIGURATION TESTS ====================

  @Test
  void givenSocketTimeoutVariable_whenPoolConnects_thenDriverReadTimeoutIsThatBound()
      throws SQLException {
    // Given: the context's DB_SOCKET_TIMEOUT_SECONDS
    HikariDataSource pool = (HikariDataSource) dataSource;

    // When
    int networkTimeoutMillis;
    try (Connection connection = pool.getConnection()) {
      networkTimeoutMillis = connection.getNetworkTimeout();
    }

    // Then: pgjdbc received socketTimeout and applies it as the socket's read timeout
    assertThat(pool.getDataSourceProperties().getProperty("socketTimeout"))
        .isEqualTo(Long.toString(SOCKET_TIMEOUT.toSeconds()));
    assertThat(networkTimeoutMillis).isEqualTo(SOCKET_TIMEOUT.toMillis());
  }

  @Test
  void givenStartedContext_whenFlywayAndPoolConnect_thenOnlyMigrationConnectionsAreUnbounded()
      throws SQLException {
    // Given: Flyway's data source after the context migrated the database
    DataSource migrations = flyway.getConfiguration().getDataSource();

    // When: a migration connection is taken and returned, then a pool connection is borrowed
    int migrationTimeoutMillis;
    try (Connection connection = migrations.getConnection()) {
      migrationTimeoutMillis = connection.getNetworkTimeout();
    }
    int poolTimeoutMillis;
    try (Connection connection = dataSource.getConnection()) {
      poolTimeoutMillis = connection.getNetworkTimeout();
    }

    // Then: Flyway migrates through the wrapper with the migration bound (0, none), and the pool
    // restores the runtime bound when the migration connection is returned
    assertThat(migrations).isInstanceOf(FlywayMigrationSocketTimeout.MigrationDataSource.class);
    assertThat(migrationTimeoutMillis).isZero();
    assertThat(poolTimeoutMillis).isEqualTo(SOCKET_TIMEOUT.toMillis());
  }

  // ==================== DATABASE HANG TESTS ====================

  @Test
  void
      givenPostgresPausedDuringTransaction_whenNextStatementRuns_thenFailsAsTemporaryUnavailability() {
    // Given: a transaction, which keeps its connection, so the next statement reuses it unchecked
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    AtomicReference<ContainerPause> outage = new AtomicReference<>();
    RuntimeException failure;
    try {
      // When: PostgreSQL stops answering before the transaction's next statement
      failure =
          assertTimeoutPreemptively(
              SOCKET_TIMEOUT.plus(MARGIN),
              () ->
                  assertThrows(
                      RuntimeException.class,
                      () ->
                          transactions.executeWithoutResult(status -> {
                            jdbc.queryForObject("SELECT 1", Integer.class);
                            outage.set(ContainerPause.pause(SharedContainers.postgres()));
                            jdbc.queryForObject("SELECT 1", Integer.class);
                          })),
              "statement on a hung database not failed within the socket timeout");
    } finally {
      ContainerPause pause = outage.get();
      if (pause != null) {
        pause.close();
      }
    }

    // Then: the statement fails with a connection failure (SQLSTATE class 08), which HTTP requests
    // answer as the database 503 with Retry-After. The rollback on the closed connection fails too
    // and replaces it, keeping it as the transaction's application exception.
    Throwable statementFailure =
        failure instanceof TransactionSystemException rollback
                && rollback.getApplicationException() != null
            ? rollback.getApplicationException()
            : failure;
    assertThat(connectionFailureState(statementFailure)).as(causeClasses(failure)).startsWith("08");
    assertThat(DatabaseUnavailability.isTemporary(failure)).isTrue();
    assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
  }

  @Test
  void givenPostgresPausedBeforeCommit_whenCommitReplyIsLost_thenFailureIsNotTemporaryAnd500() {
    // Given: a transaction with a write, whose commit runs after PostgreSQL stops answering
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    AtomicReference<ContainerPause> outage = new AtomicReference<>();
    RuntimeException failure;
    try {
      // When: the COMMIT is sent to the frozen server and its reply never arrives
      failure =
          assertTimeoutPreemptively(
              SOCKET_TIMEOUT.plus(MARGIN),
              () ->
                  assertThrows(
                      RuntimeException.class,
                      () ->
                          transactions.executeWithoutResult(status -> {
                            jdbc.update(
                                "INSERT INTO organizations (id, name) VALUES (?, ?)",
                                UUID.randomUUID(),
                                "lost-commit");
                            TransactionSynchronizationManager.registerSynchronization(
                                new TransactionSynchronization() {
                                  @Override
                                  public void beforeCommit(boolean readOnly) {
                                    outage.set(ContainerPause.pause(SharedContainers.postgres()));
                                  }
                                });
                          })),
              "commit on a hung database not failed within the socket timeout");
    } finally {
      ContainerPause pause = outage.get();
      if (pause != null) {
        pause.close();
      }
    }

    // Then: the rollback after the failed commit fails on the closed connection and replaces the
    // commit failure without keeping it; the outcome is unknown (the server may have applied the
    // COMMIT), so it is not a temporary unavailability and HTTP answers 500, never 503. The fan-out
    // consumer pauses on it (TransactionSystemException is infrastructure,
    // EventNotificationParserTest)
    assertThat(failure).as(causeClasses(failure)).isInstanceOf(TransactionSystemException.class);
    assertThat(((TransactionSystemException) failure).getApplicationException()).isNull();
    assertThat(DatabaseUnavailability.isTemporary(failure)).isFalse();
    ResponseEntity<?> response =
        exceptionHandler.handleConnectionLost(
            failure, new ServletWebRequest(new MockHttpServletRequest()));
    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
  }

  @Test
  void
      givenPostgresPausedWhileFanoutWaitsInStatement_whenSocketTimeoutExpires_thenConsumerPausesWithoutRejectAndFansOutOnce()
          throws SQLException {
    // Given: a published notification of an event with one recipient, waiting in the queue
    UUID project = project();
    subscribedEndpoint(project);
    UUID event =
        ingestion
            .accept(
                project,
                new CreateEventRequest(EVENT_TYPE, mapper.readTree("{\"synthetic\":true}")),
                null)
            .eventId();
    assertThat(publisher.publishPendingMessages()).isEqualTo(1);
    Poll.untilEquals(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "notification queued",
        1,
        () -> ready(QUEUE));
    double transientBefore = fanoutOutcome("transient_failure");
    double rejectedBefore = fanoutOutcome("rejected");
    double requeuedBefore = fanoutOutcome("contention_requeued");
    double createdBefore = fanoutOutcome("created");

    try (Connection lockHolder =
        DriverManager.getConnection(databaseUrl, databaseUser, databasePassword)) {
      // Given: the event's row lock is held outside the pool, so the fan-out waits inside a
      // statement
      lockHolder.setAutoCommit(false);
      lockEvent(lockHolder, project, event);
      consumer.start();
      Poll.until(
          Duration.ofSeconds(10),
          Poll.DEFAULT_INTERVAL,
          "fan-out transaction waiting for the event's row lock",
          () -> lockWaiters(lockHolder) >= 1);

      try (ContainerPause _ = ContainerPause.pause(SharedContainers.postgres())) {
        // When: PostgreSQL stops answering while that statement waits for its reply
        // Then: the read times out, the failure is infrastructure and the consumer pauses within
        // the
        // socket timeout, without rejecting, dead-lettering or fanning out the notification
        Poll.until(
            SOCKET_TIMEOUT.plus(MARGIN),
            Poll.DEFAULT_INTERVAL,
            "fan-out consumer paused on the database hang",
            () -> fanoutOutcome("transient_failure") > transientBefore);
        assertThat(fanoutOutcome("rejected")).isEqualTo(rejectedBefore);
        assertThat(fanoutOutcome("created")).isEqualTo(createdBefore);
        // Not the lock_timeout path: had it fired before the pause, the message would have been
        // requeued as contention instead of pausing the consumer
        assertThat(fanoutOutcome("contention_requeued")).isEqualTo(requeuedBefore);
        assertThat(ready(DLQ)).isZero();
      } finally {
        // The database answers again (the pause is closed first); release the row lock at once
        lockHolder.rollback();
      }
    }

    // When: PostgreSQL answers again
    // Then: the consumer resumes on its own and fans the event out exactly once
    Poll.until(
        RECOVERY_TIMEOUT,
        Duration.ofMillis(200),
        "delivery created after the database hang",
        () -> rows("deliveries", project) == 1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM event_fanouts WHERE project_id = ? AND event_id = ?",
                Long.class,
                project,
                event))
        .isEqualTo(1);
    assertThat(rows("fanout_rejections", project)).isZero();
    Poll.untilEquals(
        Duration.ofSeconds(10), Poll.DEFAULT_INTERVAL, "queue drained", 0, () -> ready(QUEUE));
    assertThat(ready(DLQ)).isZero();
    Poll.untilEquals(
        RECOVERY_TIMEOUT,
        Poll.DEFAULT_INTERVAL,
        "one fan-out creation recorded after recovery",
        1.0,
        () -> fanoutOutcome("created") - createdBefore);
    assertThat(fanoutOutcome("rejected")).isEqualTo(rejectedBefore);
  }

  private UUID project() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO organizations (id, name) VALUES (?, ?)", organization, "socket-timeout");
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, ?, 'development')",
        project,
        organization,
        "socket-timeout-" + project);
    return project;
  }

  /** An enabled endpoint subscribed to {@link #EVENT_TYPE}; no dispatcher runs, so never called. */
  private void subscribedEndpoint(UUID project) {
    UUID endpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints (id, project_id, url, signing_secret_ciphertext,
            signing_secret_nonce, signing_secret_key_version, enabled)
        VALUES (?, ?, ?, 'synthetic', ?, 'v1', true)
        """,
        endpoint,
        project,
        "https://8.8.8.8/" + endpoint,
        new byte[12]);
    jdbc.update(
        "INSERT INTO endpoint_subscriptions (id, endpoint_id, event_type) VALUES (?, ?, ?)",
        UUID.randomUUID(),
        endpoint,
        EVENT_TYPE);
  }

  private static void lockEvent(Connection connection, UUID project, UUID event)
      throws SQLException {
    try (PreparedStatement lock =
        connection.prepareStatement(
            "SELECT 1 FROM events WHERE project_id = ? AND id = ? FOR UPDATE")) {
      lock.setObject(1, project);
      lock.setObject(2, event);
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).isTrue();
      }
    }
  }

  /** Sessions of this database, other than {@code connection}'s, waiting for a lock. */
  private static int lockWaiters(Connection connection) {
    try (PreparedStatement waiters =
            connection.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND wait_event_type = 'Lock' AND pid <> pg_backend_pid()");
        ResultSet count = waiters.executeQuery()) {
      count.next();
      return count.getInt(1);
    } catch (SQLException probeFailure) {
      throw new IllegalStateException("Lock-wait probe failed", probeFailure);
    }
  }

  /** Rows of {@code table}, one of this class's literals with a {@code project_id} column. */
  private long rows(String table, UUID project) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE project_id = ?", Long.class, project);
  }

  private int ready(String queue) {
    QueueInformation information = admin.getQueueInfo(queue);
    return information == null ? 0 : Math.toIntExact(information.getMessageCount());
  }

  private double fanoutOutcome(String outcome) {
    Counter counter = meters.find("hookrelay.fanout.messages").tag("outcome", outcome).counter();
    return counter == null ? 0 : counter.count();
  }

  /** The class names of the cause chain; never messages, which can carry SQL or host names. */
  private static String causeClasses(Throwable failure) {
    StringBuilder chain = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      chain.append(chain.isEmpty() ? "" : " <- ").append(cause.getClass().getName());
    }
    return chain.toString();
  }

  /** The SQLSTATE of the first {@link SQLException} in the cause chain, or {@code none}. */
  private static String connectionFailureState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return "none";
  }
}
