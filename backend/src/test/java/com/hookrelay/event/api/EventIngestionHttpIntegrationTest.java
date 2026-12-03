package com.hookrelay.event.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Numbers in event data over real HTTP (remediation step R5.5; audit M-17, M-19): Spring MVC parses
 * the request with the application's mapper, so floats keep every digit, a body that PostgreSQL's
 * numeric rendering would push over the delivery cap is refused with 413 at ingestion, and a number
 * fan-out could not read back is refused with 400. A NUL byte, which PostgreSQL's jsonb cannot
 * store, is refused with 400 at any depth (remediation step R7.4). Real admission filters,
 * controller and PostgreSQL.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EventIngestionHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;

  private HttpClient client;
  private UUID project;
  private String rawKey;

  @BeforeEach
  void seedTenant() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    rawKey = "hr_live_" + prefix + "_numbershttpsecretvalue01";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'numbers-http')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "numbers-http-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'numbers',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== PRECISION TESTS ====================

  @Test
  void givenFloatLiteralBeyondDoublePrecision_whenPostedOverHttp_thenStoredWithEveryDigit()
      throws Exception {
    // Given: a literal with 25 significant digits
    String literal = "1234567890.123456789012345";

    // When
    HttpResponse<String> response = post("{\"rate\":" + literal + "}", null);

    // Then
    OpenApiContract.expect(response, 202);
    UUID event = UUID.fromString(mapper.readTree(response.body()).get("eventId").asString());
    assertThat(
            jdbc.queryForObject(
                "SELECT payload::text FROM events WHERE project_id = ? AND id = ?",
                String.class,
                project,
                event))
        .isEqualTo("{\"rate\": " + literal + "}");
  }

  @Test
  void givenSameValueDifferentFloatSpelling_whenRetriedOverHttp_thenConflict() throws Exception {
    // Given
    String key = "numbers-spelling-1";
    HttpResponse<String> first = post("{\"amount\":1.10}", key);

    // When
    HttpResponse<String> sameSpelling = post("{\"amount\":1.10}", key);
    HttpResponse<String> otherSpelling = post("{\"amount\":1.1}", key);

    // Then: a retry must resend the same numeric literal
    OpenApiContract.expect(first, 202);
    OpenApiContract.expect(sameSpelling, 202);
    assertThat(sameSpelling.headers().firstValue("Idempotent-Replayed")).hasValue("true");
    OpenApiContract.expect(otherSpelling, 409);
  }

  // ==================== DELIVERABILITY TESTS ====================

  @Test
  void givenExpandingNumericLiterals_whenPostedOverHttp_thenReturns413ProblemAndNothingPersisted()
      throws Exception {
    // Given: about 6 KB of request whose stored rendering is about 300 KB
    String data = "{\"values\":[" + String.join(",", Collections.nCopies(1000, "1e300")) + "]}";

    // When
    HttpResponse<String> response = post(data, null);

    // Then
    JsonNode problem = problem(response, 413);
    assertThat(problem.get("detail").asString())
        .isEqualTo(
            "Event data would exceed the 270336-byte delivery body limit after canonical numeric"
                + " expansion.");
    assertNothingPersisted();
  }

  @Test
  void
      givenNumbersRenderedBeyondOneMebibyte_whenPostedOverHttp_thenReturns413ProblemAndNothingPersisted()
          throws Exception {
    // Given: 1,048 copies of 1e-999, about 7 KB of request and short in the delivered body, but
    // 1,001 characters each in PostgreSQL's plain-notation rendering: 1,049,048 in total
    String data = "{\"values\":[" + String.join(",", Collections.nCopies(1048, "1e-999")) + "]}";

    // When
    HttpResponse<String> response = post(data, null);

    // Then
    JsonNode problem = problem(response, 413);
    assertThat(problem.get("detail").asString())
        .isEqualTo(
            "Event data numbers would expand beyond the 1048576-byte limit of their stored"
                + " plain-notation rendering.");
    assertNothingPersisted();
  }

  @Test
  void givenNumberBeyondDeliverableDigits_whenPostedOverHttp_thenReturns400Problem()
      throws Exception {
    // When: 1e131072 also overflows PostgreSQL numeric, which must not surface as a 500
    HttpResponse<String> response = post("{\"amount\":1e131072}", null);

    // Then
    JsonNode problem = problem(response, 400);
    assertThat(problem.get("detail").asString())
        .isEqualTo("Event data contains a number with more than 1000 digits in plain notation.");
    assertNothingPersisted();
  }

  // ==================== NUL BYTE TESTS ====================

  @Test
  void givenNulByteInsideNestedStringValue_whenAccept_thenRejectedWith400() throws Exception {
    // Given: the NUL sits in a string value of an object inside an array inside an object
    String data = "{\"outer\":{\"items\":[1,{\"note\":\"a\\u0000b\"}]}}";

    // When
    HttpResponse<String> response = post(data, null);

    // Then
    JsonNode problem = problem(response, 400);
    assertThat(problem.get("detail").asString())
        .isEqualTo("Request data must not contain NUL bytes");
    assertNothingPersisted();
  }

  // ==================== HELPERS ====================

  private HttpResponse<String> post(String data, String idempotencyKey) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/events"))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", rawKey)
            .header("Content-Type", "application/json");
    if (idempotencyKey != null) {
      request.header("Idempotency-Key", idempotencyKey);
    }
    String body = "{\"eventType\":\"numbers.checked\",\"data\":" + data + "}";
    return client.send(
        request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode problem(HttpResponse<String> response, int status) {
    OpenApiContract.expect(response, status);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
    return mapper.readTree(response.body());
  }

  private void assertNothingPersisted() {
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, project))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ?",
                Integer.class,
                project))
        .isZero();
  }
}
