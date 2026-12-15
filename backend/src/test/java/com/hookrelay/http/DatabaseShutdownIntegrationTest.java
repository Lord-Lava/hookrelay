package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.hookrelay.api.ApiExceptionHandler;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.DatabaseUnavailability;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Requests and transactions whose PostgreSQL session is ended by the server (defect
 * R9.2-GD2-DB-TRANSITION, game day 2 criterion 3).
 *
 * <p>{@code docker compose stop postgres} is a fast shutdown: the server ends every session with
 * {@code FATAL 57P01 terminating connection due to administrator command} and refuses new ones with
 * {@code 57P03}. {@code pg_terminate_backend} ends one session in exactly the same way, so these
 * tests end the request's own session at a chosen point: while its statement waits for a row lock
 * that a connection outside the pool holds (visible in {@code pg_stat_activity}), between two
 * statements of a transaction, and just before {@code COMMIT}. {@code 57P02} (crash shutdown) and
 * {@code 57P03} (cannot connect now) are raised by the server with {@code RAISE ... USING ERRCODE},
 * which pgjdbc and HikariCP treat like the real ones (HikariCP evicts the connection on all three).
 *
 * <p>A session ended before {@code COMMIT} committed nothing, so the request is answered with the
 * database 503 and {@code Retry-After}. A session ended while its {@code COMMIT} is in flight
 * leaves the outcome unknown and is answered 500 (components.responses.ServiceUnavailable).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DatabaseShutdownIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(15);
  private static final String KEY = "hr_live_dbstop_abcdefghijklmnopqrstuvwxy";
  private static final String EVENT = "{\"eventType\":\"database.shutdown\",\"data\":{\"n\":1}}";

  /** Milliseconds {@code pg_terminate_backend} waits for the session to end. */
  private static final int TERMINATION_WAIT_MILLIS = 5_000;

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ApiExceptionHandler exceptionHandler;
  @Autowired private ObjectMapper mapper;

  @Value("${spring.datasource.url}")
  private String databaseUrl;

  @Value("${spring.datasource.username}")
  private String databaseUser;

  @Value("${spring.datasource.password}")
  private String databasePassword;

  private HttpClient client;
  private UUID project;

  @BeforeEach
  void seedProjectKeyAndRateLimitRow() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    jdbc.update("DELETE FROM api_keys WHERE key_prefix = 'dbstop'");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'db-shutdown')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        project.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'test','dbstop',?)",
        UUID.randomUUID(),
        project,
        ApiKeyAuthService.sha256(KEY));
    jdbc.update(
        "INSERT INTO project_request_limits(project_id,window_end,requests)"
            + " VALUES (?, now() + interval '1 hour', 1)",
        project);
  }

  @AfterEach
  void closeClient() {
    client.close();
  }

  // ==================== HTTP TESTS ====================

  @Test
  void givenIngestionWaitingInStatement_whenServerTerminatesSession_then503AndNoEventStored()
      throws Exception {
    // Given: the project row is locked outside the pool, so the ingestion INSERT's foreign-key
    // check waits inside the ingestion transaction
    String idempotencyKey = "shutdown-" + UUID.randomUUID();
    HttpResponse<String> response;
    try (Connection lockHolder = outsideConnection()) {
      lockHolder.setAutoCommit(false);
      lock(lockHolder, "SELECT 1 FROM projects WHERE id = ? FOR UPDATE");
      CompletableFuture<HttpResponse<String>> pending =
          client.sendAsync(eventRequest(idempotencyKey), HttpResponse.BodyHandlers.ofString());
      int waiter = waitingSession("%INSERT INTO events%");

      // When: the server ends that session (SQLSTATE 57P01, as in a fast shutdown)
      terminateFromOutside(waiter);
      response = pending.get(RESPONSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      lockHolder.rollback();
    }

    // Then: the database 503 with Retry-After, and the event was not stored
    expectDatabaseUnavailable(response);
    assertThat(storedEvents(idempotencyKey)).isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ?", Long.class, project))
        .isZero();

    // When: the client sends the request again with the same Idempotency-Key, as the 503 says
    HttpResponse<String> retry =
        client.send(eventRequest(idempotencyKey), HttpResponse.BodyHandlers.ofString());

    // Then: it is accepted as a new event, stored once
    OpenApiContract.expect(retry, 202);
    assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("false");
    assertThat(storedEvents(idempotencyKey)).isOne();
  }

  @Test
  void givenAdmissionWaitingInStatement_whenServerTerminatesSession_then503Problem()
      throws Exception {
    // Given: the project's rate-limit row is locked, so admission waits inside its UPSERT
    HttpResponse<String> response;
    try (Connection lockHolder = outsideConnection()) {
      lockHolder.setAutoCommit(false);
      lock(lockHolder, "SELECT 1 FROM project_request_limits WHERE project_id = ? FOR UPDATE");
      CompletableFuture<HttpResponse<String>> pending =
          client.sendAsync(eventRequest(null), HttpResponse.BodyHandlers.ofString());
      int waiter = waitingSession("%project_request_limits%");

      // When: the server ends that session
      terminateFromOutside(waiter);
      response = pending.get(RESPONSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      lockHolder.rollback();
    }

    // Then
    expectDatabaseUnavailable(response);
  }

  // ==================== EXCEPTION CHAIN TESTS ====================

  @Test
  void givenTransactionSessionTerminatedBetweenStatements_whenNextStatementRuns_then503() {
    // Given: a transaction
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);

    // When: the server ends its session while it is idle in transaction, and the next statement
    // runs
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                transactions.executeWithoutResult(status -> {
                  terminateFromOutside(
                      jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                  jdbc.queryForObject("SELECT 1", Integer.class);
                }));

    // Then: the statement fails with 57P01; the rollback on the evicted connection fails too and
    // replaces it, keeping it as the application exception. Nothing was committed: a 503
    assertThat(failure).as(causeClasses(failure)).isInstanceOf(TransactionSystemException.class);
    assertThat(sqlState(failure)).as(causeClasses(failure)).isEqualTo("none");
    Throwable statementFailure = ((TransactionSystemException) failure).getApplicationException();
    assertThat(statementFailure)
        .as(causeClasses(failure))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(sqlState(statementFailure)).isEqualTo("57P01");
    assertThat(DatabaseUnavailability.isTemporary(failure)).isTrue();
    assertThat(handled(failure)).isEqualTo(503);
    assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
  }

  @Test
  void givenPooledSessionTerminatedWhileIdle_whenAutocommitStatementRuns_then503()
      throws SQLException {
    // Given: a pooled connection whose session the server ends while it is idle, as a fast
    // shutdown does to every connection the pool holds
    RuntimeException failure;
    try (Connection pooled = dataSource.getConnection()) {
      JdbcTemplate statements = new JdbcTemplate(new SingleConnectionDataSource(pooled, true));
      terminateFromOutside(statements.queryForObject("SELECT pg_backend_pid()", Integer.class));

      // When: the next statement runs on it, outside a transaction (as admission's statements do)
      failure =
          assertThrows(
              RuntimeException.class, () -> statements.queryForObject("SELECT 1", Integer.class));
    }

    // Then
    assertThat(failure)
        .as(causeClasses(failure))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(sqlState(failure)).isEqualTo("57P01");
    assertThat(DatabaseUnavailability.isTemporary(failure)).isTrue();
    assertThat(handled(failure)).isEqualTo(503);
  }

  @ParameterizedTest
  @ValueSource(strings = {"57P01", "57P02", "57P03"})
  void givenServerShutdownStateInTransaction_whenStatementFails_then503(String sqlState) {
    // Given: a transaction whose statement the server fails with a shutdown SQLSTATE
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);

    // When
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                transactions.executeWithoutResult(status -> {
                  jdbc.queryForObject("SELECT 1", Integer.class);
                  raise(jdbc, sqlState);
                }));

    // Then: HikariCP evicts the connection, the rollback fails and keeps the statement failure
    assertThat(failure).as(causeClasses(failure)).isInstanceOf(TransactionSystemException.class);
    assertThat(sqlState(((TransactionSystemException) failure).getApplicationException()))
        .isEqualTo(sqlState);
    assertThat(DatabaseUnavailability.isTemporary(failure)).isTrue();
    assertThat(handled(failure)).isEqualTo(503);
  }

  @ParameterizedTest
  @ValueSource(strings = {"57P01", "57P02", "57P03"})
  void givenServerShutdownStateOutsideTransaction_whenStatementFails_then503(String sqlState) {
    // Given: an autocommit statement that the server fails with a shutdown SQLSTATE

    // When
    RuntimeException failure = assertThrows(RuntimeException.class, () -> raise(jdbc, sqlState));

    // Then
    assertThat(failure)
        .as(causeClasses(failure))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(sqlState(failure)).isEqualTo(sqlState);
    assertThat(DatabaseUnavailability.isTemporary(failure)).isTrue();
    assertThat(handled(failure)).isEqualTo(503);
  }

  @Test
  void givenSessionTerminatedBeforeCommit_whenCommitFails_thenOutcomeUnknownAnd500() {
    // Given: a transaction with a write whose session the server ends just before COMMIT
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    UUID organization = UUID.randomUUID();
    AtomicInteger session = new AtomicInteger();

    // When
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                transactions.executeWithoutResult(status -> {
                  session.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                  jdbc.update(
                      "INSERT INTO organizations (id, name) VALUES (?, ?)",
                      organization,
                      "terminated-commit");
                  TransactionSynchronizationManager.registerSynchronization(
                      new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                          terminateFromOutside(session.get());
                        }
                      });
                }));

    // Then: the COMMIT fails and the rollback after it fails on the evicted connection, replacing
    // the commit failure without keeping it. A client cannot tell this from a COMMIT the server
    // applied before ending the session, so the outcome is unknown: 500, never 503
    assertThat(failure).as(causeClasses(failure)).isInstanceOf(TransactionSystemException.class);
    assertThat(sqlState(failure)).as(causeClasses(failure)).isEqualTo("none");
    assertThat(((TransactionSystemException) failure).getApplicationException()).isNull();
    assertThat(DatabaseUnavailability.isTemporary(failure)).isFalse();
    assertThat(handled(failure)).isEqualTo(500);
    // Here the session ended before the COMMIT reached the server, so nothing was committed
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organizations WHERE id = ?", Long.class, organization))
        .isZero();
  }

  // ==================== HELPERS ====================

  private void expectDatabaseUnavailable(HttpResponse<String> response) {
    OpenApiContract.expect(response, 503);
    OpenApiContract.expectExample(response, "ServiceUnavailable");
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("detail").asString()).isEqualTo("Database is temporarily unavailable");
    assertThat(response.body())
        .doesNotContain(
            "SQL", "57P01", "PSQLException", "Exception", "postgresql", "localhost", "\tat ");
  }

  private int handled(RuntimeException failure) {
    ResponseEntity<?> response =
        exceptionHandler.handleConnectionLost(
            failure, new ServletWebRequest(new MockHttpServletRequest()));
    return response.getStatusCode().value();
  }

  private HttpRequest eventRequest(String idempotencyKey) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(RESPONSE_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("X-Api-Key", KEY)
            .POST(HttpRequest.BodyPublishers.ofString(EVENT));
    if (idempotencyKey != null) {
      request.header("Idempotency-Key", idempotencyKey);
    }
    return request.build();
  }

  private long storedEvents(String idempotencyKey) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM events WHERE project_id = ? AND idempotency_key = ?",
        Long.class,
        project,
        idempotencyKey);
  }

  private Connection outsideConnection() throws SQLException {
    return DriverManager.getConnection(databaseUrl, databaseUser, databasePassword);
  }

  private void lock(Connection connection, String sql) throws SQLException {
    try (PreparedStatement lock = connection.prepareStatement(sql)) {
      lock.setObject(1, project);
      try (ResultSet locked = lock.executeQuery()) {
        assertThat(locked.next()).isTrue();
      }
    }
  }

  /**
   * The PID of the one session of this database that waits for a lock in {@code query}. Each probe
   * runs on a new autocommit connection: within a transaction, PostgreSQL answers {@code
   * pg_stat_activity} from the snapshot it took at the transaction's first read.
   */
  private int waitingSession(String query) {
    AtomicInteger pid = new AtomicInteger();
    Poll.until(
        Duration.ofSeconds(10),
        Poll.DEFAULT_INTERVAL,
        "a session waiting for the lock in " + query,
        () -> {
          try (Connection observer = outsideConnection();
              PreparedStatement waiters =
                  observer.prepareStatement(
                      "SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                          + " AND wait_event_type = 'Lock' AND query LIKE ?")) {
            waiters.setString(1, query);
            try (ResultSet found = waiters.executeQuery()) {
              if (!found.next()) {
                return false;
              }
              pid.set(found.getInt(1));
              return !found.next();
            }
          } catch (SQLException probeFailure) {
            throw new IllegalStateException("Lock-wait probe failed", probeFailure);
          }
        });
    return pid.get();
  }

  /** Ends session {@code pid} as a fast shutdown does and waits until it has ended. */
  private static void terminate(Connection connection, int pid) throws SQLException {
    try (PreparedStatement terminate =
        connection.prepareStatement("SELECT pg_terminate_backend(?, ?)")) {
      terminate.setInt(1, pid);
      terminate.setLong(2, TERMINATION_WAIT_MILLIS);
      try (ResultSet terminated = terminate.executeQuery()) {
        assertThat(terminated.next()).isTrue();
        assertThat(terminated.getBoolean(1)).as("session %s ended", pid).isTrue();
      }
    }
  }

  private void terminateFromOutside(int pid) {
    try (Connection outside = outsideConnection()) {
      terminate(outside, pid);
    } catch (SQLException failure) {
      throw new IllegalStateException("Session termination failed", failure);
    }
  }

  /** Fails a statement on the server with {@code sqlState}, a literal of this class's tests. */
  private static void raise(JdbcTemplate statements, String sqlState) {
    assertThat(sqlState).matches("57P0[1-3]");
    statements.execute(
        "DO $$ BEGIN RAISE EXCEPTION 'synthetic server shutdown' USING ERRCODE = '"
            + sqlState
            + "'; END $$");
  }

  /** The class names of the cause chain; never messages, which can carry SQL or host names. */
  private static String causeClasses(Throwable failure) {
    StringBuilder chain = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      chain.append(chain.isEmpty() ? "" : " <- ").append(cause.getClass().getName());
      if (cause instanceof SQLException sql) {
        chain.append('(').append(sql.getSQLState()).append(')');
      }
    }
    return chain.toString();
  }

  /** The SQLSTATE of the first {@link SQLException} in the cause chain, or {@code none}. */
  private static String sqlState(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return "none";
  }
}
