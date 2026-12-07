package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * With {@code hookrelay.console.enabled=false} (the default) the application behaves as before step
 * A.2 of {@code docs/AUTH_PLAN.md} on console paths: they are ordinary paths that need an API key,
 * and with a key they are unknown (404), because no console bean exists; no console handler can run
 * with an API-key tenant. Console operations are iterated from {@code docs/openapi.yaml}, so later
 * steps' routes join automatically. These answers are the console-disabled ones and therefore not
 * checked against the document, which describes the enabled console.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleDisabledHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  private HttpClient client;
  private URI base;
  private UUID organization;
  private UUID project;
  private String apiKey;

  @BeforeEach
  void seed() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    base = URI.create("http://localhost:" + port + "/");
    organization = UUID.randomUUID();
    project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    apiKey = "hr_live_" + prefix + "_consoledisabledsecret01";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'console-off')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "console-off-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'off',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Bearer eyJhbGciOiJSUzI1NiJ9.e30.c2lnbmF0dXJl"})
  void givenConsoleDisabled_whenGetMe_then401ApiKeyChallengeAsBefore(String authorization)
      throws Exception {
    // Given: no API key, with or without a bearer token
    HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve("/v1/console/me")).GET();
    if (!authorization.isEmpty()) {
      request.header("Authorization", authorization);
    }

    // When
    HttpResponse<String> response = send(request);

    // Then: the admission filter's 401, exactly as for any other path
    assertThat(response.statusCode()).as(response.body()).isEqualTo(401);
    assertThat(response.headers().allValues("WWW-Authenticate"))
        .containsExactly("ApiKey realm=\"hookrelay\"");
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    assertThat(response.headers().firstValue("X-Frame-Options")).isEmpty();
    assertThat(response.headers().firstValue("X-Content-Type-Options")).isEmpty();
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString()).isEqualTo("about:blank");
    assertThat(problem.path("detail").asString())
        .isEqualTo("A valid X-Api-Key header is required.");
  }

  static Stream<Operation> consoleOperations() {
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);
    assertThat(operations).isNotEmpty();
    return operations.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("consoleOperations")
  void givenConsoleDisabled_whenAnyConsoleRouteWithApiKey_then404AndNoRowChanged(
      Operation operation) throws Exception {
    // Given: a machine request already charged this window (so the limiter row exists), and the
    // row count of every table
    assertThat(send(authorized("/v1/endpoints").GET()).statusCode()).isEqualTo(200);
    Map<String, Integer> before = rowCounts();
    String path =
        operation.path(name -> {
          String lower = name.toLowerCase();
          if (lower.contains("organization")) return organization.toString();
          if (lower.contains("project")) return project.toString();
          if (lower.contains("eventtype")) return "console.test";
          return UUID.randomUUID().toString();
        });

    // When: the console route with the project's API key
    HttpResponse<String> response =
        send(
            authorized(path)
                .header("Content-Type", "application/json")
                .method(
                    operation.httpMethod(),
                    operation.hasRequestBody()
                        ? HttpRequest.BodyPublishers.ofString("{}")
                        : HttpRequest.BodyPublishers.noBody()));

    // Then: the ordinary 404 of an unknown path; nothing was written
    assertThat(response.statusCode()).as("%s -> %s", operation, response.body()).isEqualTo(404);
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString()).isEqualTo("about:blank");
    assertThat(problem.path("detail").asString())
        .isEqualTo("The requested resource does not exist");
    assertThat(response.headers().firstValue("X-Frame-Options")).isEmpty();
    assertThat(rowCounts()).isEqualTo(before);
  }

  // ==================== HELPERS ====================

  /** The number of rows of every table of this context's schema. */
  private Map<String, Integer> rowCounts() {
    Map<String, Integer> counts = new TreeMap<>();
    for (String table :
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables"
                + " WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'",
            String.class)) {
      // The name comes from the catalog, never from input.
      counts.put(
          table, jdbc.queryForObject("SELECT count(*) FROM \"" + table + "\"", Integer.class));
    }
    assertThat(counts).containsKeys("users", "api_keys", "events", "endpoints");
    return counts;
  }

  private HttpRequest.Builder authorized(String path) {
    return HttpRequest.newBuilder(base.resolve(path))
        .timeout(Duration.ofSeconds(20))
        .header("X-Api-Key", apiKey);
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
