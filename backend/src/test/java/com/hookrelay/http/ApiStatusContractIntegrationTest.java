package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.http.RawHttpClient;
import com.hookrelay.testsupport.http.RawHttpResponse;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Status-code contract of {@code docs/openapi.yaml} over real HTTP (remediation step R7.2, audit
 * L-04): the statuses that apply to every operation (401, 413, 429) and to every operation with an
 * ID path parameter (400) are proven on every API-key operation the document lists, the client
 * errors the audit found undocumented are asserted through {@link OpenApiContract}, and every
 * problem example of the machine API is reproduced by the running application. The console
 * operations (security scheme {@code consoleBearer}, step A.2 of {@code docs/AUTH_PLAN.md}) have
 * their own every-operation proofs in {@code auth.console}.
 *
 * <p>The body cap is the default (270336 bytes), so the {@code PayloadTooLarge} example is the
 * production detail. The project quota is 40 requests per window and every test seeds its own
 * project, so no test spends another's allowance.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiStatusContractIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final int QUOTA = 40;
  private static final int BODY_CAP = 270_336;
  private static final String JSON = "application/json";
  private static final String MALFORMED_ID = "not-a-uuid";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.rate-limit.requests", () -> QUOTA);
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  private HttpClient client;
  private RawHttpClient rawClient;
  private URI base;

  @BeforeEach
  void openClients() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    rawClient = new RawHttpClient("localhost", port);
    base = URI.create("http://localhost:" + port + "/");
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== STATUSES OF EVERY OPERATION ====================

  @Test
  void givenMissingApiKey_whenCallingAnyRoute_then401WithWwwAuthenticateAndCacheControlNoStore()
      throws Exception {
    // Given: every documented operation, without a key
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.API_KEY);

    // When / Then: the documented Unauthorized response, with both challenge headers
    for (Operation operation : operations) {
      HttpResponse<String> response =
          send(ContractRequests.request(base, operation, UUID.randomUUID(), null));
      OpenApiContract.expect(response, 401);
      assertThat(response.headers().firstValue("WWW-Authenticate"))
          .as("%s", operation)
          .hasValue("ApiKey realm=\"hookrelay\"");
      assertThat(response.headers().firstValue("Cache-Control"))
          .as("%s", operation)
          .hasValue("no-store");
    }
    assertThat(operations).hasSize(19);
  }

  @Test
  void givenOversizedBody_whenCallingEveryOperation_then413Documented() throws Exception {
    // Given: a body one byte over the cap, with and without Content-Length
    Tenant tenant = seedTenant();
    byte[] oversized = jsonOfLength(BODY_CAP + 1);

    // When / Then: the body cap applies to every request, whatever its operation
    for (Operation operation : OpenApiContract.operations(SecurityScheme.API_KEY)) {
      HttpResponse<String> known =
          send(
              ContractRequests.request(
                  base, operation, UUID.randomUUID(), tenant.rawKey(), oversized, JSON));
      OpenApiContract.expect(known, 413);
    }
    Operation ingest = operation("post", "/v1/events");
    HttpRequest streamed =
        ContractRequests.request(base, ingest, UUID.randomUUID(), tenant.rawKey(), null, JSON)
            .POST(
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(oversized)))
            .header("Content-Type", JSON)
            .build();
    OpenApiContract.expect(client.send(streamed, HttpResponse.BodyHandlers.ofString()), 413);
  }

  @Test
  void givenExhaustedProjectQuota_whenCallingEveryOperation_then429Documented() throws Exception {
    // Given: the project has spent its whole allowance of the current window
    Tenant tenant = seedTenant();
    for (int request = 0; request < QUOTA; request++) {
      OpenApiContract.expect(send(get(tenant, "/v1/endpoints")), 200);
    }

    // When / Then: every operation is refused with the documented RateLimited response
    for (Operation operation : OpenApiContract.operations(SecurityScheme.API_KEY)) {
      HttpResponse<String> response =
          send(ContractRequests.request(base, operation, UUID.randomUUID(), tenant.rawKey()));
      OpenApiContract.expect(response, 429);
      assertThat(Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow()))
          .as("%s", operation)
          .isBetween(1, 60);
    }
  }

  @Test
  void givenMalformedUuidPathVariable_whenCallingEveryIdRoute_then400ProblemDetailDocumented()
      throws Exception {
    // Given: every operation with a UUID path parameter, called with a value that is no UUID
    Tenant tenant = seedTenant();
    List<Operation> idRoutes =
        OpenApiContract.operations(SecurityScheme.API_KEY).stream()
            .filter(Operation::hasUuidPathParameter)
            .toList();

    // When / Then: a 400 problem that names the parameter, documented for each operation
    for (Operation operation : idRoutes) {
      String path =
          operation.path(name -> operation.uuidPathParameter(name) ? MALFORMED_ID : "test.event");
      HttpRequest.Builder request =
          HttpRequest.newBuilder(base.resolve(path))
              .timeout(Duration.ofSeconds(20))
              .header("X-Api-Key", tenant.rawKey());
      if (operation.pathTemplate().endsWith("/replay")) {
        request.header("Idempotency-Key", "contract-uuid");
      }
      String body = ContractRequests.body(operation);
      request
          .header("Content-Type", JSON)
          .method(
              operation.httpMethod(),
              body == null
                  ? HttpRequest.BodyPublishers.noBody()
                  : HttpRequest.BodyPublishers.ofString(body));
      HttpResponse<String> response = send(request);
      OpenApiContract.expect(response, 400);
      String parameter =
          operation.pathParameters().stream()
              .filter(operation::uuidPathParameter)
              .findFirst()
              .orElseThrow();
      assertThat(detail(response))
          .as("%s", operation)
          .isEqualTo("Request parameter '" + parameter + "' has an invalid value");
    }
    assertThat(idRoutes).hasSize(15);
  }

  // ==================== CLIENT ERRORS FOUND UNDOCUMENTED BY THE AUDIT (L-04) ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"page=-1", "size=0", "size=101", "page=abc", "size=1.5"})
  void givenInvalidPagination_whenListingEndpoints_then400Documented(String query)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();

    // When
    HttpResponse<String> response = send(get(tenant, "/v1/endpoints?" + query));

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(detail(response)).doesNotContain("abc").doesNotContain("1.5");
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "PUT, Invalid.Type",
    "PUT, bad..type",
    "PUT, %20",
    "DELETE, Invalid.Type",
    "DELETE, bad..type",
    "DELETE, %20"
  })
  void givenInvalidEventType_whenPutOrDeleteSubscription_then400Documented(
      String method, String eventType) throws Exception {
    // Given: an endpoint of the project
    Tenant tenant = seedTenant();
    String endpoint = createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID());

    // When
    HttpResponse<String> response =
        send(
            authorized(tenant, "/v1/endpoints/" + endpoint + "/subscriptions/" + eventType)
                .method(method, HttpRequest.BodyPublishers.noBody()));

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(detail(response)).contains("eventType").doesNotContain("Invalid.Type");
  }

  @Test
  void givenOverlongEventType_whenPutOrDeleteSubscription_then400Documented() throws Exception {
    // Given: an event type of 129 characters
    Tenant tenant = seedTenant();
    String endpoint = createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID());
    String path = "/v1/endpoints/" + endpoint + "/subscriptions/" + "a".repeat(129);

    // When
    HttpResponse<String> put =
        send(authorized(tenant, path).PUT(HttpRequest.BodyPublishers.noBody()));
    HttpResponse<String> delete = send(authorized(tenant, path).DELETE());

    // Then
    OpenApiContract.expect(put, 400);
    OpenApiContract.expect(delete, 400);
  }

  @ParameterizedTest(name = "[{0}]")
  @ValueSource(strings = {"bad/key", "space key", "semi;colon", "dollar$", "a+b"})
  void givenInvalidIdempotencyKey_whenIngesting_then400Documented(String key) throws Exception {
    // Given: a raw request, so the header bytes are sent as they are
    Tenant tenant = seedTenant();
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Content-Type", JSON);
    headers.put("X-Api-Key", tenant.rawKey());
    headers.put("Idempotency-Key", key);
    byte[] body =
        ContractRequests.body(operation("post", "/v1/events")).getBytes(StandardCharsets.UTF_8);

    // When
    RawHttpResponse response = rawClient.send("POST", "/v1/events", headers, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 400);
    assertThat(response.bodyAsString()).contains("Idempotency-Key must be 1-128 characters");
    assertThat(mapper.readTree(response.bodyAsString()).path("detail").asString())
        .doesNotContain(key);
    assertThat(eventCount(tenant)).isZero();
  }

  @Test
  void givenIdempotencyKeyLongerThan128_whenIngesting_then400Documented() throws Exception {
    // Given
    Tenant tenant = seedTenant();
    HttpRequest.Builder request =
        authorized(tenant, "/v1/events")
            .header("Content-Type", JSON)
            .header("Idempotency-Key", "k".repeat(129))
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    ContractRequests.body(operation("post", "/v1/events"))));

    // When
    HttpResponse<String> response = send(request);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(eventCount(tenant)).isZero();
  }

  // ==================== OTHER DOCUMENTED CLIENT ERRORS ====================

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "POST, /v1/events",
    "POST, /v1/endpoints",
    "PATCH, /v1/endpoints/{endpointId}",
    "POST, /v1/deliveries/{deliveryId}/replay"
  })
  void givenUnsupportedContentType_whenSendingABody_then415Documented(
      String method, String template) throws Exception {
    // Given: a body declared as text
    Tenant tenant = seedTenant();
    Operation operation = operation(method.toLowerCase(), template);
    String endpoint = createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID());

    // When
    HttpResponse<String> response =
        send(
            ContractRequests.request(
                base,
                operation,
                UUID.fromString(endpoint),
                tenant.rawKey(),
                "{}".getBytes(StandardCharsets.UTF_8),
                "text/plain"));

    // Then: refused with the media type the operation accepts
    OpenApiContract.expect(response, 415);
    assertThat(response.headers().firstValue("Accept"))
        .hasValueSatisfying(accept -> assertThat(accept).contains(JSON));
  }

  @Test
  void givenDuplicateUrl_whenCreatingOrUpdatingEndpoint_then409Documented() throws Exception {
    // Given: two endpoints of the project
    Tenant tenant = seedTenant();
    String url = "https://8.8.8.8/" + UUID.randomUUID();
    createEndpoint(tenant, url);
    String other = createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID());

    // When: a second endpoint, and a change of the other one, with the first one's URL
    HttpResponse<String> created =
        send(
            authorized(tenant, "/v1/endpoints")
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"" + url + "\"}")));
    HttpResponse<String> updated =
        send(
            authorized(tenant, "/v1/endpoints/" + other)
                .header("Content-Type", JSON)
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"url\":\"" + url + "\"}")));

    // Then
    OpenApiContract.expect(created, 409);
    OpenApiContract.expect(updated, 409);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoints WHERE project_id = ?",
                Integer.class,
                tenant.project()))
        .isEqualTo(2);
  }

  // ==================== CACHING OF ENDPOINT DATA (CodeRabbit PR #35, follow-up)
  // ====================

  /**
   * Every endpoint and subscription response that carries project data forbids caches to store it:
   * the body belongs to the project of the {@code X-Api-Key}, the list URL is the same for every
   * project, and {@code X-Api-Key} is not {@code Authorization}, so RFC 9111 would let a shared
   * cache reuse it for another key. Create and rotate (signing secrets) already did.
   */
  @Test
  void givenEndpointAndSubscription_whenReadingUpdatingOrSubscribing_thenEachResponseIsNoStore()
      throws Exception {
    // Given: a project with one endpoint
    Tenant tenant = seedTenant();
    String endpoint = createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID());
    String path = "/v1/endpoints/" + endpoint;
    String subscription = path + "/subscriptions/" + ContractRequests.EVENT_TYPE;

    // When: every endpoint and subscription operation that answers with project data
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    responses.put("GET /v1/endpoints", send(get(tenant, "/v1/endpoints")));
    responses.put("GET " + path, send(get(tenant, path)));
    responses.put(
        "PATCH " + path,
        send(
            authorized(tenant, path)
                .header("Content-Type", JSON)
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"description\":\"c\"}"))));
    responses.put(
        "PUT (new) " + subscription,
        send(authorized(tenant, subscription).PUT(HttpRequest.BodyPublishers.noBody())));
    responses.put(
        "PUT (existing) " + subscription,
        send(authorized(tenant, subscription).PUT(HttpRequest.BodyPublishers.noBody())));
    responses.put("GET " + path + "/subscriptions", send(get(tenant, path + "/subscriptions")));

    // Then: each is its operation's documented 2xx and carries exactly no-store
    List<Integer> statuses = List.of(200, 200, 200, 201, 200, 200);
    int index = 0;
    for (Map.Entry<String, HttpResponse<String>> entry : responses.entrySet()) {
      OpenApiContract.expect(entry.getValue(), statuses.get(index++));
      assertThat(entry.getValue().headers().allValues("Cache-Control"))
          .as(entry.getKey())
          .containsExactly("no-store");
    }
  }

  // ==================== IMPLICIT HEAD AND OPTIONS (CodeRabbit PR #35, M5) ====================

  @Test
  void givenApiKey_whenHeadOnEveryGetOperation_thenAnsweredAsThatGetWithoutBody() throws Exception {
    // Given: a project with one endpoint, so its routes answer 200 and the others 404
    Tenant tenant = seedTenant();
    UUID endpoint = UUID.fromString(createEndpoint(tenant, "https://8.8.8.8/" + UUID.randomUUID()));
    List<Operation> getOperations =
        OpenApiContract.operations(SecurityScheme.API_KEY).stream()
            .filter(operation -> "get".equals(operation.method()))
            .toList();

    // When / Then: HEAD gets the GET operation's documented status and headers, without a body
    List<Integer> statuses = new ArrayList<>();
    for (Operation operation : getOperations) {
      HttpResponse<String> get =
          send(ContractRequests.request(base, operation, endpoint, tenant.rawKey()));
      HttpResponse<String> head =
          send(
              ContractRequests.request(base, operation, endpoint, tenant.rawKey())
                  .method("HEAD", HttpRequest.BodyPublishers.noBody()));
      OpenApiContract.expect(head, get.statusCode());
      assertThat(head.body()).as("HEAD %s", operation).isEmpty();
      for (String header : List.of("Content-Type", "Cache-Control", "Allow")) {
        assertThat(head.headers().firstValue(header))
            .as("HEAD %s %s", operation, header)
            .isEqualTo(get.headers().firstValue(header));
      }
      statuses.add(head.statusCode());
    }
    assertThat(getOperations).hasSize(9);
    assertThat(statuses).contains(200, 404);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1/events",
        "/v1/endpoints/%s/enable",
        "/v1/endpoints/%s/rotate-secret",
        "/v1/deliveries/%s/replay"
      })
  void givenApiKey_whenHeadOnPathWithoutGetOperation_then405WithAllow(String route)
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    String path = route.formatted(UUID.randomUUID());

    // When
    HttpResponse<String> response =
        send(authorized(tenant, path).method("HEAD", HttpRequest.BodyPublishers.noBody()));

    // Then: HEAD is an unsupported method there, like any other
    OpenApiContract.expectUnmatched(response, "HEAD", path, 405);
    assertThat(response.headers().firstValue("Allow")).hasValue("POST");
  }

  @Test
  void givenApiKey_whenOptionsOnEveryDocumentedPath_then200WithAllowListingItsMethods()
      throws Exception {
    // Given: every documented path and its documented methods
    Tenant tenant = seedTenant();
    Map<String, Set<String>> methodsByTemplate = new LinkedHashMap<>();
    OpenApiContract.operations(SecurityScheme.API_KEY)
        .forEach(operation ->
            methodsByTemplate
                .computeIfAbsent(operation.pathTemplate(), template -> new TreeSet<>())
                .add(operation.httpMethod()));

    // When / Then: an empty 200 whose Allow lists the path's methods, HEAD with GET, and OPTIONS
    for (Map.Entry<String, Set<String>> entry : methodsByTemplate.entrySet()) {
      Operation any = operation(entry.getValue().iterator().next().toLowerCase(), entry.getKey());
      String path = ContractRequests.path(any, UUID.randomUUID());
      HttpResponse<String> response =
          send(authorized(tenant, path).method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
      OpenApiContract.expectUnmatched(response, "OPTIONS", path, 200);
      Set<String> expected = new TreeSet<>(entry.getValue());
      if (expected.contains("GET")) expected.add("HEAD");
      expected.add("OPTIONS");
      assertThat(Set.of(response.headers().firstValue("Allow").orElseThrow().split(",")))
          .as("OPTIONS %s", path)
          .containsExactlyInAnyOrderElementsOf(expected);
      assertThat(response.body()).as("OPTIONS %s", path).isEmpty();
    }
    assertThat(methodsByTemplate).hasSize(15);
  }

  // ==================== DOCUMENTED EXAMPLES ====================

  @Test
  void givenProblemComponentExamples_whenReproducedOverHttp_thenBodiesMatchDocumentedExamples()
      throws Exception {
    // Given
    Tenant tenant = seedTenant();
    String event = ContractRequests.body(operation("post", "/v1/events"));

    // When / Then: Unauthorized
    HttpResponse<String> unauthorized =
        send(HttpRequest.newBuilder(base.resolve("/v1/endpoints")).GET());
    OpenApiContract.expect(unauthorized, 401);
    OpenApiContract.expectExample(unauthorized, "Unauthorized");
    // Then: BadRequest
    HttpResponse<String> badRequest = send(get(tenant, "/v1/deliveries/" + MALFORMED_ID));
    OpenApiContract.expect(badRequest, 400);
    OpenApiContract.expectExample(badRequest, "BadRequest");
    // Then: NotFound
    HttpResponse<String> notFound = send(get(tenant, "/v1/deliveries/" + UUID.randomUUID()));
    OpenApiContract.expect(notFound, 404);
    OpenApiContract.expectExample(notFound, "NotFound");
    // Then: Conflict (an Idempotency-Key reused with other data)
    OpenApiContract.expect(send(ingest(tenant, "example-key", event)), 202);
    HttpResponse<String> conflict =
        send(
            ingest(
                tenant,
                "example-key",
                "{\"eventType\":\""
                    + ContractRequests.EVENT_TYPE
                    + "\","
                    + "\"data\":{\"changed\":true}}"));
    OpenApiContract.expect(conflict, 409);
    OpenApiContract.expectExample(conflict, "Conflict");
    // Then: UnsupportedMediaType
    HttpResponse<String> unsupported =
        send(
            authorized(tenant, "/v1/events")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(event)));
    OpenApiContract.expect(unsupported, 415);
    OpenApiContract.expectExample(unsupported, "UnsupportedMediaType");
    // Then: PayloadTooLarge (the default body cap)
    HttpResponse<String> tooLarge =
        send(
            authorized(tenant, "/v1/events")
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofByteArray(jsonOfLength(BODY_CAP + 1))));
    OpenApiContract.expect(tooLarge, 413);
    OpenApiContract.expectExample(tooLarge, "PayloadTooLarge");
    // Then: MethodNotAllowed and PathRejected, for requests that match no operation
    HttpResponse<String> notAllowed = send(authorized(tenant, "/v1/events").DELETE());
    OpenApiContract.expectUnmatched(notAllowed, "DELETE", "/v1/events", 405);
    OpenApiContract.expectExample(notAllowed, "MethodNotAllowed");
    RawHttpResponse rejected =
        rawClient.send("GET", "//v1/endpoints", Map.of("X-Api-Key", tenant.rawKey()), new byte[0]);
    OpenApiContract.expectUnmatched(rejected, "GET", "//v1/endpoints", 400);
    OpenApiContract.expectExample(rejected, "PathRejected");
    // Then: RateLimited, once the remaining allowance is spent
    HttpResponse<String> limited = null;
    for (int request = 0; request <= QUOTA && limited == null; request++) {
      HttpResponse<String> response = send(get(tenant, "/v1/endpoints"));
      if (response.statusCode() == 429) limited = response;
    }
    assertThat(limited).isNotNull();
    OpenApiContract.expect(limited, 429);
    OpenApiContract.expectExample(limited, "RateLimited");
  }

  // ==================== HELPERS ====================

  /** A project with one API key. */
  private record Tenant(UUID project, String rawKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_statuscontractsecret0001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'status-contract')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "status-contract-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'contract',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, rawKey);
  }

  private String createEndpoint(Tenant tenant, String url) throws Exception {
    HttpResponse<String> response =
        send(
            authorized(tenant, "/v1/endpoints")
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"" + url + "\"}")));
    OpenApiContract.expect(response, 201);
    String body = response.body();
    int start = body.indexOf("\"id\":\"") + 6;
    return body.substring(start, body.indexOf('"', start));
  }

  private int eventCount(Tenant tenant) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, tenant.project());
  }

  private static Operation operation(String method, String template) {
    return OpenApiContract.operations(SecurityScheme.API_KEY).stream()
        .filter(operation -> operation.method().equals(method))
        .filter(operation -> operation.pathTemplate().equals(template))
        .findFirst()
        .orElseThrow();
  }

  private HttpRequest.Builder authorized(Tenant tenant, String path) {
    return HttpRequest.newBuilder(base.resolve(path))
        .timeout(Duration.ofSeconds(20))
        .header("X-Api-Key", tenant.rawKey());
  }

  private HttpRequest.Builder get(Tenant tenant, String path) {
    return authorized(tenant, path).GET();
  }

  private HttpRequest.Builder ingest(Tenant tenant, String key, String body) {
    return authorized(tenant, "/v1/events")
        .header("Content-Type", JSON)
        .header("Idempotency-Key", key)
        .POST(HttpRequest.BodyPublishers.ofString(body));
  }

  private String detail(HttpResponse<String> response) {
    return mapper.readTree(response.body()).path("detail").asString();
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** A syntactically valid event body of exactly {@code length} UTF-8 bytes. */
  private static byte[] jsonOfLength(int length) {
    String prefix = "{\"eventType\":\"contract.event\",\"data\":{\"pad\":\"";
    String suffix = "\"}}";
    byte[] body = new byte[length];
    byte[] head = prefix.getBytes(StandardCharsets.UTF_8);
    byte[] tail = suffix.getBytes(StandardCharsets.UTF_8);
    Arrays.fill(body, (byte) 'a');
    System.arraycopy(head, 0, body, 0, head.length);
    System.arraycopy(tail, 0, body, length - tail.length, tail.length);
    return body;
  }
}
