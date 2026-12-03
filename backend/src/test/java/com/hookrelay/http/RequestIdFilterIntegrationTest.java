package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.RequestIdFilter;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.http.RawHttpClient;
import com.hookrelay.testsupport.http.RawHttpResponse;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code X-Request-Id} contract on the public listener (remediation step R6.2, ADR-022): an
 * acceptable client value is echoed unchanged, anything else is replaced by a random UUID, and
 * every answer carries the header, also the 401 and 413 problems that the admission filters write
 * before any controller runs. Requests are written byte for byte ({@link RawHttpClient}) so that
 * values {@code java.net.http} would refuse reach the server as sent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestIdFilterIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String KEY_PREFIX = "reqidaa";
  private static final int MAX_REQUEST_BYTES = 1024;
  private static final String UUID_PATTERN =
      "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;

  private RawHttpClient client;
  private UUID projectId;
  private String apiKey;

  @DynamicPropertySource
  static void smallBodyCap(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.http.max-request-bytes", () -> MAX_REQUEST_BYTES);
  }

  @BeforeEach
  void seedProjectAndApiKey() {
    client = new RawHttpClient("127.0.0.1", port);
    UUID organizationId = UUID.randomUUID();
    projectId = UUID.randomUUID();
    apiKey = "hr_live_" + KEY_PREFIX + "_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,'request-id')", organizationId);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        projectId,
        organizationId,
        projectId.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'reqid',?,?)",
        UUID.randomUUID(),
        projectId,
        KEY_PREFIX,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void releaseApiKeyPrefix() {
    jdbc.update("DELETE FROM api_keys WHERE project_id=? AND key_prefix=?", projectId, KEY_PREFIX);
  }

  // ==================== ECHO TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "test-req-001",
        "a",
        "Upstream.Trace_42:span-7",
        "0123456789012345678901234567890123456789012345678901234567890123"
      })
  void givenValidRequestIdHeader_whenRequest_thenEchoedUnchanged(String requestId)
      throws Exception {
    // Given: an acceptable identifier (1 to 64 of [A-Za-z0-9._:-])

    // When
    RawHttpResponse response =
        client.send(
            "GET",
            "/v1/endpoints",
            Map.of("X-Api-Key", apiKey, RequestIdFilter.HEADER, requestId),
            new byte[0]);

    // Then
    OpenApiContract.expect(response, "GET", "/v1/endpoints", 200);
    assertThat(response.header(RequestIdFilter.HEADER)).hasValue(requestId);
  }

  // ==================== REPLACEMENT TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        // 65 characters, one more than accepted
        "01234567890123456789012345678901234567890123456789012345678901234",
        "has space",
        "slash/inside",
        "<script>",
        "quote\"inside",
        "percent%0Aencoded"
      })
  void givenMalformedRequestIdHeader_whenRequest_thenReplacedByGeneratedUuid(String requestId)
      throws Exception {
    // Given: an identifier outside the accepted alphabet or length

    // When
    RawHttpResponse response =
        client.send(
            "GET",
            "/v1/endpoints",
            Map.of("X-Api-Key", apiKey, RequestIdFilter.HEADER, requestId),
            new byte[0]);

    // Then: the client's value is neither echoed nor kept; a fresh UUID replaces it
    OpenApiContract.expect(response, "GET", "/v1/endpoints", 200);
    assertThat(response.header(RequestIdFilter.HEADER))
        .hasValueSatisfying(value -> assertThat(value).matches(UUID_PATTERN));
    assertThat(response.bodyAsString()).doesNotContain(requestId);
  }

  @Test
  void givenNoRequestIdHeader_whenUnauthenticated_thenResponseCarriesGeneratedRequestId()
      throws Exception {
    // Given: no API key and no X-Request-Id

    // When
    RawHttpResponse first = client.send("GET", "/v1/endpoints", Map.of(), new byte[0]);
    RawHttpResponse second = client.send("GET", "/v1/endpoints", Map.of(), new byte[0]);

    // Then: the authentication filter's 401 carries a generated identifier, a new one each time
    OpenApiContract.expect(first, "GET", "/v1/endpoints", 401);
    OpenApiContract.expect(second, "GET", "/v1/endpoints", 401);
    assertThat(first.header(RequestIdFilter.HEADER))
        .hasValueSatisfying(value -> assertThat(value).matches(UUID_PATTERN));
    assertThat(second.header(RequestIdFilter.HEADER)).isNotEqualTo(first.header("X-Request-Id"));
  }

  @Test
  void givenOversizedBody_whenRejectedWith413_thenRequestIdPresent() throws Exception {
    // Given: an authenticated event whose body exceeds the request cap
    byte[] body = new byte[MAX_REQUEST_BYTES + 1];
    Arrays.fill(body, (byte) ' ');
    byte[] json = "{\"eventType\":\"a.b\",\"data\":{}}".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(json, 0, body, 0, json.length);

    // When
    RawHttpResponse response =
        client.send(
            "POST",
            "/v1/events",
            Map.of(
                "X-Api-Key",
                apiKey,
                "Content-Type",
                "application/json",
                RequestIdFilter.HEADER,
                "oversized-1"),
            body);

    // Then: the body cap's 413 carries the client's identifier
    OpenApiContract.expect(response, "POST", "/v1/events", 413);
    assertThat(response.header(RequestIdFilter.HEADER)).hasValue("oversized-1");
  }
}
