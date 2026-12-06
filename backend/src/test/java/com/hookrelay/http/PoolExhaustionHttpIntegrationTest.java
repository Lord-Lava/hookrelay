package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.api.ApiExceptionHandler;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Connection-pool exhaustion on the admission path (audit M-32), over real HTTP against real
 * PostgreSQL.
 *
 * <p>The test holds every connection of the Hikari pool, so the admission filter's API-key lookup
 * cannot obtain one. The pool has {@value #POOL_SIZE} connections, the smallest size the connection
 * budget accepts for this context (6 scheduler threads + 4 web floor; outbox, fan-out and
 * dispatcher are off), and a {@value #CONNECTION_TIMEOUT_MS} ms connection timeout, Hikari's
 * minimum.
 *
 * <p>The controller path cannot be exhausted deterministically over HTTP (the filter's statements
 * run first and release their connections), so its test reproduces the failure a
 * {@code @Transactional} service raises on the real transaction manager and hands it to the real
 * {@link ApiExceptionHandler} bean; the handler's routing is covered by {@code
 * ApiExceptionHandlerTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PoolExhaustionHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final int POOL_SIZE = 10;
  private static final int CONNECTION_TIMEOUT_MS = 250;
  private static final String KEY = "hr_live_poolexh_abcdefghijklmnopqrstuvwx";
  private static final String EVENT = "{\"eventType\":\"pool.exhausted\",\"data\":{\"n\":1}}";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> POOL_SIZE);
    registry.add("spring.datasource.hikari.connection-timeout", () -> CONNECTION_TIMEOUT_MS);
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HikariDataSource dataSource;
  @Autowired private ObjectMapper mapper;
  @Autowired private EventIngestionService ingestion;
  @Autowired private ApiExceptionHandler exceptionHandler;

  private final List<Connection> held = new ArrayList<>();
  private HttpClient client;
  private UUID project;

  @BeforeEach
  void seedProjectAndKey() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    jdbc.update("DELETE FROM api_keys WHERE key_prefix = 'poolexh'");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'pool-test')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        project.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'test','poolexh',?)",
        UUID.randomUUID(),
        project,
        ApiKeyAuthService.sha256(KEY));
  }

  @AfterEach
  void releaseConnections() throws SQLException {
    releaseHeldConnections();
    client.close();
  }

  // ==================== FILTER PATH TESTS ====================

  @Test
  void givenPoolExhaustedDuringAuthentication_whenRequest_then503WithRetryAfterProblem()
      throws Exception {
    // Given
    holdEveryConnection();

    // When
    long started = System.nanoTime();
    HttpResponse<String> response = postEvent();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

    // Then
    OpenApiContract.expect(response, 503);
    OpenApiContract.expectExample(response, "ServiceUnavailable");
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("status").asInt()).isEqualTo(503);
    assertThat(problem.path("title").asString()).isEqualTo("Service Unavailable");
    assertThat(problem.path("type").asString()).isEqualTo("about:blank");
    assertThat(problem.path("detail").asString()).isEqualTo("Database is temporarily unavailable");
    assertThat(problem.path("timestamp").asString()).isNotBlank();
    assertThat(response.body())
        .doesNotContain(
            "SELECT",
            "api_keys",
            "Hikari",
            "Connection is not available",
            "jdbc:",
            "postgres",
            "Exception",
            "trace");
    assertThat(elapsed).isLessThan(Duration.ofSeconds(3));
  }

  @Test
  void givenPoolReleasedAfterExhaustion_whenSameRequestRetried_thenAccepted() throws Exception {
    // Given
    holdEveryConnection();
    OpenApiContract.expect(postEvent(), 503);
    releaseHeldConnections();

    // When
    HttpResponse<String> response = postEvent();

    // Then
    OpenApiContract.expect(response, 202);
    assertThat(mapper.readTree(response.body()).path("status").asString()).isEqualTo("ACCEPTED");
  }

  /**
   * The documented {@code 503} of every operation (remediation step R7.2): admission needs the
   * database before routing, so an exhausted pool answers every operation of {@code
   * docs/openapi.yaml} with the {@code ServiceUnavailable} problem and its headers.
   */
  @Test
  void givenPoolExhausted_whenCallingEveryOperation_then503ServiceUnavailableDocumented()
      throws Exception {
    // Given
    holdEveryConnection();
    URI base = URI.create("http://localhost:" + port + "/");
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.API_KEY);

    // When / Then
    for (Operation operation : operations) {
      HttpResponse<String> response =
          client.send(
              ContractRequests.request(base, operation, UUID.randomUUID(), KEY).build(),
              HttpResponse.BodyHandlers.ofString());
      OpenApiContract.expect(response, 503);
      OpenApiContract.expectExample(response, "ServiceUnavailable");
      assertThat(response.headers().firstValue("Retry-After")).as("%s", operation).hasValue("2");
    }
    assertThat(operations).hasSize(19);
  }

  // ==================== CONTROLLER PATH TESTS ====================

  @Test
  void givenPoolExhausted_whenTransactionalIngestionStarts_thenHandlerAnswers503WithRetryAfter()
      throws Exception {
    // Given: the controller path's failure, reproduced on the real transaction manager
    CreateEventRequest request =
        new CreateEventRequest("pool.exhausted", mapper.readTree("{\"n\":1}"));
    holdEveryConnection();

    // When
    Throwable failure = catchThrowable(() -> ingestion.accept(project, request, null));
    ResponseEntity<?> response =
        exceptionHandler.handleCannotCreateTransaction(
            (CannotCreateTransactionException) failure,
            new ServletWebRequest(new MockHttpServletRequest()));

    // Then
    assertThat(failure)
        .isInstanceOf(CannotCreateTransactionException.class)
        .hasCauseInstanceOf(SQLTransientConnectionException.class);
    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
    assertThat(response.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getBody())
        .isInstanceOfSatisfying(
            ProblemDetail.class,
            problem ->
                assertThat(problem.getDetail()).isEqualTo("Database is temporarily unavailable"));
  }

  // ==================== HELPERS ====================

  private void holdEveryConnection() throws SQLException {
    assertThat(dataSource.getMaximumPoolSize()).isEqualTo(POOL_SIZE);
    assertThat(dataSource.getConnectionTimeout()).isEqualTo(CONNECTION_TIMEOUT_MS);
    for (int index = 0; index < POOL_SIZE; index++) {
      held.add(dataSource.getConnection());
    }
  }

  private void releaseHeldConnections() throws SQLException {
    for (Connection connection : held) {
      connection.close();
    }
    held.clear();
  }

  private HttpResponse<String> postEvent() throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/events"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("X-Api-Key", KEY)
            .POST(HttpRequest.BodyPublishers.ofString(EVENT))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
