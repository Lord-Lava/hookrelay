package com.hookrelay.delivery.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.application.KeysetCursor;
import com.hookrelay.delivery.application.KeysetCursor.DeliveryPosition;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The delivery read API over HTTP (remediation step R7.1, ADR-023; audit M-29): {@code GET
 * /v1/deliveries}, {@code /v1/deliveries/{deliveryId}}, {@code .../attempts}, {@code .../cycles},
 * {@code /v1/events/{eventId}} and {@code /v1/events/{eventId}/deliveries} through the real
 * admission filters, controllers, exception handler and JSON mapping on a random port, against
 * PostgreSQL. Deliveries are created by {@link FanoutStore} and moved by {@link DeliveryStore}, so
 * every row is one the engine could have written.
 *
 * <p>Tenant isolation is asserted on every route: another project's ids answer exactly like unknown
 * ids, list filters never reach another project's rows, and a cursor is accepted only for the
 * project, filters and resource it was issued for.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DeliveryApiHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String URL = "https://8.8.4.61/read-api/hook";
  private static final String JSON = "application/json";
  private static final Duration LEASE = Duration.ofSeconds(60);
  private static final String PAYLOAD_MARKER = "payload-marker-7f3a";
  private static final byte[] BODY =
      ("{\"data\":{\"marker\":\"" + PAYLOAD_MARKER + "\"}}").getBytes(StandardCharsets.UTF_8);

  /** Never in a delivery, attempt or cycle response (G11, ruling X-18). */
  private static final List<String> EXCLUDED =
      List.of(
          "lease",
          "whsec_",
          "ciphertext",
          "nonce",
          "replayKey",
          "fingerprint",
          "actorApiKeyId",
          "reason",
          "\"data\"",
          PAYLOAD_MARKER);

  /** Never in any problem document. */
  private static final List<String> LEAKS =
      List.of(
          "Exception",
          "com.hookrelay",
          "org.springframework",
          "org.postgresql",
          "SQL",
          "SELECT ",
          "FROM deliveries",
          "delivery_attempts",
          "delivery_cycles");

  private static final Set<String> DELIVERY_PROPERTIES =
      Set.of(
          "id",
          "projectId",
          "eventId",
          "endpointId",
          "destinationUrl",
          "status",
          "attemptCount",
          "cycleNumber",
          "cycleAttemptCount",
          "maxAttempts",
          "policyVersion",
          "cycleStartedAt",
          "cycleDeadline",
          "nextAttemptAt",
          "lastErrorCode",
          "terminalAt",
          "createdAt",
          "updatedAt");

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

  // ==================== LIST TESTS ====================

  @Test
  void
      givenDeadLetteredAndDeliveredDeliveries_whenGetDeliveriesWithStatusDeadLettered_thenOnlyDeadLetteredReturnedWithNextCursorNull()
          throws Exception {
    // Given: two dead letters, one delivered and one pending delivery
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID firstDead = deadLetter(tenant, fanOut(tenant, endpoint).delivery());
    UUID secondDead = deadLetter(tenant, fanOut(tenant, endpoint).delivery());
    deliver(tenant, fanOut(tenant, endpoint).delivery());
    fanOut(tenant, endpoint);

    // When
    HttpResponse<String> response = get(tenant, "/v1/deliveries?status=DEAD_LETTERED");

    // Then
    JsonNode body = ok(response);
    assertThat(body.propertyNames()).containsExactlyInAnyOrder("deliveries", "limit");
    assertThat(body.get("limit").asInt()).isEqualTo(20);
    assertThat(body.has("nextCursor")).isFalse();
    assertThat(ids(body.get("deliveries"))).containsExactly(secondDead, firstDead);
    body.get("deliveries")
        .forEach(delivery -> {
          assertThat(delivery.get("status").asString()).isEqualTo("DEAD_LETTERED");
          assertThat(delivery.get("lastErrorCode").asString()).isEqualTo("HTTP_4XX");
          assertThat(delivery.has("terminalAt")).isTrue();
        });
    assertThat(ids(ok(get(tenant, "/v1/deliveries")).get("deliveries"))).hasSize(4);
  }

  @Test
  void givenMoreDeliveriesThanLimit_whenPagingOverHttp_thenEveryDeliveryOnceAndCursorUntilLastPage()
      throws Exception {
    // Given: five deliveries
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    List<UUID> created = new ArrayList<>();
    for (int index = 0; index < 5; index++) {
      created.add(fanOut(tenant, endpoint).delivery());
    }

    // When: exactly three pages of two, each continued with the previous page's cursor, which
    // must be present and new (a fixed count, so a repeated cursor fails at once)
    List<JsonNode> pages = new ArrayList<>();
    Set<String> cursors = new HashSet<>();
    String path = "/v1/deliveries?limit=2";
    for (int index = 0; index < 3; index++) {
      JsonNode page = ok(get(tenant, path));
      pages.add(page);
      if (index < 2) {
        assertThat(page.has("nextCursor")).as("page %s has a cursor", index + 1).isTrue();
        String cursor = page.get("nextCursor").asString();
        assertThat(cursors.add(cursor)).as("page %s's cursor advances", index + 1).isTrue();
        path = "/v1/deliveries?limit=2&cursor=" + cursor;
      }
    }

    // Then: 2, 2 and 1 rows, newest first, each once; the last page has no cursor
    assertThat(pages).hasSize(3);
    assertThat(pages.stream().map(page -> page.get("deliveries").size()).toList())
        .containsExactly(2, 2, 1);
    assertThat(pages.getLast().has("nextCursor")).isFalse();
    List<UUID> paged = new ArrayList<>();
    pages.forEach(page -> paged.addAll(ids(page.get("deliveries"))));
    assertThat(paged).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(created);
    List<Instant> createdAt = new ArrayList<>();
    pages.forEach(page ->
        page.get("deliveries")
            .forEach(
                delivery -> createdAt.add(Instant.parse(delivery.get("createdAt").asString()))));
    assertThat(createdAt).isSortedAccordingTo((left, right) -> right.compareTo(left));
  }

  @Test
  void givenEventWithTwoDeliveries_whenGetEventDeliveries_thenOnlyThatEventsDeliveriesReturned()
      throws Exception {
    // Given: one event fanned out to two endpoints, the first delivery dead-lettered, and another
    // event of the same project
    Tenant tenant = seedTenant();
    UUID first = createEndpoint(tenant, URL);
    UUID second = createEndpoint(tenant, "https://8.8.4.62/read-api/other");
    Fanned fanned = fanOut(tenant, first, second);
    fanOut(tenant, first);
    List<UUID> eventDeliveries =
        jdbc.queryForList(
            "SELECT id FROM deliveries WHERE project_id = ? AND event_id = ?",
            UUID.class,
            tenant.project(),
            fanned.event());
    UUID dead =
        deadLetter(
            tenant,
            eventDeliveries.stream()
                .filter(id -> endpointOf(tenant, id).equals(first))
                .findFirst()
                .orElseThrow());

    // When
    JsonNode all = ok(get(tenant, "/v1/events/" + fanned.event() + "/deliveries"));
    JsonNode deadOnly =
        ok(get(tenant, "/v1/events/" + fanned.event() + "/deliveries?status=DEAD_LETTERED"));
    JsonNode viaFilter = ok(get(tenant, "/v1/deliveries?eventId=" + fanned.event()));

    // Then
    assertThat(ids(all.get("deliveries"))).containsExactlyInAnyOrderElementsOf(eventDeliveries);
    all.get("deliveries")
        .forEach(delivery ->
            assertThat(delivery.get("eventId").asString()).isEqualTo(fanned.event().toString()));
    assertThat(ids(deadOnly.get("deliveries"))).containsExactly(dead);
    assertThat(ids(viaFilter.get("deliveries"))).isEqualTo(ids(all.get("deliveries")));
  }

  // ==================== RESOURCE TESTS ====================

  @Test
  void
      givenOwnedDelivery_whenGetDeliveryAttemptsAndCycles_then200AndBodiesNeverContainLeaseSecretOrPayloadFields()
          throws Exception {
    // Given: a delivery dead-lettered by one permanent failure and then replayed (cycle 1)
    Tenant tenant = seedTenant();
    UUID endpoint = createEndpoint(tenant, URL);
    UUID delivery = fanOut(tenant, endpoint).delivery();
    UUID leaseToken = deadLetterReturningLease(tenant, delivery);
    replay(tenant, delivery, "read-api-replay-key", "ops-ticket-read-api");

    // When
    HttpResponse<String> deliveryResponse = get(tenant, "/v1/deliveries/" + delivery);
    HttpResponse<String> attemptsResponse = get(tenant, "/v1/deliveries/" + delivery + "/attempts");
    HttpResponse<String> cyclesResponse = get(tenant, "/v1/deliveries/" + delivery + "/cycles");

    // Then: the delivery, with the URL its current cycle targets and no lease field
    JsonNode body = ok(deliveryResponse);
    assertThat(DELIVERY_PROPERTIES).containsAll(body.propertyNames());
    assertThat(body.propertyNames())
        .contains("id", "destinationUrl", "status", "cycleNumber", "nextAttemptAt", "createdAt");
    assertThat(body.get("id").asString()).isEqualTo(delivery.toString());
    assertThat(body.get("projectId").asString()).isEqualTo(tenant.project().toString());
    assertThat(body.get("endpointId").asString()).isEqualTo(endpoint.toString());
    assertThat(body.get("destinationUrl").asString()).isEqualTo(URL);
    assertThat(body.get("status").asString()).isEqualTo("PENDING");
    assertThat(body.get("cycleNumber").asInt()).isEqualTo(1);
    assertThat(body.get("attemptCount").asInt()).isEqualTo(1);
    assertThat(body.get("cycleAttemptCount").asInt()).isZero();
    assertThat(body.has("terminalAt")).isFalse();
    // Then: the attempt, with its result and no lease token
    JsonNode attempts = ok(attemptsResponse);
    assertThat(attempts.get("limit").asInt()).isEqualTo(50);
    assertThat(attempts.get("attempts")).hasSize(1);
    JsonNode attempt = attempts.get("attempts").get(0);
    assertThat(attempt.propertyNames())
        .containsExactlyInAnyOrder(
            "id",
            "deliveryId",
            "attemptNumber",
            "cycleNumber",
            "outcome",
            "httpStatus",
            "errorCode",
            "durationMs",
            "startedAt",
            "completedAt");
    assertThat(attempt.get("attemptNumber").asInt()).isOne();
    assertThat(attempt.get("cycleNumber").asInt()).isZero();
    assertThat(attempt.get("outcome").asString())
        .isEqualTo(AttemptOutcome.PERMANENT_FAILURE.name());
    assertThat(attempt.get("httpStatus").asInt()).isEqualTo(404);
    assertThat(attempt.get("errorCode").asString()).isEqualTo("HTTP_4XX");
    assertThat(attempt.get("durationMs").asLong()).isEqualTo(5L);
    // Then: both cycles, without the replay key, fingerprint, actor or reason
    JsonNode cycles = ok(cyclesResponse);
    assertThat(cycles.get("cycles")).hasSize(2);
    JsonNode original = cycles.get("cycles").get(0);
    JsonNode replayed = cycles.get("cycles").get(1);
    assertThat(original.propertyNames())
        .containsExactlyInAnyOrder(
            "deliveryId",
            "cycleNumber",
            "startedAt",
            "deadline",
            "policyVersion",
            "maxAttempts",
            "terminalStatus",
            "terminalAt");
    assertThat(original.get("terminalStatus").asString()).isEqualTo("DEAD_LETTERED");
    assertThat(replayed.get("cycleNumber").asInt()).isOne();
    assertThat(replayed.has("terminalStatus")).isFalse();
    // Then: no excluded field or value in any body
    for (HttpResponse<String> response :
        List.of(deliveryResponse, attemptsResponse, cyclesResponse)) {
      for (String excluded : EXCLUDED) {
        assertThat(response.body()).doesNotContain(excluded);
      }
      assertThat(response.body())
          .doesNotContain("read-api-replay-key")
          .doesNotContain("ops-ticket-read-api")
          .doesNotContain(tenant.apiKeyId().toString())
          .doesNotContain(leaseToken.toString())
          .doesNotContain("http-worker");
    }
  }

  @Test
  void givenOwnedEvent_whenGetEvent_then200WithCanonicalDataAndCacheControlNoStore()
      throws Exception {
    // Given: an event accepted through POST /v1/events
    Tenant tenant = seedTenant();
    String data =
        "{\"b\":1,\"a\":{\"y\":2.50,\"x\":\"s\"},\"list\":[3,1],"
            + "\"big\":12345678901234567890.123456789,\"nothing\":null}";
    HttpResponse<String> accepted =
        client.send(
            HttpRequest.newBuilder(uri("/v1/events"))
                .timeout(Duration.ofSeconds(15))
                .header("X-Api-Key", tenant.rawKey())
                .header("Idempotency-Key", "read-api-event-1")
                .header("Content-Type", JSON)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"eventType\":\"order.created\",\"data\":" + data + "}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    OpenApiContract.expect(accepted, 202);
    JsonNode acceptance = mapper.readTree(accepted.body());
    String eventId = acceptance.get("eventId").asString();

    // When
    HttpResponse<String> response = get(tenant, "/v1/events/" + eventId);

    // Then
    JsonNode event = ok(response);
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    assertThat(event.propertyNames())
        .containsExactlyInAnyOrder(
            "id", "projectId", "eventType", "idempotencyKey", "data", "createdAt");
    assertThat(event.get("id").asString()).isEqualTo(eventId);
    assertThat(event.get("projectId").asString()).isEqualTo(tenant.project().toString());
    assertThat(event.get("eventType").asString()).isEqualTo("order.created");
    assertThat(event.get("idempotencyKey").asString()).isEqualTo("read-api-event-1");
    assertThat(event.get("createdAt")).isEqualTo(acceptance.get("createdAt"));
    // Then: the canonical data as stored, every digit kept, null members kept
    assertThat(event.get("data")).isEqualTo(mapper.readTree(data));
    assertThat(event.get("data").get("a").get("y").decimalValue().scale()).isEqualTo(2);
    assertThat(event.get("data").get("nothing").isNull()).isTrue();
    assertThat(event.get("data"))
        .isEqualTo(
            mapper.readTree(
                jdbc.queryForObject(
                    "SELECT payload::text FROM events WHERE project_id = ? AND id = ?",
                    String.class,
                    tenant.project(),
                    UUID.fromString(eventId))));
    assertThat(response.body()).doesNotContain("fingerprint").doesNotContain("request_");
  }

  // ==================== CACHING TESTS ====================

  /**
   * CodeRabbit PR #35 (architecture finding, M2): the read responses are project-specific while
   * their URLs are not (the list URL is the same for every project), and {@code X-Api-Key} is not
   * {@code Authorization}, so RFC 9111 would let a shared cache reuse one project's response for
   * another key. Every read route therefore forbids storing it, as the event route already did.
   */
  @Test
  void givenOwnedDeliveryAndEvent_whenReadingEveryReadRoute_thenEach200CarriesCacheControlNoStore()
      throws Exception {
    // Given: an event with one delivery that has one attempt
    Tenant tenant = seedTenant();
    Fanned fanned = fanOut(tenant, createEndpoint(tenant, URL));
    deadLetter(tenant, fanned.delivery());

    // When / Then: each route's 200 carries exactly no-store
    for (String route :
        List.of(
            "/v1/deliveries",
            "/v1/deliveries?status=DEAD_LETTERED",
            "/v1/deliveries/" + fanned.delivery(),
            "/v1/deliveries/" + fanned.delivery() + "/attempts",
            "/v1/deliveries/" + fanned.delivery() + "/cycles",
            "/v1/events/" + fanned.event(),
            "/v1/events/" + fanned.event() + "/deliveries")) {
      HttpResponse<String> response = get(tenant, route);
      ok(response);
      assertThat(response.headers().allValues("Cache-Control"))
          .as(route)
          .containsExactly("no-store");
    }
  }

  // ==================== TENANT ISOLATION TESTS ====================

  @Test
  void givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail()
      throws Exception {
    // Given: project A's dead letter and event; project B's key
    Tenant owner = seedTenant();
    Tenant intruder = seedTenant();
    UUID endpoint = createEndpoint(owner, URL);
    Fanned fanned = fanOut(owner, endpoint);
    deadLetter(owner, fanned.delivery());
    UUID unknown = UUID.randomUUID();

    // When / Then: every single-resource route answers like an unknown id
    for (String route :
        List.of("/v1/deliveries/%s", "/v1/deliveries/%s/attempts", "/v1/deliveries/%s/cycles")) {
      HttpResponse<String> foreign = get(intruder, route.formatted(fanned.delivery()));
      HttpResponse<String> missing = get(intruder, route.formatted(unknown));
      assertProblem(foreign, 404);
      assertProblem(missing, 404);
      assertThat(detail(foreign)).isEqualTo("Delivery not found");
      assertThat(withoutRequestFields(foreign)).isEqualTo(withoutRequestFields(missing));
    }
    for (String route : List.of("/v1/events/%s", "/v1/events/%s/deliveries")) {
      HttpResponse<String> foreign = get(intruder, route.formatted(fanned.event()));
      HttpResponse<String> missing = get(intruder, route.formatted(unknown));
      assertProblem(foreign, 404);
      assertProblem(missing, 404);
      assertThat(detail(foreign)).isEqualTo("Event not found");
      assertThat(withoutRequestFields(foreign)).isEqualTo(withoutRequestFields(missing));
      assertThat(foreign.body()).doesNotContain(PAYLOAD_MARKER);
    }
    // Then: list routes filtered by the owner's ids return an empty page, never its rows
    for (String path :
        List.of(
            "/v1/deliveries",
            "/v1/deliveries?eventId=" + fanned.event(),
            "/v1/deliveries?endpointId=" + endpoint,
            "/v1/deliveries?status=DEAD_LETTERED&endpointId=" + endpoint)) {
      JsonNode page = ok(get(intruder, path));
      assertThat(page.get("deliveries")).as(path).isEmpty();
      assertThat(page.has("nextCursor")).isFalse();
    }
    // Then: the owner still reads all of it
    assertThat(ok(get(owner, "/v1/deliveries/" + fanned.delivery())).get("id").asString())
        .isEqualTo(fanned.delivery().toString());
    assertThat(ok(get(owner, "/v1/events/" + fanned.event())).get("id").asString())
        .isEqualTo(fanned.event().toString());
  }

  @Test
  void givenForeignEvent_whenGetEventOrEventDeliveries_then404() throws Exception {
    // Given: an event of project A with a delivery
    Tenant owner = seedTenant();
    Tenant intruder = seedTenant();
    Fanned fanned = fanOut(owner, createEndpoint(owner, URL));

    // When
    HttpResponse<String> event = get(intruder, "/v1/events/" + fanned.event());
    HttpResponse<String> deliveries =
        get(intruder, "/v1/events/" + fanned.event() + "/deliveries?status=PENDING&limit=5");

    // Then
    assertProblem(event, 404);
    assertProblem(deliveries, 404);
    assertThat(detail(event)).isEqualTo("Event not found");
    assertThat(detail(deliveries)).isEqualTo("Event not found");
    assertThat(event.body()).doesNotContain(PAYLOAD_MARKER).doesNotContain("\"data\"");
  }

  @Test
  void givenCursorFromAnotherProjectFilterOrResource_whenListing_then400InvalidCursor()
      throws Exception {
    // Given: project A's first page of one delivery, with its cursor, and project B
    Tenant owner = seedTenant();
    Tenant intruder = seedTenant();
    UUID endpoint = createEndpoint(owner, URL);
    for (int index = 0; index < 3; index++) {
      fanOut(owner, endpoint);
    }
    UUID replayed = deadLetter(owner, fanOut(owner, endpoint).delivery());
    replay(owner, replayed, "read-api-cursor-key", "ops-ticket-cursor");
    UUID other = deadLetter(owner, fanOut(owner, endpoint).delivery());
    JsonNode first = ok(get(owner, "/v1/deliveries?limit=1"));
    String cursor = first.get("nextCursor").asString();
    String cyclesCursor =
        ok(get(owner, "/v1/deliveries/" + replayed + "/cycles?limit=1"))
            .get("nextCursor")
            .asString();

    // When / Then: another project, other filters or another resource refuse the cursor
    for (HttpResponse<String> refused :
        List.of(
            get(intruder, "/v1/deliveries?limit=1&cursor=" + cursor),
            get(owner, "/v1/deliveries?limit=1&status=PENDING&cursor=" + cursor),
            get(owner, "/v1/deliveries?limit=1&endpointId=" + endpoint + "&cursor=" + cursor),
            get(owner, "/v1/deliveries/" + replayed + "/attempts?cursor=" + cursor),
            get(owner, "/v1/deliveries/" + replayed + "/attempts?cursor=" + cyclesCursor),
            get(owner, "/v1/deliveries/" + other + "/cycles?cursor=" + cyclesCursor))) {
      assertProblem(refused, 400);
      assertThat(detail(refused)).isEqualTo("Invalid cursor");
    }
    // Then: the owner continues with the same filters and the same resource
    JsonNode second = ok(get(owner, "/v1/deliveries?limit=1&cursor=" + cursor));
    assertThat(second.get("deliveries")).hasSize(1);
    assertThat(second.get("deliveries").get(0).get("id"))
        .isNotEqualTo(first.get("deliveries").get(0).get("id"));
    JsonNode secondCycle =
        ok(get(owner, "/v1/deliveries/" + replayed + "/cycles?limit=1&cursor=" + cyclesCursor));
    assertThat(secondCycle.get("cycles").get(0).get("cycleNumber").asInt()).isOne();
    assertThat(secondCycle.has("nextCursor")).isFalse();
  }

  /**
   * CodeRabbit PR #35 M6: the event route and the delivery list filtered by the same event and
   * status read one list, so docs/openapi.yaml documents their cursors as interchangeable.
   */
  @Test
  void givenEventDeliveriesCursor_whenListingDeliveriesOfThatEvent_thenSameListContinues()
      throws Exception {
    // Given: one event fanned out to three endpoints and the first page (one row) of its list
    Tenant tenant = seedTenant();
    Fanned fanned =
        fanOut(
            tenant,
            createEndpoint(tenant, URL),
            createEndpoint(tenant, "https://8.8.4.62/read-api/second"),
            createEndpoint(tenant, "https://8.8.4.63/read-api/third"));
    String eventList = "/v1/events/" + fanned.event() + "/deliveries?limit=1";
    String filteredList = "/v1/deliveries?eventId=" + fanned.event() + "&limit=1";
    JsonNode first = ok(get(tenant, eventList));
    String cursor = first.get("nextCursor").asString();

    // When: the cursor is sent to the event route and to the filtered delivery list
    JsonNode viaEvent = ok(get(tenant, eventList + "&cursor=" + cursor));
    JsonNode viaFilter = ok(get(tenant, filteredList + "&cursor=" + cursor));
    HttpResponse<String> otherStatus =
        get(tenant, filteredList + "&status=PENDING&cursor=" + cursor);

    // Then: both continue after the first row with the same row; another filter set refuses it
    assertThat(viaFilter.get("deliveries")).isEqualTo(viaEvent.get("deliveries"));
    assertThat(ids(viaFilter.get("deliveries")))
        .hasSize(1)
        .doesNotContainAnyElementsOf(ids(first.get("deliveries")));
    assertProblem(otherStatus, 400);
    assertThat(detail(otherStatus)).isEqualTo("Invalid cursor");
  }

  /**
   * CodeRabbit PR #35 M6: the binding is a consistency check, not a signature. A client that builds
   * a well-formed cursor for its own scope with a position HookRelay never issued gets a page, and
   * that page still holds only the client's own rows, because tenancy is the SQL predicate.
   */
  @Test
  void givenWellFormedCursorWithUnissuedPosition_whenListing_then200WithOnlyOwnRows()
      throws Exception {
    // Given: two deliveries of the owner, one of another project, and a cursor the owner built for
    // its unfiltered list, positioned after every existing row
    Tenant owner = seedTenant();
    Tenant other = seedTenant();
    UUID endpoint = createEndpoint(owner, URL);
    List<UUID> owned =
        List.of(fanOut(owner, endpoint).delivery(), fanOut(owner, endpoint).delivery());
    UUID foreign = fanOut(other, createEndpoint(other, URL)).delivery();
    String forged =
        KeysetCursor.encode(
            new DeliveryPosition(Instant.parse("9999-01-01T00:00:00Z"), UUID.randomUUID()),
            KeysetCursor.scope("deliveries", owner.project(), null, null, null, null, null));

    // When
    JsonNode page = ok(get(owner, "/v1/deliveries?cursor=" + forged));

    // Then
    assertThat(ids(page.get("deliveries")))
        .containsExactlyInAnyOrderElementsOf(owned)
        .doesNotContain(foreign);
  }

  // ==================== NOT FOUND TESTS ====================

  @Test
  void givenUnknownDelivery_whenGetAttempts_then404NotEmptyList() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    UUID unknown = UUID.randomUUID();

    // When
    HttpResponse<String> attempts = get(tenant, "/v1/deliveries/" + unknown + "/attempts");
    HttpResponse<String> cycles = get(tenant, "/v1/deliveries/" + unknown + "/cycles");
    HttpResponse<String> delivery = get(tenant, "/v1/deliveries/" + unknown);

    // Then
    for (HttpResponse<String> response : List.of(attempts, cycles, delivery)) {
      assertProblem(response, 404);
      assertThat(detail(response)).isEqualTo("Delivery not found");
      assertThat(response.body()).doesNotContain("\"attempts\"").doesNotContain("\"cycles\"");
    }
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "status=BOGUS",
        "status=dead_lettered",
        "status=",
        "limit=0",
        "limit=101",
        "limit=-1",
        "limit=abc",
        "cursor=%25%25%25",
        "cursor=",
        "cursor=AAAA",
        "createdAfter=yesterday",
        "createdBefore=2026-13-01T00:00:00Z",
        "createdAfter=%2B10000-01-01T00:00:00Z",
        "createdAfter=2026-12-02T00:00:00Z&createdBefore=2026-12-01T00:00:00Z",
        "createdAfter=2026-12-01T00:00:00Z&createdBefore=2026-12-01T00:00:00Z",
        "endpointId=not-a-uuid",
        "eventId=123"
      })
  void givenInvalidStatusLimitCursorOrInstantRange_whenListing_then400ProblemDetail(String query)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    fanOut(tenant, createEndpoint(tenant, URL));

    // When
    HttpResponse<String> response = get(tenant, "/v1/deliveries?" + query);

    // Then: a fixed detail that does not echo the rejected value
    assertProblem(response, 400);
    assertThat(response.body())
        .doesNotContain("BOGUS")
        .doesNotContain("dead_lettered")
        .doesNotContain("yesterday")
        .doesNotContain("not-a-uuid")
        .doesNotContain("abc")
        .doesNotContain("%%%")
        .doesNotContain("AAAA");
  }

  @ParameterizedTest(name = "{0}?{1}")
  @CsvSource({
    "attempts, limit=0",
    "attempts, limit=101",
    "attempts, cursor=%25%25%25",
    "attempts, cursor=MQ",
    "cycles, limit=0",
    "cycles, limit=101",
    "cycles, cursor=",
    "cycles, cursor=MHxhYmNk"
  })
  void givenInvalidLimitOrCursor_whenListingAttemptsOrCycles_then400ProblemDetail(
      String resource, String query) throws Exception {
    // Given: an owned delivery, so the 400 is not a 404
    Tenant tenant = seedTenant();
    UUID delivery = deadLetter(tenant, fanOut(tenant, createEndpoint(tenant, URL)).delivery());

    // When
    HttpResponse<String> response =
        get(tenant, "/v1/deliveries/" + delivery + "/" + resource + "?" + query);

    // Then
    assertProblem(response, 400);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "/v1/deliveries/not-a-uuid, deliveryId",
    "/v1/deliveries/not-a-uuid/attempts, deliveryId",
    "/v1/deliveries/not-a-uuid/cycles, deliveryId",
    "/v1/events/not-a-uuid, eventId",
    "/v1/events/not-a-uuid/deliveries, eventId"
  })
  void givenNonUuidPathId_whenReading_then400NamingTheParameter(String path, String parameter)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();

    // When
    HttpResponse<String> response = get(tenant, path);

    // Then
    assertProblem(response, 400);
    assertThat(detail(response))
        .isEqualTo("Request parameter '" + parameter + "' has an invalid value");
  }

  // ==================== AUTHENTICATION TESTS ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "/v1/deliveries",
        "/v1/deliveries/%s",
        "/v1/deliveries/%s/attempts",
        "/v1/deliveries/%s/cycles",
        "/v1/events/%s",
        "/v1/events/%s/deliveries"
      })
  void givenNoApiKey_whenReadingRoute_then401WithChallenge(String route) throws Exception {
    // Given: an existing delivery and event
    Tenant tenant = seedTenant();
    Fanned fanned = fanOut(tenant, createEndpoint(tenant, URL));
    UUID id = route.startsWith("/v1/events") ? fanned.event() : fanned.delivery();

    // When
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri(route.formatted(id)))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());

    // Then
    assertProblem(response, 401);
    assertThat(response.headers().firstValue("WWW-Authenticate")).isPresent();
    assertThat(response.body()).doesNotContain(PAYLOAD_MARKER);
  }

  // ==================== HELPERS ====================

  /** A project with one API key: its id and its raw value (the request header). */
  private record Tenant(UUID project, UUID apiKeyId, String rawKey) {}

  /** An event and the first delivery fan-out created for it. */
  private record Fanned(UUID event, UUID delivery) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_readapihttpsecretvalue01";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'read-api-http')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "read-api-http-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'read',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, apiKeyId, rawKey);
  }

  private UUID createEndpoint(Tenant tenant, String url) {
    return endpointService.createEndpoint(tenant.project(), url, "read api").endpoint().id();
  }

  /** A new event of the tenant with the payload marker, fanned out to {@code endpoints}. */
  private Fanned fanOut(Tenant tenant, UUID... endpoints) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'read.created',?::jsonb,?)",
        event,
        tenant.project(),
        "{\"marker\":\"" + PAYLOAD_MARKER + "\"}",
        "a".repeat(64));
    fanoutStore.create(tenant.project(), event, List.of(endpoints), BODY, policies.current());
    UUID delivery =
        jdbc.queryForObject(
            "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
            UUID.class,
            tenant.project(),
            event,
            endpoints[0]);
    return new Fanned(event, delivery);
  }

  private UUID deadLetter(Tenant tenant, UUID delivery) {
    deadLetterReturningLease(tenant, delivery);
    return delivery;
  }

  /** Dead-letters the delivery by one permanent failure; returns the claim's lease token. */
  private UUID deadLetterReturningLease(Tenant tenant, UUID delivery) {
    return finishOne(tenant, delivery, AttemptOutcome.PERMANENT_FAILURE, 404, "HTTP_4XX");
  }

  private void deliver(Tenant tenant, UUID delivery) {
    finishOne(tenant, delivery, AttemptOutcome.SUCCEEDED, 200, null);
  }

  private UUID finishOne(
      Tenant tenant, UUID delivery, AttemptOutcome outcome, int status, String errorCode) {
    Delivery claimed =
        deliveryStore.claim(tenant.project(), delivery, "http-worker", LEASE).orElseThrow();
    UUID attempt =
        deliveryStore
            .startAttempt(tenant.project(), delivery, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveryStore.finishAttempt(
                tenant.project(),
                delivery,
                claimed.leaseToken(),
                attempt,
                outcome,
                status,
                5L,
                errorCode,
                null))
        .isTrue();
    return claimed.leaseToken();
  }

  private UUID endpointOf(Tenant tenant, UUID delivery) {
    return deliveryStore.find(tenant.project(), delivery).orElseThrow().endpointId();
  }

  /** Replays a dead letter over HTTP (cycle n + 1), as the tenant's API key. */
  private void replay(Tenant tenant, UUID delivery, String key, String reason) throws Exception {
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(uri("/v1/deliveries/" + delivery + "/replay"))
                .timeout(Duration.ofSeconds(15))
                .header("X-Api-Key", tenant.rawKey())
                .header("Idempotency-Key", key)
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"" + reason + "\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    OpenApiContract.expect(response, 202);
  }

  private HttpResponse<String> get(Tenant tenant, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(uri(path))
            .timeout(Duration.ofSeconds(15))
            .header("X-Api-Key", tenant.rawKey())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private URI uri(String path) {
    return URI.create("http://localhost:" + port + path);
  }

  /** A 200 JSON body. */
  private JsonNode ok(HttpResponse<String> response) {
    OpenApiContract.expect(response, 200);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith(JSON));
    return mapper.readTree(response.body());
  }

  private static List<UUID> ids(JsonNode deliveries) {
    List<UUID> ids = new ArrayList<>();
    deliveries.forEach(delivery -> ids.add(UUID.fromString(delivery.get("id").asString())));
    return ids;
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

  /**
   * The problem document without the members that describe the request ({@code instance}, its own
   * path) or the moment ({@code timestamp}): equal for a foreign and an unknown id.
   */
  private JsonNode withoutRequestFields(HttpResponse<String> response) {
    ObjectNode problem = (ObjectNode) mapper.readTree(response.body());
    problem.remove("instance");
    problem.remove("timestamp");
    return problem;
  }

  private String detail(HttpResponse<String> response) {
    return mapper.readTree(response.body()).get("detail").asString();
  }
}
