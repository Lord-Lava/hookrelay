package com.hookrelay.endpoint.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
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
 * {@code DELETE /v1/endpoints/{endpointId}} over HTTP (remediation step R4.4, ADR-019): the real
 * admission filters, controller, JDBC exception translation and {@code ApiExceptionHandler} on a
 * random port, against PostgreSQL. A deletion that cannot get its locks within its 5 s {@code
 * lock_timeout} is a {@code 503} with {@code Retry-After}, not a 500, and leaks nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EndpointDeletionHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String URL = "https://8.8.4.54/deletion-http";
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
  private static final List<String> LEAKS =
      List.of(
          "Exception",
          "com.hookrelay",
          "org.springframework",
          "org.postgresql",
          "SQL",
          "SELECT ",
          "FOR UPDATE",
          "endpoint_dispatch_controls",
          "lock timeout");

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;
  @Autowired private DataSource dataSource;
  private HttpClient client;

  @BeforeEach
  void openClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== DELETION TESTS ====================

  @Test
  void givenQueuedDelivery_whenDeleteOverHttp_then204AndDeliveryCancelledWithEndpointDeleted()
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant);
    UUID queued = fanOut(tenant, endpoint);

    // When
    HttpResponse<String> response = delete(tenant, endpoint);

    // Then
    assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    assertThat(response.body()).isEmpty();
    Delivery cancelled = deliveryStore.find(tenant.project(), queued).orElseThrow();
    assertThat(cancelled.status()).isEqualTo(DeliveryStatus.CANCELLED);
    assertThat(cancelled.lastErrorCode()).isEqualTo("ENDPOINT_DELETED");
    assertThat(delete(tenant, endpoint).statusCode()).isEqualTo(404);
  }

  // ==================== ERROR MAPPING TESTS ====================

  @Test
  void givenLockTimeoutWaitingForControlRow_whenDeleteOverHttp_then503WithRetryAfterAndNoInternals()
      throws Exception {
    // Given: another session holds the endpoint's control row longer than the 5 s lock_timeout
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant);
    UUID queued = fanOut(tenant, endpoint);
    HttpResponse<String> response;
    try (Connection holder = dataSource.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "SELECT endpoint_id FROM endpoint_dispatch_controls WHERE project_id=? AND endpoint_id=? FOR UPDATE")) {
        lock.setObject(1, tenant.project());
        lock.setObject(2, endpoint);
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).as("control row locked").isTrue();
        }
      }

      // When
      response = delete(tenant, endpoint);
      holder.rollback();
    }

    // Then: a temporary condition, answered like any other transient database failure
    assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
    assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.get("status").asInt()).isEqualTo(503);
    assertThat(problem.get("detail").asString()).isEqualTo("Database is temporarily unavailable");
    assertThat(problem.get("type").asString()).isEqualTo("about:blank");
    for (String leak : LEAKS) assertThat(response.body()).doesNotContain(leak);

    // Then: nothing was deleted or cancelled, and the retry succeeds once the lock is free
    assertThat(endpointService.getEndpoint(endpoint, tenant.project()).deletedAt()).isNull();
    assertThat(deliveryStore.find(tenant.project(), queued).orElseThrow().status())
        .isEqualTo(DeliveryStatus.PENDING);
    assertThat(delete(tenant, endpoint).statusCode()).isEqualTo(204);
  }

  // ==================== HELPERS ====================

  private record Tenant(UUID project, String rawKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_deletionhttpsecretvalue01";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'deletion-http')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "deletion-http-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'deletion',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, rawKey);
  }

  private UUID createEndpoint(Tenant tenant) {
    return endpointService.createEndpoint(tenant.project(), URL, "deletion http").endpoint().id();
  }

  private UUID fanOut(Tenant tenant, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'deletion.created','{}',?)",
        event,
        tenant.project(),
        "a".repeat(64));
    fanoutStore.create(tenant.project(), event, List.of(endpoint), BODY, policies.current());
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        UUID.class,
        tenant.project(),
        event,
        endpoint);
  }

  private HttpResponse<String> delete(Tenant tenant, UUID endpoint) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/endpoints/" + endpoint))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", tenant.rawKey())
            .DELETE()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
