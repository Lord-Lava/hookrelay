package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The documented {@code 413}, {@code 500} and {@code 503} of every console operation (step A.2 of
 * {@code docs/AUTH_PLAN.md}, F), each called with a valid token: the body cap applies before the
 * token is checked; an unexpected database fault after authentication is the generic problem with
 * the console's {@code Cache-Control: no-store}; an exhausted connection pool is the database 503.
 * The pool is the smallest the connection budget accepts, with Hikari's shortest timeout, as in
 * {@code PoolExhaustionHttpIntegrationTest}; the fault is a renamed {@code users} table in this
 * context's own database, as in {@code UnexpectedFaultHttpIntegrationTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleFailureHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int POOL_SIZE = 10;
  private static final int CONNECTION_TIMEOUT_MS = 250;
  private static final int BODY_CAP = 270_336;
  private static final List<String> LEAKS =
      List.of(
          "Exception", "SQL", "relation", "users_a2_fault", "org.springframework", "com.hookrelay");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("spring.datasource.hikari.maximum-pool-size", () -> POOL_SIZE);
    registry.add("spring.datasource.hikari.connection-timeout", () -> CONNECTION_TIMEOUT_MS);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HikariDataSource dataSource;
  private final List<Connection> held = new ArrayList<>();
  private HttpClient client;
  private URI base;

  @BeforeEach
  void openClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    base = URI.create("http://localhost:" + port + "/");
  }

  @AfterEach
  void restore() throws SQLException {
    for (Connection connection : held) {
      connection.close();
    }
    held.clear();
    client.close();
    jdbc.execute("ALTER TABLE IF EXISTS users_a2_fault RENAME TO users");
    jdbc.execute("TRUNCATE users CASCADE");
  }

  // ==================== EVERY CONSOLE OPERATION ====================

  @Test
  void givenOversizedBody_whenCallingEveryConsoleRoute_then413Documented() throws Exception {
    // Given: a body one byte over the cap and a valid token
    byte[] oversized = new byte[BODY_CAP + 1];
    Arrays.fill(oversized, (byte) 'a');
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: the cap applies to console requests too, before the token is checked
    for (Operation operation : operations) {
      HttpResponse<String> response =
          send(
              ContractRequests.request(
                      base, operation, UUID.randomUUID(), null, oversized, "application/json")
                  .header("Authorization", "Bearer " + OIDC.token().sign()));
      OpenApiContract.expect(response, 413);
      OpenApiContract.expectExample(response, "PayloadTooLarge");
    }
    assertThat(operations).isNotEmpty();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
  }

  @Test
  void givenUnexpectedFailure_whenCallingEveryConsoleRoute_then500Documented() throws Exception {
    // Given: the users table is gone after a valid token's authentication
    jdbc.execute("ALTER TABLE users RENAME TO users_a2_fault");
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: the documented generic problem, without internals
    for (Operation operation : operations) {
      HttpResponse<String> response = send(authorized(operation));
      OpenApiContract.expect(response, 500);
      OpenApiContract.expectExample(response, "ConsoleInternalError");
      assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
      for (String leak : LEAKS) {
        assertThat(response.body()).as("%s", operation).doesNotContain(leak);
      }
    }
    assertThat(operations).isNotEmpty();
  }

  @Test
  void givenDatabaseUnavailable_whenCallingEveryConsoleRoute_then503Documented() throws Exception {
    // Given: every pooled connection is taken
    assertThat(dataSource.getMaximumPoolSize()).isEqualTo(POOL_SIZE);
    for (int index = 0; index < POOL_SIZE; index++) {
      held.add(dataSource.getConnection());
    }
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: the database 503 with Retry-After, never a 401 or 500
    for (Operation operation : operations) {
      HttpResponse<String> response = send(authorized(operation));
      OpenApiContract.expect(response, 503);
      OpenApiContract.expectExample(response, "ServiceUnavailable");
      assertThat(response.headers().firstValue("Retry-After")).as("%s", operation).hasValue("2");
      assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    }
    assertThat(operations).isNotEmpty();
  }

  // ==================== HELPERS ====================

  private HttpRequest.Builder authorized(Operation operation) {
    String body = ContractRequests.body(operation);
    return ContractRequests.request(
            base,
            operation,
            UUID.randomUUID(),
            null,
            body == null ? null : body.getBytes(StandardCharsets.UTF_8),
            "application/json")
        .header("Authorization", "Bearer " + OIDC.token().sign());
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
