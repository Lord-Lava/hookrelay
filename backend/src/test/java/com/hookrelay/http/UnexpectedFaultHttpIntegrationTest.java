package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The documented {@code 500} of every operation (remediation step R7.2): an unexpected,
 * non-transient database failure in any handler is answered with the generic {@code InternalError}
 * problem, never with SQL, table names or exception classes.
 *
 * <p>The fault is real: the tables the handlers read ({@code events}, {@code endpoints}, {@code
 * deliveries}) are renamed in this class's own database (one database per test context), so every
 * operation's first statement fails with PostgreSQL's undefined-table error after admission has
 * succeeded on the untouched {@code api_keys} and {@code project_request_limits}. The tables are
 * renamed back after the test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UnexpectedFaultHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final List<String> TABLES = List.of("events", "endpoints", "deliveries");
  private static final String SUFFIX = "_r72_fault";
  private static final List<String> LEAKS =
      List.of(
          "Exception",
          "SQL",
          "relation",
          "does not exist",
          "_r72_fault",
          "org.springframework",
          "org.postgresql",
          "com.hookrelay");

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  private HttpClient client;
  private String rawKey;

  @BeforeEach
  void seedTenant() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    rawKey = "hr_live_" + prefix + "_unexpectedfaultsecret001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'fault')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "fault-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'fault',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
  }

  @AfterEach
  void restoreTables() {
    client.close();
    for (String table : TABLES) {
      jdbc.execute("ALTER TABLE IF EXISTS " + table + SUFFIX + " RENAME TO " + table);
    }
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== INTERNAL ERROR TESTS ====================

  @Test
  void givenUnexpectedDatabaseFault_whenCallingEveryOperation_then500GenericProblemDocumented()
      throws Exception {
    // Given: the feature tables are gone, the admission tables are intact
    for (String table : TABLES) {
      jdbc.execute("ALTER TABLE " + table + " RENAME TO " + table + SUFFIX);
    }
    URI base = URI.create("http://localhost:" + port + "/");
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.API_KEY);

    // When / Then: every operation answers the documented InternalError example
    for (Operation operation : operations) {
      HttpResponse<String> response =
          client.send(
              ContractRequests.request(base, operation, UUID.randomUUID(), rawKey).build(),
              HttpResponse.BodyHandlers.ofString());
      OpenApiContract.expect(response, 500);
      OpenApiContract.expectExample(response, "InternalError");
      for (String leak : LEAKS) {
        assertThat(response.body()).as("%s", operation).doesNotContain(leak);
      }
    }
    assertThat(operations).hasSize(19);
  }
}
