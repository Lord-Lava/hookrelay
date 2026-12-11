package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.containers.ContainerPause;
import com.hookrelay.testsupport.containers.SharedContainers;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A machine-API request while PostgreSQL stops answering (defect R9.1-D1), over real HTTP.
 *
 * <p>The request is made to wait inside a statement when the database freezes: the test holds the
 * project's rate-limit row lock from a connection outside the pool, so the admission filter's
 * rate-limit UPSERT waits for it (visible in {@code pg_stat_activity}); then PostgreSQL is paused
 * with {@code docker pause}. Only pgjdbc's {@code socketTimeout} (here {@link #SOCKET_TIMEOUT})
 * ends that wait; the request must then be answered with the database 503, never a stack trace.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DatabaseHangHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(3);
  private static final Duration MARGIN = Duration.ofSeconds(5);
  private static final String KEY = "hr_live_dbhang_abcdefghijklmnopqrstuvwxy";
  private static final String EVENT = "{\"eventType\":\"database.hang\",\"data\":{\"n\":1}}";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("DB_SOCKET_TIMEOUT_SECONDS", () -> Long.toString(SOCKET_TIMEOUT.toSeconds()));
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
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
    jdbc.update("DELETE FROM api_keys WHERE key_prefix = 'dbhang'");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'db-hang')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        project.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'test','dbhang',?)",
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

  // ==================== DATABASE HANG TESTS ====================

  @Test
  void givenPostgresPausedWhileAdmissionWaitsInStatement_whenSocketTimeoutExpires_then503Problem()
      throws Exception {
    HttpResponse<String> response;
    try (Connection lockHolder =
        DriverManager.getConnection(databaseUrl, databaseUser, databasePassword)) {
      // Given: the project's rate-limit row is locked, so admission waits inside its UPSERT
      lockHolder.setAutoCommit(false);
      lockRateLimitRow(lockHolder);
      CompletableFuture<HttpResponse<String>> pending =
          client.sendAsync(eventRequest(), HttpResponse.BodyHandlers.ofString());
      Poll.until(
          Duration.ofSeconds(10),
          Poll.DEFAULT_INTERVAL,
          "admission waiting for the rate-limit row lock",
          () -> lockWaiters(lockHolder) >= 1);

      try (ContainerPause _ = ContainerPause.pause(SharedContainers.postgres())) {
        // When: PostgreSQL stops answering while that statement waits for its reply
        response = pending.get(SOCKET_TIMEOUT.plus(MARGIN).toMillis(), TimeUnit.MILLISECONDS);
      } finally {
        // The database answers again (the pause is closed first); release the row lock
        lockHolder.rollback();
      }
    }

    // Then: the database 503 with Retry-After, and no internal detail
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
            "SQL", "08006", "PSQLException", "Exception", "postgresql", "localhost", "\tat ");
  }

  private HttpRequest eventRequest() {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
        .timeout(Duration.ofSeconds(30))
        .header("Content-Type", "application/json")
        .header("X-Api-Key", KEY)
        .POST(HttpRequest.BodyPublishers.ofString(EVENT))
        .build();
  }

  private void lockRateLimitRow(Connection connection) throws SQLException {
    try (PreparedStatement lock =
        connection.prepareStatement(
            "SELECT 1 FROM project_request_limits WHERE project_id = ? FOR UPDATE")) {
      lock.setObject(1, project);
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
}
