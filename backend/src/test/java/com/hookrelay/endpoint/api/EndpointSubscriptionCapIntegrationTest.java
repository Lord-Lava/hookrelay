package com.hookrelay.endpoint.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * The per-endpoint subscription cap over HTTP (remediation step R5.2; audit M-26): {@code PUT
 * /v1/endpoints/{endpointId}/subscriptions/{eventType}} beyond {@code
 * hookrelay.endpoints.max-subscriptions-per-endpoint} (default 100) active subscriptions is a
 * {@code 409} problem and inserts nothing; concurrent creates at the limit admit one; soft-deleted
 * subscriptions do not count. Real admission filters, controller, exception handler and PostgreSQL
 * on a random port.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EndpointSubscriptionCapIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final int CAP = 100;
  private static final String CAP_DETAIL = "Endpoint subscription limit of 100 reached";

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;

  private HttpClient client;
  private Tenant tenant;
  private UUID endpoint;

  @BeforeEach
  void seed() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    tenant = seedTenant();
    endpoint =
        endpointService
            .createEndpoint(tenant.project(), "https://8.8.4.77/subscription-cap", "cap")
            .endpoint()
            .id();
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== CAPACITY TESTS ====================

  @Test
  void givenEndpointAtSubscriptionCap_whenSubscribe_then409AndNoRowInserted() throws Exception {
    // Given: the endpoint has 100 active subscriptions
    seedSubscriptions(CAP, false);

    // When
    HttpResponse<String> overflow = subscribe("cap.overflow");
    HttpResponse<String> existing = subscribe("cap.type-1");

    // Then: a problem naming only the limit, and no row
    OpenApiContract.expect(overflow, 409);
    assertThat(overflow.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    JsonNode problem = mapper.readTree(overflow.body());
    assertThat(problem.get("status").asInt()).isEqualTo(409);
    assertThat(problem.get("title").asString()).isEqualTo("Conflict");
    assertThat(problem.get("detail").asString()).isEqualTo(CAP_DETAIL);
    assertThat(activeSubscriptions("cap.overflow")).isZero();
    assertThat(activeSubscriptions()).isEqualTo(CAP);
    // Then: an existing subscription is still returned idempotently at the limit
    OpenApiContract.expect(existing, 200);
  }

  @Test
  void givenConcurrentSubscribesAtCapMinusOne_whenRace_thenExactlyOneSucceeds() throws Exception {
    // Given: 99 active subscriptions and four requests for four new event types
    seedSubscriptions(CAP - 1, false);
    AtomicInteger next = new AtomicInteger();

    // When
    List<HttpResponse<String>> responses =
        Races.race(4, () -> subscribe("cap.race-" + next.incrementAndGet()));

    // Then: the endpoint row lock serializes the four creates; exactly one fits
    assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201, 409);
    assertThat(responses).filteredOn(response -> response.statusCode() == 201).hasSize(1);
    assertThat(responses)
        .filteredOn(response -> response.statusCode() == 409)
        .hasSize(3)
        .allSatisfy(response -> assertThat(response.body()).contains(CAP_DETAIL));
    responses.forEach(response -> OpenApiContract.expect(response, response.statusCode()));
    assertThat(activeSubscriptions()).isEqualTo(CAP);
  }

  @Test
  void givenSoftDeletedSubscriptions_whenCountingTowardCap_thenNotCounted() throws Exception {
    // Given: 99 active and 50 soft-deleted subscriptions
    seedSubscriptions(CAP - 1, false);
    seedSubscriptions(50, true);

    // When
    HttpResponse<String> hundredth = subscribe("cap.hundredth");
    HttpResponse<String> hundredAndFirst = subscribe("cap.hundred-and-first");

    // Then: the 100th active subscription is created, the next one is refused
    OpenApiContract.expect(hundredth, 201);
    OpenApiContract.expect(hundredAndFirst, 409);
    assertThat(activeSubscriptions()).isEqualTo(CAP);
  }

  // ==================== HELPERS ====================

  private record Tenant(UUID project, String rawKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_subscriptioncapsecret001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'subscription-cap')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "subscription-cap-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'cap',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, rawKey);
  }

  /** {@code count} subscriptions {@code cap.type-N} (or {@code cap.gone-N}, soft-deleted). */
  private void seedSubscriptions(int count, boolean softDeleted) {
    jdbc.update(
        """
        INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type,deleted_at)
        SELECT gen_random_uuid(), ?, ? || g, CASE WHEN ? THEN now() END
        FROM generate_series(1, ?) g
        """,
        endpoint,
        softDeleted ? "cap.gone-" : "cap.type-",
        softDeleted,
        count);
  }

  private int activeSubscriptions() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM endpoint_subscriptions WHERE endpoint_id = ? AND deleted_at IS NULL",
        Integer.class,
        endpoint);
  }

  private int activeSubscriptions(String eventType) {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM endpoint_subscriptions
        WHERE endpoint_id = ? AND event_type = ? AND deleted_at IS NULL
        """,
        Integer.class,
        endpoint,
        eventType);
  }

  private HttpResponse<String> subscribe(String eventType) throws Exception {
    return client.send(
        HttpRequest.newBuilder(
                URI.create(
                    "http://localhost:"
                        + port
                        + "/v1/endpoints/"
                        + endpoint
                        + "/subscriptions/"
                        + eventType))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", tenant.rawKey())
            .PUT(HttpRequest.BodyPublishers.noBody())
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
