package com.hookrelay.logging;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Console logs in Spring Boot's Elastic Common Schema format (remediation step R6.2, ADR-022): the
 * default configuration (no profile override) writes one JSON object per line, with the service
 * metadata, and every line a request logs carries its {@code requestId} and, once authenticated,
 * its {@code projectId} from the MDC. No line carries the API key, the signing secret, the
 * signing-key configuration or the destination URL.
 *
 * <p>Only the lines written while each test runs are inspected: lines that spring-test writes
 * before Spring Boot configures logging, when the context is first built, use Logback's default
 * layout and are not application output.
 */
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StructuredLoggingIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String KEY_PREFIX = "logjson";
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);
  private static final String ENDPOINT_URL = "https://8.8.8.8/structured-logging-marker";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;

  @Value("${hookrelay.signing.encryption-key}")
  private String signingKey;

  private HttpClient client;
  private UUID projectId;
  private String apiKey;

  @BeforeEach
  void seedProjectAndApiKey() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organizationId = UUID.randomUUID();
    projectId = UUID.randomUUID();
    apiKey = "hr_live_" + KEY_PREFIX + "_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.update(
        "INSERT INTO organizations(id,name) VALUES (?,'structured-logging')", organizationId);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        projectId,
        organizationId,
        projectId.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'logs',?,?)",
        UUID.randomUUID(),
        projectId,
        KEY_PREFIX,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void releaseApiKeyPrefix() {
    client.close();
    jdbc.update("DELETE FROM api_keys WHERE project_id=? AND key_prefix=?", projectId, KEY_PREFIX);
  }

  // ==================== FORMAT AND CORRELATION TESTS ====================

  @Test
  void
      givenAuthenticatedEventIngestion_whenLogged_thenEcsJsonLineCarriesRequestIdProjectIdAndEventId(
          CapturedOutput output) throws Exception {
    // Given
    int start = output.getOut().length();

    // When
    HttpResponse<String> response =
        post(
            "/v1/events",
            "{\"eventType\":\"logging.checked\",\"data\":{\"probe\":true}}",
            "test-req-001");

    // Then: one ECS line with the request's identifiers in the MDC and the event's as fields
    assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
    String eventId = mapper.readTree(response.body()).path("eventId").asString();
    List<JsonNode> lines = jsonLines(output.getOut().substring(start));
    JsonNode accepted =
        lines.stream()
            .filter(line -> "Event accepted".equals(line.path("message").asString()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no \"Event accepted\" line in " + lines));
    System.out.println("R6.2 sample line: " + accepted);
    assertThat(accepted.path("requestId").asString()).isEqualTo("test-req-001");
    assertThat(accepted.path("projectId").asString()).isEqualTo(projectId.toString());
    assertThat(accepted.path("eventId").asString()).isEqualTo(eventId);
    assertThat(accepted.path("duplicate").asBoolean(true)).isFalse();
    assertThat(accepted.path("payloadBytes").asInt()).isPositive();
    assertThat(accepted.path("log").path("level").asString()).isEqualTo("INFO");
    assertThat(accepted.path("ecs").path("version").asString()).isNotBlank();
    assertThat(accepted.path("service").path("name").asString()).isEqualTo("hookrelay-api");
    assertThat(accepted.path("service").path("environment").asString()).isEqualTo("local");
    assertThat(accepted.path("@timestamp").asString()).isNotBlank();
  }

  @Test
  void givenAnyCapturedLine_whenInspected_thenNoApiKeyOrSecretMaterial(CapturedOutput output)
      throws Exception {
    // Given: an endpoint created (its signing secret is in the response once), an accepted event
    // and an unauthenticated request
    int start = output.getOut().length();
    HttpResponse<String> created =
        post("/v1/endpoints", "{\"url\":\"" + ENDPOINT_URL + "\"}", null);
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    String signingSecret = mapper.readTree(created.body()).path("signingSecret").asString();
    assertThat(signingSecret).startsWith("whsec_");
    assertThat(
            post("/v1/events", "{\"eventType\":\"logging.secret\",\"data\":{}}", null).statusCode())
        .isEqualTo(202);
    HttpRequest anonymous =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/endpoints"))
            .timeout(HTTP_TIMEOUT)
            .header("X-Api-Key", "hr_live_unknown_" + "x".repeat(32))
            .GET()
            .build();
    assertThat(client.send(anonymous, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(401);

    // When
    String captured = output.getOut().substring(start) + output.getErr();

    // Then: every line is ECS JSON, and no line carries credentials, secrets or the URL
    List<JsonNode> lines = jsonLines(output.getOut().substring(start));
    assertThat(lines).isNotEmpty();
    for (JsonNode line : lines) {
      assertThat(line.path("@timestamp").asString()).as(line.toString()).isNotBlank();
      assertThat(line.path("log").path("level").asString()).as(line.toString()).isNotBlank();
      assertThat(line.has("message")).as(line.toString()).isTrue();
      assertThat(line.path("service").path("name").asString()).isEqualTo("hookrelay-api");
    }
    assertThat(captured)
        .doesNotContain(apiKey)
        .doesNotContain("hr_live_unknown_")
        .doesNotContain(signingSecret)
        .doesNotContain(signingSecret.substring("whsec_".length()))
        .doesNotContain(signingKey)
        .doesNotContain(ENDPOINT_URL)
        .doesNotContain("structured-logging-marker");
  }

  // ==================== HELPERS ====================

  /** Parses every non-empty line as JSON; a line that is not JSON fails the test. */
  private List<JsonNode> jsonLines(String text) {
    return text.lines()
        .filter(line -> !line.isBlank())
        .filter(line -> !line.startsWith("R6.2 sample line: "))
        .map(line -> {
          assertThat(line).as("console line").startsWith("{");
          return mapper.readTree(line);
        })
        .toList();
  }

  private HttpResponse<String> post(String path, String body, String requestId)
      throws IOException, InterruptedException {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(HTTP_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("X-Api-Key", apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (requestId != null) {
      builder.header("X-Request-Id", requestId);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }
}
