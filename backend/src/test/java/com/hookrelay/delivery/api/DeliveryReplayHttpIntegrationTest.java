package com.hookrelay.delivery.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code POST /v1/deliveries/{deliveryId}/replay} over HTTP (remediation step R4.3, ADR-020): the
 * real admission filters, controller validation, exception handler and JSON mapping on a random
 * port, against PostgreSQL. Every error is an {@code application/problem+json} document that names
 * no exception class and carries no SQL.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DeliveryReplayHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String URL = "https://8.8.4.60/replay-http";
  private static final String KEY = "replay-http-1";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
  private static final String JSON = "application/json";
  private static final String KEY_DETAIL =
      "Idempotency-Key must be 1-128 characters using letters, numbers, dot, underscore, colon or"
          + " hyphen";
  private static final List<String> LEAKS =
      List.of(
          "Exception",
          "com.hookrelay",
          "org.springframework",
          "org.postgresql",
          "SQL",
          "SELECT ",
          "INSERT ",
          "UPDATE ",
          "delivery_cycles");

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;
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

  // ==================== REPLAY TESTS ====================

  @Test
  void givenValidKey_whenPostReplay_then202AndBodyHasCycleNumberAndReplayedTrue() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When: no body and no Content-Type
    HttpResponse<String> response = post(tenant, dead, KEY, null, null);

    // Then
    OpenApiContract.expect(response, 202);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith(JSON));
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.propertyNames())
        .containsExactlyInAnyOrder("deliveryId", "cycleNumber", "replayed", "replayedAt");
    assertThat(body.get("deliveryId").asString()).isEqualTo(dead.toString());
    assertThat(body.get("cycleNumber").asInt()).isEqualTo(1);
    assertThat(body.get("replayed").asBoolean()).isTrue();
    assertThat(Instant.parse(body.get("replayedAt").asString()))
        .isEqualTo(cycleStartedAt(tenant, dead, 1));
    // Then: the default reason, and the authenticated key as the actor of cycle and audit row
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo(ReplayRequest.DEFAULT_REASON);
    assertThat(
            jdbc.queryForObject(
                "SELECT actor_api_key_id FROM delivery_cycles WHERE project_id=? AND delivery_id=? AND cycle_number=1",
                UUID.class,
                tenant.project(),
                dead))
        .isEqualTo(tenant.apiKeyId());
    assertThat(
            jdbc.queryForObject(
                "SELECT actor_api_key_id FROM delivery_replay_audit_events WHERE project_id=? AND delivery_id=?",
                UUID.class,
                tenant.project(),
                dead))
        .isEqualTo(tenant.apiKeyId());
  }

  @Test
  void givenReasonBody_whenPostReplay_then202AndCycleReasonPersisted() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response =
        post(tenant, dead, KEY, JSON, "{\"reason\":\"  ops-ticket-4711  \"}");

    // Then: stored trimmed
    OpenApiContract.expect(response, 202);
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo("ops-ticket-4711");
  }

  @ParameterizedTest(name = "body [{0}]")
  @ValueSource(strings = {"{}", "{\"reason\":null}", ""})
  void givenJsonBodyWithoutReason_whenPostReplay_then202AndDefaultReason(String body)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, KEY, JSON, body);

    // Then
    OpenApiContract.expect(response, 202);
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo(ReplayRequest.DEFAULT_REASON);
  }

  @Test
  void givenReasonOf160CharactersOutsideTheBasicPlane_whenPostReplay_then202AndReasonStoredWhole()
      throws Exception {
    // Given: 160 code points, 320 UTF-16 units; the column is VARCHAR(160) characters
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);
    String reason = "😀".repeat(160);

    // When
    HttpResponse<String> response =
        post(tenant, dead, KEY, JSON, "{\"reason\":\"" + reason + "\"}");

    // Then
    OpenApiContract.expect(response, 202);
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo(reason);
  }

  @Test
  void givenKeyOf128Characters_whenPostReplay_then202() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, "Az09._:-".repeat(16), null, null);

    // Then
    OpenApiContract.expect(response, 202);
  }

  @Test
  void givenRepeat_whenPostReplay_then200AndReplayedFalse() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);
    HttpResponse<String> first = post(tenant, dead, KEY, null, null);

    // When
    HttpResponse<String> repeat = post(tenant, dead, KEY, null, null);

    // Then: the same cycle and start time, flagged as not replayed by this request
    OpenApiContract.expect(first, 202);
    OpenApiContract.expect(repeat, 200);
    JsonNode firstBody = mapper.readTree(first.body());
    JsonNode repeatBody = mapper.readTree(repeat.body());
    assertThat(repeatBody.get("replayed").asBoolean()).isFalse();
    assertThat(repeatBody.get("cycleNumber").asInt()).isEqualTo(1);
    assertThat(repeatBody.get("replayedAt")).isEqualTo(firstBody.get("replayedAt"));
    assertThat(repeatBody.get("deliveryId")).isEqualTo(firstBody.get("deliveryId"));
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditCount(tenant, dead)).isEqualTo(1);
  }

  // ==================== CONFLICT TESTS ====================

  @Test
  void givenSameKeyDifferentReason_whenPostReplayTwice_then409ProblemJsonAndNoNewCycle()
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);
    HttpResponse<String> first = post(tenant, dead, KEY, JSON, "{\"reason\":\"ops-ticket-1\"}");

    // When
    HttpResponse<String> second = post(tenant, dead, KEY, JSON, "{\"reason\":\"ops-ticket-2\"}");

    // Then
    OpenApiContract.expect(first, 202);
    assertProblem(second, 409);
    assertThat(detail(second))
        .isEqualTo(
            "Idempotency-Key was already used to replay this delivery with a different request");
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
    assertThat(auditCount(tenant, dead)).isEqualTo(1);
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo("ops-ticket-1");
  }

  @Test
  void givenDisabledEndpoint_whenPostReplay_then409() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);
    endpointService.disableEndpoint(endpointOf(tenant, dead), tenant.project());

    // When
    HttpResponse<String> response = post(tenant, dead, KEY, null, null);

    // Then
    assertProblem(response, 409);
    assertThat(detail(response)).contains("disabled");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenNotDeadLettered_whenPostReplay_then409() throws Exception {
    // Given: a pending delivery
    Tenant tenant = seedTenant();
    UUID pending = fanOut(tenant, createEndpoint(tenant));

    // When
    HttpResponse<String> response = post(tenant, pending, KEY, null, null);

    // Then
    assertProblem(response, 409);
    assertThat(detail(response)).isEqualTo("Only a dead-lettered delivery can be replayed");
    assertThat(cycleCount(tenant, pending)).isEqualTo(1);
  }

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenReasonLongerThan160Chars_whenPostReplay_then400ProblemJson() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response =
        post(tenant, dead, KEY, JSON, "{\"reason\":\"" + "a".repeat(161) + "\"}");

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo("Field 'reason' must be at most 160 characters");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenReasonOf160CharactersOnlyAfterTrimming_whenPostReplay_then400LikeTheSchemaSays()
      throws Exception {
    // Given: 160 characters between two spaces, 162 as sent; the OpenAPI schema's maxLength (160)
    // counts the value as sent, so a schema-validating client refuses it too
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response =
        post(tenant, dead, KEY, JSON, "{\"reason\":\" " + "a".repeat(160) + " \"}");

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo("Field 'reason' must be at most 160 characters");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenPaddedReasonOf160CharactersAsSent_whenPostReplay_then202AndTrimmedReasonStored()
      throws Exception {
    // Given: 158 characters between two spaces, 160 as sent, within the schema's maxLength
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response =
        post(tenant, dead, KEY, JSON, "{\"reason\":\" " + "a".repeat(158) + " \"}");

    // Then
    OpenApiContract.expect(response, 202);
    assertThat(cycleReason(tenant, dead, 1)).isEqualTo("a".repeat(158));
  }

  @ParameterizedTest(name = "body {0}")
  @ValueSource(
      strings = {
        "{\"reason\":\"\"}",
        "{\"reason\":\"   \"}",
        "{\"reason\":\"ops\\u0007ticket\"}",
        "{\"reason\":\"ops\\nticket\"}",
        "{\"reason\":\"ops\\ud800ticket\"}",
        "{\"reason\":42}",
        "{\"reason\":[\"ops\"]}",
        "{\"reason\":\"ops\",\"note\":\"extra\"}",
        "{\"note\":\"extra\"}",
        "[]",
        "\"ops-ticket\""
      })
  void givenInvalidReasonOrBodyShape_whenPostReplay_then400ProblemJson(String body)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, KEY, JSON, body);

    // Then: rejected before any database write, with a fixed detail that echoes nothing
    assertProblem(response, 400);
    assertThat(response.body()).doesNotContain("extra").doesNotContain("ops");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenMalformedJsonBody_whenPostReplay_then400() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, KEY, JSON, "{\"reason\":");

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo("Request body is not valid JSON");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @ParameterizedTest(name = "key {0}")
  @ValueSource(strings = {"bad/key", "a+b", "semi;colon", "dollar$", "space key"})
  void givenInvalidKeyCharacters_whenPostReplay_then400ProblemJson(String key) throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, key, null, null);

    // Then: the database CHECK is never reached
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo(KEY_DETAIL);
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenKeyLongerThan128_whenPostReplay_then400() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, "k".repeat(129), null, null);

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo(KEY_DETAIL);
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenMissingHeader_whenPostReplay_then400() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, null, null, null);

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).contains("Idempotency-Key");
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  @Test
  void givenNonUuidDeliveryId_whenPostReplay_then400() throws Exception {
    // Given
    Tenant tenant = seedTenant();

    // When
    HttpResponse<String> response = postPath(tenant, "/v1/deliveries/not-a-uuid/replay", KEY);

    // Then
    assertProblem(response, 400);
    assertThat(detail(response)).isEqualTo("Request parameter 'deliveryId' has an invalid value");
  }

  @Test
  void givenTextPlainBody_whenPostReplay_then415() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response = post(tenant, dead, KEY, "text/plain", "reason");

    // Then
    assertProblem(response, 415);
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  // ==================== NOT FOUND AND AUTHENTICATION TESTS ====================

  @Test
  void givenUnknownDelivery_whenPostReplay_then404() throws Exception {
    // Given
    Tenant tenant = seedTenant();

    // When
    HttpResponse<String> response = post(tenant, UUID.randomUUID(), KEY, null, null);

    // Then
    assertProblem(response, 404);
    assertThat(detail(response)).isEqualTo("Delivery not found");
  }

  @Test
  void givenOtherProjectsDelivery_whenPostReplay_then404AndNothingWritten() throws Exception {
    // Given: project B knows the id of project A's dead letter
    Tenant owner = seedTenant();
    Tenant intruder = seedTenant();
    UUID dead = deadLettered(owner);

    // When
    HttpResponse<String> response = post(intruder, dead, KEY, null, null);

    // Then: indistinguishable from an unknown id
    assertProblem(response, 404);
    assertThat(detail(response)).isEqualTo("Delivery not found");
    assertThat(cycleCount(owner, dead)).isEqualTo(1);
    assertThat(deliveryStore.find(owner.project(), dead).orElseThrow().status())
        .isEqualTo(DeliveryStatus.DEAD_LETTERED);
  }

  @Test
  void givenNoApiKey_whenPostReplay_then401() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri("/v1/deliveries/" + dead + "/replay"))
                .timeout(Duration.ofSeconds(15))
                .header("Idempotency-Key", KEY)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());

    // Then
    assertProblem(response, 401);
    assertThat(response.headers().firstValue("WWW-Authenticate")).isPresent();
    assertThat(cycleCount(tenant, dead)).isEqualTo(1);
  }

  // ==================== QUOTA TESTS ====================

  @Test
  void givenQuotaExceeded_whenPostReplay_then429WithRetryAfterHeader() throws Exception {
    // Given: ten requests in the window (one replay and nine idempotent repeats, which count)
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);
    for (int request = 0; request < 10; request++) {
      OpenApiContract.expect(post(tenant, dead, KEY, null, null), request == 0 ? 202 : 200);
    }

    // When
    HttpResponse<String> limited = post(tenant, dead, KEY, null, null);

    // Then
    assertProblem(limited, 429);
    assertThat(detail(limited)).isEqualTo("Project replay limit exceeded");
    assertThat(limited.headers().firstValue("Retry-After"))
        .hasValueSatisfying(value -> assertThat(Integer.parseInt(value)).isBetween(1, 60));
    assertThat(limited.headers().firstValue("Cache-Control")).hasValue("no-store");
    assertThat(cycleCount(tenant, dead)).isEqualTo(2);
  }

  // ==================== ACTOR TESTS (STEP A.5 OF docs/AUTH_PLAN.md) ====================

  @Test
  void givenApiKeyReplay_whenAudited_thenActorApiKeySet() throws Exception {
    // Given: a machine client's dead-lettered delivery
    Tenant tenant = seedTenant();
    UUID dead = deadLettered(tenant);

    // When: the client replays it with its API key
    HttpResponse<String> response = post(tenant, dead, KEY, null, null);

    // Then: the cycle and the audit row name the key as the actor, and no user (unchanged by the
    // explicit actor of step A.5)
    OpenApiContract.expect(response, 202);
    assertThat(
            jdbc.queryForMap(
                "SELECT actor_api_key_id, actor_user_id FROM delivery_cycles"
                    + " WHERE project_id=? AND delivery_id=? AND cycle_number=1",
                tenant.project(),
                dead))
        .containsEntry("actor_api_key_id", tenant.apiKeyId())
        .containsEntry("actor_user_id", null);
    assertThat(
            jdbc.queryForMap(
                "SELECT actor_api_key_id, actor_user_id FROM delivery_replay_audit_events"
                    + " WHERE project_id=? AND delivery_id=?",
                tenant.project(),
                dead))
        .containsEntry("actor_api_key_id", tenant.apiKeyId())
        .containsEntry("actor_user_id", null);
  }

  // ==================== HELPERS ====================

  /** A project with one API key: its id (the actor) and its raw value (the request header). */
  private record Tenant(UUID project, UUID apiKeyId, String rawKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_replayhttpsecretvalue0123";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'replay-http')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "replay-http-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'replay',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, apiKeyId, rawKey);
  }

  private UUID createEndpoint(Tenant tenant) {
    return endpointService.createEndpoint(tenant.project(), URL, "replay http").endpoint().id();
  }

  private UUID fanOut(Tenant tenant, UUID endpoint) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'replay.created','{}',?)",
        event,
        tenant.project(),
        "a".repeat(64));
    fanoutStore.create(tenant.project(), event, List.of(endpoint), BODY, policies.current());
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=?",
        UUID.class,
        tenant.project(),
        event);
  }

  /** A delivery of a new endpoint, dead-lettered by one permanent failure. */
  private UUID deadLettered(Tenant tenant) {
    UUID id = fanOut(tenant, createEndpoint(tenant));
    Delivery claimed =
        deliveryStore.claim(tenant.project(), id, "http-worker", LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(tenant.project(), id, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveryStore.finishAttempt(
                tenant.project(),
                id,
                claimed.leaseToken(),
                attempt,
                AttemptOutcome.PERMANENT_FAILURE,
                404,
                5L,
                "HTTP_4XX",
                null))
        .isTrue();
    return id;
  }

  private UUID endpointOf(Tenant tenant, UUID delivery) {
    return deliveryStore.find(tenant.project(), delivery).orElseThrow().endpointId();
  }

  private HttpResponse<String> post(
      Tenant tenant, UUID delivery, String key, String contentType, String body) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(uri("/v1/deliveries/" + delivery + "/replay"))
            .timeout(Duration.ofSeconds(15))
            .header("X-Api-Key", tenant.rawKey());
    if (key != null) builder.header("Idempotency-Key", key);
    if (contentType != null) builder.header("Content-Type", contentType);
    builder.POST(
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** A bodiless replay POST to a raw path, for path values that are not delivery ids. */
  private HttpResponse<String> postPath(Tenant tenant, String path, String key) throws Exception {
    return client.send(
        HttpRequest.newBuilder(uri(path))
            .timeout(Duration.ofSeconds(15))
            .header("X-Api-Key", tenant.rawKey())
            .header("Idempotency-Key", key)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }

  /** A problem document of {@code status} that leaks no class name, package or SQL. */
  private void assertProblem(HttpResponse<String> response, int status) {
    OpenApiContract.expect(response, status);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.get("status").asInt()).isEqualTo(status);
    assertThat(problem.get("detail").asString()).isNotBlank();
    assertThat(problem.get("type").asString()).isEqualTo("about:blank");
    assertThat(problem.has("timestamp")).isTrue();
    for (String leak : LEAKS) assertThat(response.body()).doesNotContain(leak);
  }

  private String detail(HttpResponse<String> response) {
    return mapper.readTree(response.body()).get("detail").asString();
  }

  private String cycleReason(Tenant tenant, UUID delivery, int cycle) {
    return jdbc.queryForObject(
        "SELECT reason FROM delivery_cycles WHERE project_id=? AND delivery_id=? AND cycle_number=?",
        String.class,
        tenant.project(),
        delivery,
        cycle);
  }

  private Instant cycleStartedAt(Tenant tenant, UUID delivery, int cycle) {
    return jdbc.queryForObject(
            "SELECT started_at FROM delivery_cycles WHERE project_id=? AND delivery_id=? AND cycle_number=?",
            Timestamp.class,
            tenant.project(),
            delivery,
            cycle)
        .toInstant();
  }

  private int cycleCount(Tenant tenant, UUID delivery) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM delivery_cycles WHERE project_id=? AND delivery_id=?",
        Integer.class,
        tenant.project(),
        delivery);
  }

  private int auditCount(Tenant tenant, UUID delivery) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM delivery_replay_audit_events WHERE project_id=? AND delivery_id=?",
        Integer.class,
        tenant.project(),
        delivery);
  }
}
