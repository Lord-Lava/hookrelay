package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code SigningUnavailable} 503 of the three operations that need the signing key (remediation
 * step R7.2): endpoint creation, secret rotation and replay, over real HTTP with the real {@code
 * AesGcmSigningSecretService} and no encryption key. The answer is the documented example with
 * {@code Retry-After: 5}, distinct from the database's {@code ServiceUnavailable} ({@code
 * Retry-After: 2}), and nothing is written.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SigningUnavailableHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  @DynamicPropertySource
  static void withoutSigningKey(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.signing.encryption-key", () -> "");
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;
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
    rawKey = "hr_live_" + prefix + "_signingunavailable000001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'no-signing')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "no-signing-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'nokey',?,?)",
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

  // ==================== SIGNING UNAVAILABLE TESTS ====================

  @Test
  void givenNoSigningKey_whenCreatingEndpoint_then503SigningUnavailableAndNothingWritten()
      throws Exception {
    // When
    HttpResponse<String> response =
        send(
            request("/v1/endpoints")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://8.8.8.8/nokey\"}")));

    // Then
    assertSigningUnavailable(response);
    assertThat(count("SELECT count(*) FROM endpoints WHERE project_id = ?")).isZero();
  }

  @Test
  void givenNoSigningKey_whenRotatingSecret_then503SigningUnavailable() throws Exception {
    // Given
    UUID endpoint = insertEndpoint();

    // When
    HttpResponse<String> response =
        send(
            request("/v1/endpoints/" + endpoint + "/rotate-secret")
                .POST(HttpRequest.BodyPublishers.noBody()));

    // Then: the stored ciphertext is unchanged
    assertSigningUnavailable(response);
    assertThat(
            jdbc.queryForObject(
                "SELECT signing_secret_ciphertext FROM endpoints WHERE project_id = ? AND id = ?",
                String.class,
                project,
                endpoint))
        .isEqualTo("synthetic-ciphertext");
  }

  @Test
  void givenNoSigningKey_whenReplayingDeadLetter_then503SigningUnavailableAndNoCycle()
      throws Exception {
    // Given: a dead letter of an enabled endpoint
    UUID dead = deadLetter(insertEndpoint());

    // When
    HttpResponse<String> response =
        send(
            request("/v1/deliveries/" + dead + "/replay")
                .header("Idempotency-Key", "nokey-replay-1")
                .POST(HttpRequest.BodyPublishers.noBody()));

    // Then: refused before any cycle or audit row is written
    assertSigningUnavailable(response);
    assertThat(count("SELECT count(*) FROM delivery_cycles WHERE project_id = ?")).isOne();
    assertThat(count("SELECT count(*) FROM delivery_replay_audit_events WHERE project_id = ?"))
        .isZero();
  }

  // ==================== HELPERS ====================

  private void assertSigningUnavailable(HttpResponse<String> response) {
    OpenApiContract.expect(response, 503);
    OpenApiContract.expectExample(response, "SigningUnavailable");
    assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
  }

  /** An enabled endpoint row with a synthetic ciphertext: creation itself needs the key. */
  private UUID insertEndpoint() {
    UUID endpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,signing_secret_format,enabled)
        VALUES (?,?,?,'synthetic-ciphertext',?,'v1',2,true)
        """,
        endpoint,
        project,
        "https://8.8.4.51/" + endpoint,
        new byte[12]);
    return endpoint;
  }

  /** A delivery to {@code endpoint}, dead-lettered by one permanent failure. */
  private UUID deadLetter(UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'nokey.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    fanoutStore.create(project, event, List.of(endpoint), BODY, policies.current());
    UUID delivery =
        jdbc.queryForObject(
            "SELECT id FROM deliveries WHERE project_id=? AND event_id=?",
            UUID.class,
            project,
            event);
    Delivery claimed = deliveryStore.claim(project, delivery, "nokey-worker", LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(project, delivery, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveryStore.finishAttempt(
                project,
                delivery,
                claimed.leaseToken(),
                attempt,
                AttemptOutcome.PERMANENT_FAILURE,
                404,
                5L,
                "HTTP_4XX",
                null))
        .isTrue();
    return delivery;
  }

  private int count(String sql) {
    return jdbc.queryForObject(sql, Integer.class, project);
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(20))
        .header("X-Api-Key", rawKey);
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
