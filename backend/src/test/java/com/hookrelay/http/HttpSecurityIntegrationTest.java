package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.auth.RateLimitProperties;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.http.RawHttpClient;
import com.hookrelay.testsupport.http.RawHttpResponse;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HttpSecurityIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String KEY_A = "hr_live_testaaa_abcdefghijklmnopqrstuvwx";
  private static final String KEY_B = "hr_live_testbbb_abcdefghijklmnopqrstuvwx";
  private static final String CONTEXT_PATH = "/relay";
  private static final String FILTER_401_DETAIL = "A valid X-Api-Key header is required.";
  private static final String PATH_400_DETAIL = "Request path is not acceptable";
  private static final String CHALLENGE = "ApiKey realm=\"hookrelay\"";
  private static final String EVENT_DATA_413_DETAIL =
      "Serialized event data exceeds the configured maximum of 512 bytes.";
  private static final byte[] NO_BODY = new byte[0];
  private static final String ENDPOINTS = "/v1/endpoints";
  private static final String ENDPOINT = "/v1/endpoints/{endpointId}";
  private static final String SUBSCRIPTION = ENDPOINT + "/subscriptions/{eventType}";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("hookrelay.rate-limit.requests", () -> 10);
    r.add("hookrelay.http.max-request-bytes", () -> 1024);
    r.add("hookrelay.events.max-payload-bytes", () -> 512);
    r.add("server.servlet.context-path", () -> "/relay");
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private RateLimitProperties rateLimit;
  private HttpClient client;
  private RawHttpClient rawClient;
  private UUID projectA;

  @BeforeEach
  void seed() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    rawClient = new RawHttpClient("127.0.0.1", port);
    UUID org = UUID.randomUUID();
    projectA = UUID.randomUUID();
    UUID projectB = UUID.randomUUID();
    jdbc.update("DELETE FROM api_keys WHERE key_prefix IN ('testaaa','testbbb')");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'http-test')", org);
    for (UUID project : new UUID[] {projectA, projectB}) {
      jdbc.update(
          "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
          project,
          org,
          project.toString());
    }
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'test','testaaa',?)",
        UUID.randomUUID(),
        projectA,
        ApiKeyAuthService.sha256(KEY_A));
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'test','testbbb',?)",
        UUID.randomUUID(),
        projectB,
        ApiKeyAuthService.sha256(KEY_B));
  }

  @AfterEach
  void closeClient() {
    client.close();
  }

  private HttpResponse<String> request(String method, String path, String key, String body)
      throws Exception {
    return request(
        method,
        path,
        key,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
  }

  private HttpResponse<String> request(
      String method, String path, String key, HttpRequest.BodyPublisher body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/relay" + path))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json");
    if (key != null) builder.header("X-Api-Key", key);
    return client.send(builder.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode json(HttpResponse<String> response) {
    return mapper.readTree(response.body());
  }

  private void problem(HttpResponse<String> response, String pathTemplate, int status) {
    OpenApiContract.expect(
        response, CONTEXT_PATH, response.request().method(), pathTemplate, status);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
    assertThat(json(response).get("status").asInt()).isEqualTo(status);
    assertThat(json(response).get("detail").asString()).isNotBlank();
  }

  private String endpoint() throws Exception {
    var response =
        request(
            "POST",
            "/v1/endpoints",
            KEY_A,
            "{\"url\":\"https://8.8.8.8/" + UUID.randomUUID() + "\"}");
    OpenApiContract.expect(response, CONTEXT_PATH, "POST", "/v1/endpoints", 201);
    assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
    assertThat(json(response).get("signingSecret").asString()).startsWith("whsec_");
    return json(response).get("id").asString();
  }

  @Test
  void authenticatesAndRejectsRevokedKeysThroughRegisteredFilters() throws Exception {
    problem(request("GET", "/v1/endpoints", null, ""), ENDPOINTS, 401);
    problem(request("GET", "/v1/endpoints", "invalid", ""), ENDPOINTS, 401);
    OpenApiContract.expect(
        request("GET", "/v1/endpoints", KEY_A, ""), CONTEXT_PATH, "GET", ENDPOINTS, 200);
    jdbc.update("UPDATE api_keys SET revoked_at=clock_timestamp() WHERE project_id=?", projectA);
    problem(request("GET", "/v1/endpoints", KEY_A, ""), ENDPOINTS, 401);
  }

  @Test
  void isolatesAnExistingEndpointAcrossEveryOperation() throws Exception {
    String path = "/v1/endpoints/" + endpoint();
    OpenApiContract.expect(
        request("PUT", path + "/subscriptions/test.event", KEY_A, ""),
        CONTEXT_PATH,
        "PUT",
        SUBSCRIPTION,
        201);
    for (var method : new String[] {"GET", "PATCH", "DELETE"}) {
      problem(request(method, path, KEY_B, "{}"), ENDPOINT, 404);
    }
    for (var operation : new String[] {"enable", "disable", "rotate-secret"}) {
      problem(request("POST", path + "/" + operation, KEY_B, ""), ENDPOINT + "/" + operation, 404);
    }
    problem(request("PUT", path + "/subscriptions/test.event", KEY_B, ""), SUBSCRIPTION, 404);
    problem(request("DELETE", path + "/subscriptions/test.event", KEY_B, ""), SUBSCRIPTION, 404);
    problem(request("GET", path + "/subscriptions", KEY_B, ""), ENDPOINT + "/subscriptions", 404);
    var foreignList = request("GET", "/v1/endpoints", KEY_B, "");
    OpenApiContract.expect(foreignList, CONTEXT_PATH, "GET", ENDPOINTS, 200);
    assertThat(json(foreignList).get("endpoints").isEmpty()).isTrue();
    var owned = request("GET", path, KEY_A, "");
    OpenApiContract.expect(owned, CONTEXT_PATH, "GET", ENDPOINT, 200);
    assertThat(json(owned).get("enabled").asBoolean()).isTrue();
    var subscriptions = request("GET", path + "/subscriptions", KEY_A, "");
    OpenApiContract.expect(subscriptions, CONTEXT_PATH, "GET", ENDPOINT + "/subscriptions", 200);
    assertThat(json(subscriptions).get("total").asInt()).isEqualTo(1);
    assertThat(owned.body()).doesNotContain("whsec_", "signingSecret", "ciphertext", "nonce");
    var rotated = request("POST", path + "/rotate-secret", KEY_A, "");
    OpenApiContract.expect(rotated, CONTEXT_PATH, "POST", ENDPOINT + "/rotate-secret", 200);
    assertThat(rotated.headers().firstValue("Cache-Control")).contains("no-store");
    assertThat(json(rotated).get("signingSecret").asString()).startsWith("whsec_");
  }

  @Test
  void returns413ForKnownAndUnknownLengthBodiesOnEveryWriteApi() throws Exception {
    byte[] big =
        ("{\"description\":\"" + "a".repeat(2000) + "\"}").getBytes(StandardCharsets.UTF_8);
    String endpointPath = "/v1/endpoints/" + endpoint();
    String[] paths = {"/v1/events", "/v1/endpoints", endpointPath};
    String[] templates = {"/v1/events", ENDPOINTS, ENDPOINT};
    String[] methods = {"POST", "POST", "PATCH"};
    for (int i = 0; i < paths.length; i++) {
      problem(
          request(methods[i], paths[i], KEY_A, HttpRequest.BodyPublishers.ofByteArray(big)),
          templates[i],
          413);
      var streamed = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big));
      assertThat(streamed.contentLength()).isEqualTo(-1);
      problem(request(methods[i], paths[i], KEY_A, streamed), templates[i], 413);
    }
  }

  @Test
  void validJsonReportsFieldLengthValidation() throws Exception {
    var body =
        mapper
            .createObjectNode()
            .put("url", "https://8.8.8.8/hook")
            .put("description", "a".repeat(161));
    var response = request("POST", "/v1/endpoints", KEY_A, mapper.writeValueAsString(body));
    problem(response, ENDPOINTS, 400);
    assertThat(json(response).get("errors")).as(response.body()).isNotNull();
    assertThat(json(response).get("errors").get("description").asString())
        .contains("must not exceed");
  }

  /**
   * Contract change of R2.1 (ruling X-07): default-deny turns the unauthenticated answer for
   * management paths that are not exposed from 404 into the filter's 401; with a key they stay 404.
   */
  @ParameterizedTest
  @ValueSource(strings = {"/actuator/metrics", "/actuator/prometheus", "/actuator/info"})
  void givenManagementPaths_whenUnauthenticated_thenReturns401AndAuthenticatedReturns404(
      String path) throws Exception {
    // Given: a management endpoint that is not exposed, supplied by the source

    // When
    RawHttpResponse anonymous = raw("GET", path, null, NO_BODY);
    RawHttpResponse authenticated = raw("GET", path, KEY_A, NO_BODY);

    // Then
    assertUnmatchedChallenge(anonymous, "GET", path);
    assertUnmatchedProblem(authenticated, "GET", path, 404);
  }

  @Test
  void concurrentHttpRequestsReturnExactQuotaAndRetryAfterThenRecover() throws Exception {
    var responses = new ArrayList<HttpResponse<String>>();
    try (var executor = Executors.newFixedThreadPool(8)) {
      var futures = new ArrayList<Future<HttpResponse<String>>>();
      for (int i = 0; i < 24; i++) {
        futures.add(executor.submit(() -> request("GET", "/v1/endpoints", KEY_A, "")));
      }
      for (var future : futures) responses.add(future.get(20, TimeUnit.SECONDS));
    }
    assertThat(responses.stream().filter(r -> r.statusCode() == 200)).hasSize(10);
    assertThat(responses.stream().filter(r -> r.statusCode() == 429)).hasSize(14);
    for (var response : responses) {
      if (response.statusCode() != 429) {
        OpenApiContract.expect(response, CONTEXT_PATH, "GET", ENDPOINTS, 200);
        continue;
      }
      problem(response, ENDPOINTS, 429);
      int retryAfter = Integer.parseInt(response.headers().firstValue("Retry-After").orElseThrow());
      assertThat(retryAfter).isBetween(1, 60);
      assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
    }
    OpenApiContract.expect(
        request("GET", "/v1/endpoints", KEY_B, ""), CONTEXT_PATH, "GET", ENDPOINTS, 200);
    jdbc.update(
        "UPDATE project_request_limits SET window_end=clock_timestamp()-interval '1 second' WHERE project_id=?",
        projectA);
    OpenApiContract.expect(
        request("GET", "/v1/endpoints", KEY_A, ""), CONTEXT_PATH, "GET", ENDPOINTS, 200);
  }

  // ==================== ADMISSION: RATE-LIMIT CONTRACT AND LAST-USED SAMPLING ====================

  /**
   * The filter's 429 (remediation step R5.3 review): the shared problem shape of {@code
   * ApiExceptionHandler} and every header a client needs to back off.
   */
  @Test
  void givenRateLimited_whenRequest_thenProblemDetailFieldsAndHeadersComplete() throws Exception {
    // Given: project A has used its whole allowance of the current window
    String path = "/v1/endpoints";
    for (int i = 0; i < rateLimit.requests(); i++) {
      OpenApiContract.expect(raw("GET", path, KEY_A, NO_BODY), "GET", ENDPOINTS, 200);
    }

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then: status, media type and headers
    OpenApiContract.expect(response, "GET", ENDPOINTS, 429);
    JsonNode problem = assertShapedProblem(response, 429, path);
    assertThat(response.header("Content-Type")).contains("application/problem+json");
    assertThat(response.header("Retry-After"))
        .hasValueSatisfying(
            value -> assertThat(Integer.parseInt(value)).isBetween(1, rateLimit.windowSeconds()));
    assertThat(response.header("Cache-Control")).contains("no-store");
    assertThat(response.header("WWW-Authenticate")).isEmpty();
    // Then: exactly the five documented members, nothing internal
    assertThat(problem.propertyNames())
        .containsExactlyInAnyOrder("type", "title", "status", "detail", "timestamp");
    assertThat(problem.get("title").asString()).isEqualTo("Too Many Requests");
    assertThat(problem.get("detail").asString()).isEqualTo("Project request limit exceeded");
    assertThat(Instant.parse(problem.get("timestamp").asString()))
        .isBetween(Instant.now().minusSeconds(60), Instant.now().plusSeconds(5));
  }

  @Test
  void givenRequestsWithinSamplingWindow_whenAuthenticatedThroughFilter_thenKeyRowWrittenOnce()
      throws Exception {
    // Given: the key's first request writes last_used_at
    OpenApiContract.expect(raw("GET", "/v1/endpoints", KEY_A, NO_BODY), "GET", ENDPOINTS, 200);
    String versionAfterFirstUse = apiKeyRowVersion("testaaa");
    assertThat(
            jdbc.queryForObject(
                "SELECT last_used_at IS NOT NULL FROM api_keys WHERE key_prefix = 'testaaa'",
                Boolean.class))
        .isTrue();

    // When: more requests inside the default 60 s sampling window
    for (int i = 0; i < 5; i++) {
      OpenApiContract.expect(raw("GET", "/v1/endpoints", KEY_A, NO_BODY), "GET", ENDPOINTS, 200);
    }

    // Then: the wired service did not rewrite the row again
    assertThat(apiKeyRowVersion("testaaa")).isEqualTo(versionAfterFirstUse);
  }

  // ==================== ADMISSION: PATH-PARAMETER AND ENCODED PREFIX BYPASS ====================

  @Test
  void givenPathParameterInPrefix_whenPostWithoutKey_thenFilterRejects401WithChallenge()
      throws Exception {
    // Given
    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

    // When
    RawHttpResponse response = raw("POST", "/v1;x/events", null, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 401);
    assertFilterChallenge(response, "/v1;x/events");
  }

  @Test
  void givenPathParameterInPrefix_whenOversizedBodyWithKey_thenReturns413() throws Exception {
    // Given
    byte[] body = jsonOfLength(1025);

    // When
    RawHttpResponse response = raw("POST", "/v1;x/events", KEY_A, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 413);
    assertAdmissionProblem(response, 413, "/v1;x/events");
  }

  @Test
  void givenPercentEncodedPrefix_whenPostWithoutKey_thenFilterRejects401() throws Exception {
    // Given
    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

    // When
    RawHttpResponse response = raw("POST", "/%76%31/events", null, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 401);
    assertFilterChallenge(response, "/%76%31/events");
  }

  @Test
  void givenPercentEncodedPrefix_whenOversizedBodyWithKey_thenReturns413() throws Exception {
    // Given
    byte[] body = jsonOfLength(1025);

    // When
    RawHttpResponse response = raw("POST", "/%76%31/events", KEY_A, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 413);
    assertAdmissionProblem(response, 413, "/%76%31/events");
  }

  // ==================== FIREWALL: NON-CANONICAL PATHS THE FILTERS ADMIT (D-A16)
  // ====================

  /**
   * Decision D-A16 (step A.2 of {@code docs/AUTH_PLAN.md}, ADR-029): a request the admission
   * filters accept (a valid key, an acceptable body) on a {@code ;}-parameter path now meets Spring
   * Security's {@code StrictHttpFirewall}, which rejects it with the admission filter's own 400
   * problem instead of serving {@code POST /v1/events}. No event is stored.
   */
  @Test
  void givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem()
      throws Exception {
    // Given
    byte[] body = "{\"eventType\":\"test.event\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);

    // When
    RawHttpResponse response = raw("POST", "/v1;x/events", KEY_A, body);

    // Then
    OpenApiContract.expectUnmatched(response, "POST", "/v1;x/events", 400);
    assertPathRejected(response, "/v1;x/events");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, projectA))
        .isZero();
  }

  /**
   * The firewall's other URL rules (D-A16) on paths the admission filter resolves and admits: an
   * encoded percent sign, an encoded period or semicolon, a path parameter on the last segment and
   * an encoded line separator. Each answers the documented 400 problem.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1/endpoints/%25",
        "/v1/endpoints/a%2Eb",
        "/v1/endpoints/a%3Bb",
        "/v1/endpoints;x",
        "/v1/endpoints/%E2%80%A8"
      })
  void givenEncodedPercentInPath_whenValidRequestWithKey_then400PathRejectedProblem(String path)
      throws Exception {
    // Given: a valid key and the path supplied by the source

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, "GET", path, 400);
    assertPathRejected(response, path);
  }

  /**
   * The firewall's method rule (D-A16): a method outside {@code DELETE, GET, HEAD, OPTIONS, PATCH,
   * POST, PUT} that the admission filter authenticates is refused with the same 400 problem.
   */
  @ParameterizedTest
  @ValueSource(strings = {"PROPFIND", "CONNECTX"})
  void givenNonStandardMethod_whenValidRequestWithKey_then400PathRejectedProblem(String method)
      throws Exception {
    // Given: a valid key and a method outside the firewall's allowed set

    // When
    RawHttpResponse response = raw(method, "/v1/endpoints", KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, method, "/v1/endpoints", 400);
    assertPathRejected(response, method + " /v1/endpoints");
  }

  // ==================== ADMISSION: NON-CANONICAL PATHS ARE REJECTED ====================

  @Test
  void givenDoubleSlashPath_whenRequestWithKey_thenRejected400() throws Exception {
    // Given
    String path = "//v1/endpoints";

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, "GET", path, 400);
    assertPathRejected(response, path);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/actuator/../v1/endpoints", "/actuator/%2e%2e/v1/endpoints"})
  void givenDotSegmentPath_whenRequestWithKey_thenRejected400(String path) throws Exception {
    // Given: a valid key and the dot-segment path supplied by the source

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, "GET", path, 400);
    assertPathRejected(response, path);
  }

  /**
   * Non-canonical request-targets outside the matrix that Tomcat passes to the application, so the
   * admission filter must reject them itself: a doubled slash before the context path (Tomcat
   * reports the context path without it, so the URI no longer starts with it), a segment holding
   * only a path parameter, a {@code .} segment, a {@code ..} segment inside the context path that
   * would otherwise normalize onto the probe allowlist, and an encoded DEL control character.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "//relay/v1/endpoints",
        "/relay/;x/v1/endpoints",
        "/relay/actuator/./health",
        "/foo/../relay/actuator/health",
        "/relay/v1/endpoints%7F"
      })
  void givenOtherNonCanonicalTarget_whenRequestWithKey_thenRejected400(String target)
      throws Exception {
    // Given: a valid key and the full request-target (context path included) from the source

    // When
    RawHttpResponse response = rawTarget("GET", target, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, "GET", target, 400);
    assertPathRejected(response, target);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/v1%2Fendpoints", "/v1/endpoints%00", "/v1/%zz/x"})
  void givenEncodedSlashNulOrMalformedEscape_whenRequest_thenReturns400(String path)
      throws Exception {
    // Given: a valid key and the encoded path supplied by the source

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then (Tomcat may answer before the application filters run, so only the status is fixed)
    OpenApiContract.expectContainerRejection(response, 400);
  }

  // ==================== ADMISSION: DEFAULT DENY OUTSIDE THE PROBE ALLOWLIST ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/V1/endpoints",
        "/actuator/health.",
        "/actuator/health/",
        "/actuator/metrics",
        "/",
        "/error",
        "/nope"
      })
  void givenUnknownOrMixedCasePath_whenRequestWithoutKey_thenReturns401(String path)
      throws Exception {
    // Given: no key and the non-allowlisted path supplied by the source

    // When
    RawHttpResponse response = raw("GET", path, null, NO_BODY);

    // Then
    assertUnmatchedChallenge(response, "GET", path);
  }

  @Test
  void givenHealthProbePath_whenOptionsWithoutKey_thenReturns401() throws Exception {
    // Given
    String probePath = "/actuator/health";

    // When
    RawHttpResponse response = raw("OPTIONS", probePath, null, NO_BODY);

    // Then
    assertUnmatchedChallenge(response, "OPTIONS", probePath);
  }

  @Test
  void givenApiPath_whenHeadWithoutKey_thenReturns401WithChallenge() throws Exception {
    // Given: a path without a GET operation, so HEAD matches no operation there (HEAD on a GET
    // path is that GET operation; ApiStatusContractIntegrationTest proves it)
    String apiPath = "/v1/events";

    // When
    RawHttpResponse response = raw("HEAD", apiPath, null, NO_BODY);

    // Then (a HEAD response carries no body, so status and headers are asserted)
    OpenApiContract.expectUnmatched(response, "HEAD", apiPath, 401);
    assertChallengeHeaders(response, "HEAD /v1/events");
  }

  @Test
  void givenGetPath_whenHeadWithoutKey_thenReturns401LikeTheGetOperation() throws Exception {
    // Given
    String apiPath = "/v1/endpoints";

    // When
    RawHttpResponse response = raw("HEAD", apiPath, null, NO_BODY);

    // Then: admission answers before routing, with the GET operation's documented 401
    OpenApiContract.expect(response, "HEAD", apiPath, 401);
    assertChallengeHeaders(response, "HEAD /v1/endpoints");
  }

  @Test
  void givenApiPath_whenOptionsWithoutKey_thenReturns401WithChallenge() throws Exception {
    // Given
    String apiPath = "/v1/events";

    // When
    RawHttpResponse response = raw("OPTIONS", apiPath, null, NO_BODY);

    // Then
    assertUnmatchedChallenge(response, "OPTIONS", apiPath);
  }

  @Test
  void givenMixedCasePath_whenRequestWithKey_thenReturns404() throws Exception {
    // Given
    String path = "/V1/endpoints";

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    assertUnmatchedProblem(response, "GET", path, 404);
  }

  @Test
  void givenTraceMethod_whenRequest_thenReturns405() throws Exception {
    // Given
    String method = "TRACE";

    // When
    RawHttpResponse response = raw(method, "/v1/events", null, NO_BODY);

    // Then (Tomcat refuses TRACE before the filters run; its error dispatch to /error passes the
    // admission filters unchallenged, so the 405 is not turned into a 401)
    OpenApiContract.expectContainerRejection(response, 405);
    assertThat(response.header("WWW-Authenticate")).isEmpty();
  }

  // ==================== ADMISSION: FORMER PROBE PATHS AND LEGITIMATE PATHS ====================

  /**
   * Contract change of R6.1 (ruling X-07, ADR-016 amendment): Actuator moved to the private
   * management port, so the three health probe paths lost their exemption on the public listener.
   * Without a key they get the filter's 401 like every other path; the probes are served on the
   * management port ({@code ManagementExposureIntegrationTest}).
   */
  @ParameterizedTest
  @CsvSource({
    "GET, /actuator/health",
    "GET, /actuator/health/liveness",
    "GET, /actuator/health/readiness",
    "GET, /actuator/health;x",
    "HEAD, /actuator/health"
  })
  void givenHealthProbePaths_whenGetOrHeadWithoutKey_thenReturns401(String method, String path)
      throws Exception {
    // Given: no key and the former probe method and path supplied by the source

    // When
    RawHttpResponse response = raw(method, path, null, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, method, path, 401);
    assertChallengeHeaders(response, method + " " + path);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/actuator/health", "/actuator/health/readiness"})
  void givenHealthProbePaths_whenGetWithKey_thenReturns404(String path) throws Exception {
    // Given: a valid key and a former probe path supplied by the source

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then: the public listener serves no Actuator endpoint at all
    assertUnmatchedProblem(response, "GET", path, 404);
  }

  @Test
  void givenValidUtf8Segment_whenRequestWithKey_thenReturns404NotBadRequest() throws Exception {
    // Given
    String path = "/v1/caf%C3%A9";

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    assertUnmatchedProblem(response, "GET", path, 404);
  }

  @Test
  void givenUnknownPath_whenRequestWithKey_thenReturns404ProblemDetail() throws Exception {
    // Given
    String path = "/v1/nope";

    // When
    RawHttpResponse response = raw("GET", path, KEY_A, NO_BODY);

    // Then
    assertUnmatchedProblem(response, "GET", path, 404);
  }

  // ==================== ERROR CONTRACT: TYPED CLIENT ERRORS ====================

  @Test
  void givenOversizedEventDataWithinBodyCap_whenPost_thenReturns413ProblemMentioningEventData()
      throws Exception {
    // Given: a 700-byte body, under the 1024-byte body cap, whose data serializes above 512 bytes
    byte[] body = jsonOfLength(700);

    // When
    RawHttpResponse response = raw("POST", "/v1/events", KEY_A, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 413);
    JsonNode problem = assertShapedProblem(response, 413, "POST /v1/events");
    assertThat(problem.get("detail").asString()).isEqualTo(EVENT_DATA_413_DETAIL);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, projectA))
        .isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1/endpoints?page=-1",
        "/v1/endpoints?size=0",
        "/v1/endpoints?size=101",
        "/v1/endpoints?page=abc"
      })
  void givenInvalidPagination_whenListWithKey_thenReturns400ProblemDetail(String target)
      throws Exception {
    // Given: a valid key and the invalid page/size query supplied by the source

    // When
    RawHttpResponse response = raw("GET", target, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expect(response, "GET", ENDPOINTS, 400);
    JsonNode problem = assertShapedProblem(response, 400, "GET " + target);
    assertThat(problem.get("detail").asString()).doesNotContain("abc");
  }

  @Test
  void givenInvalidEventType_whenSubscribeWithKey_thenReturns400ProblemDetail() throws Exception {
    // Given
    String path = "/v1/endpoints/" + endpoint() + "/subscriptions/Invalid.Type";

    // When
    RawHttpResponse response = raw("PUT", path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expect(response, "PUT", SUBSCRIPTION, 400);
    JsonNode problem = assertShapedProblem(response, 400, "PUT " + path);
    assertThat(problem.get("detail").asString())
        .isEqualTo(
            "eventType must be lowercase and contain only letters, numbers, dots, underscores or"
                + " hyphens");
  }

  // ==================== ERROR CONTRACT: INHERITED SPRING MVC MAPPINGS ====================

  @ParameterizedTest
  @CsvSource({
    "GET, /v1/endpoints/not-a-uuid, /v1/endpoints/{endpointId}",
    "DELETE, /v1/endpoints/not-a-uuid, /v1/endpoints/{endpointId}",
    "POST, /v1/endpoints/not-a-uuid/disable, /v1/endpoints/{endpointId}/disable",
    "POST, /v1/endpoints/not-a-uuid/rotate-secret, /v1/endpoints/{endpointId}/rotate-secret",
    "PUT, /v1/endpoints/not-a-uuid/subscriptions/test.event,"
        + " /v1/endpoints/{endpointId}/subscriptions/{eventType}",
    "DELETE, /v1/endpoints/not-a-uuid/subscriptions/test.event,"
        + " /v1/endpoints/{endpointId}/subscriptions/{eventType}",
    "GET, /v1/endpoints/not-a-uuid/subscriptions, /v1/endpoints/{endpointId}/subscriptions"
  })
  void givenNonUuidEndpointId_whenRequestWithKey_thenReturns400ProblemDetail(
      String method, String path, String template) throws Exception {
    // Given: a valid key and a path whose endpointId is not a UUID, supplied by the source

    // When
    RawHttpResponse response = raw(method, path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expect(response, method, template, 400);
    JsonNode problem = assertShapedProblem(response, 400, method + " " + path);
    assertThat(problem.get("title").asString()).isEqualTo("Bad Request");
    assertThat(problem.get("detail").asString())
        .isEqualTo("Request parameter 'endpointId' has an invalid value");
  }

  @Test
  void givenWrongMethod_whenRequestWithKey_thenReturns405ProblemDetail() throws Exception {
    // Given
    String path = "/v1/events";

    // When
    RawHttpResponse response = raw("DELETE", path, KEY_A, NO_BODY);

    // Then
    OpenApiContract.expectUnmatched(response, "DELETE", path, 405);
    JsonNode problem = assertShapedProblem(response, 405, "DELETE " + path);
    assertThat(problem.get("detail").asString()).doesNotContain("DELETE");
    assertThat(response.header("Allow")).hasValueSatisfying(v -> assertThat(v).contains("POST"));
  }

  @Test
  void givenUnsupportedMediaType_whenPostWithKey_thenReturns415ProblemDetail() throws Exception {
    // Given
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Content-Type", "text/x-hookrelay-probe");
    headers.put("X-Api-Key", KEY_A);
    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

    // When
    RawHttpResponse response = rawClient.send("POST", CONTEXT_PATH + "/v1/events", headers, body);

    // Then
    OpenApiContract.expect(response, "POST", "/v1/events", 415);
    JsonNode problem = assertShapedProblem(response, 415, "POST /v1/events text/x-hookrelay-probe");
    assertThat(problem.get("detail").asString()).doesNotContain("x-hookrelay-probe");
    assertThat(response.header("Accept"))
        .hasValueSatisfying(v -> assertThat(v).contains("application/json"));
  }

  // ==================== RAW HTTP HELPERS ====================

  /** Sends {@code CONTEXT_PATH + path} byte-for-byte. */
  private RawHttpResponse raw(String method, String path, String key, byte[] body)
      throws IOException {
    return rawTarget(method, CONTEXT_PATH + path, key, body);
  }

  /** Sends {@code target} byte-for-byte, without adding the context path. */
  private RawHttpResponse rawTarget(String method, String target, String key, byte[] body)
      throws IOException {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Content-Type", "application/json");
    if (key != null) {
      headers.put("X-Api-Key", key);
    }
    return rawClient.send(method, target, headers, body);
  }

  private JsonNode assertRawProblem(RawHttpResponse response, int status, String request) {
    assertThat(response.status())
        .as("%s -> %s", request, response.bodyAsString())
        .isEqualTo(status);
    assertThat(response.header("Content-Type"))
        .as("%s content type", request)
        .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
    JsonNode problem = mapper.readTree(response.bodyAsString());
    assertThat(problem.get("status").asInt()).isEqualTo(status);
    assertThat(problem.get("detail").asString()).isNotBlank();
    return problem;
  }

  /** A problem written by an admission filter: it also carries the {@code timestamp} property. */
  private JsonNode assertAdmissionProblem(RawHttpResponse response, int status, String request) {
    return assertShapedProblem(response, status, request);
  }

  /**
   * The shared problem shape of filter and controller errors: {@code type} {@code about:blank} and
   * a {@code timestamp} property in addition to status and detail.
   */
  private JsonNode assertShapedProblem(RawHttpResponse response, int status, String request) {
    JsonNode problem = assertRawProblem(response, status, request);
    assertThat(problem.get("type")).as("%s type", request).isNotNull();
    assertThat(problem.get("type").asString()).isEqualTo("about:blank");
    assertThat(problem.get("timestamp")).as("%s timestamp", request).isNotNull();
    assertThat(problem.get("timestamp").asString()).isNotBlank();
    return problem;
  }

  private void assertChallengeHeaders(RawHttpResponse response, String request) {
    assertThat(response.header("WWW-Authenticate")).as("%s challenge", request).contains(CHALLENGE);
    assertThat(response.header("Cache-Control")).as("%s cache", request).contains("no-store");
  }

  /** The admission filter's 401: problem body with its detail plus both challenge headers. */
  private void assertFilterChallenge(RawHttpResponse response, String request) {
    JsonNode problem = assertAdmissionProblem(response, 401, request);
    assertThat(problem.get("title").asString()).isEqualTo("Unauthorized");
    assertThat(problem.get("detail").asString()).as(request).isEqualTo(FILTER_401_DETAIL);
    assertChallengeHeaders(response, request);
  }

  /** The filter's 401 for a request that matches no documented operation. */
  private void assertUnmatchedChallenge(RawHttpResponse response, String method, String path) {
    OpenApiContract.expectUnmatched(response, method, path, 401);
    assertFilterChallenge(response, method + " " + path);
  }

  /** A problem for a request that matches no documented operation. */
  private void assertUnmatchedProblem(
      RawHttpResponse response, String method, String path, int status) {
    OpenApiContract.expectUnmatched(response, method, path, status);
    assertRawProblem(response, status, method + " " + path);
  }

  private void assertPathRejected(RawHttpResponse response, String request) {
    JsonNode problem = assertAdmissionProblem(response, 400, request);
    assertThat(problem.get("title").asString()).isEqualTo("Bad Request");
    assertThat(problem.get("detail").asString()).as(request).isEqualTo(PATH_400_DETAIL);
    assertThat(response.header("Cache-Control")).as("%s cache", request).contains("no-store");
    assertThat(response.header("WWW-Authenticate")).as("%s challenge", request).isEmpty();
  }

  private String apiKeyRowVersion(String prefix) {
    return jdbc.queryForObject(
        "SELECT xmin::text FROM api_keys WHERE key_prefix = ?", String.class, prefix);
  }

  /** A syntactically valid event body of exactly {@code length} UTF-8 bytes. */
  private static byte[] jsonOfLength(int length) {
    String prefix = "{\"eventType\":\"test.event\",\"data\":{\"pad\":\"";
    String suffix = "\"}}";
    byte[] body =
        (prefix + "a".repeat(length - prefix.length() - suffix.length()) + suffix)
            .getBytes(StandardCharsets.UTF_8);
    assertThat(body).hasSize(length);
    return body;
  }
}
