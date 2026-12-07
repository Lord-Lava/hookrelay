package com.hookrelay.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.OpenApiContract.Operation;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests of the contract harness itself ({@link OpenApiContract}, {@link ContractRequests})
 * against {@code docs/openapi.yaml}, with synthetic responses; no application runs. Each case is a
 * gap CodeRabbit found in PR #35 (M9 to M14): a harness that accepts a wrong response proves
 * nothing about the application.
 */
class OpenApiContractHarnessTest {

  private static final String DELIVERIES = "http://localhost/v1/deliveries";
  private static final String LIST_BODY = "{\"deliveries\":[],\"limit\":20}";
  private static final String UNAUTHORIZED_BODY =
      "{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,"
          + "\"detail\":\"A valid X-Api-Key header is required.\","
          + "\"timestamp\":\"2026-12-03T10:15:30Z\"}";
  private static final String PATH_REJECTED_BODY =
      "{\"type\":\"about:blank\",\"title\":\"Bad Request\",\"status\":400,"
          + "\"detail\":\"Request path is not acceptable\",\"timestamp\":\"2026-12-03T10:15:30Z\"}";
  private static final String BAD_REQUEST_BODY =
      "{\"type\":\"about:blank\",\"title\":\"Bad Request\",\"status\":400,"
          + "\"detail\":\"Request parameter 'endpointId' has an invalid value\","
          + "\"timestamp\":\"2026-12-03T10:15:30Z\"}";

  // ==================== JSON SHAPE TESTS (M11) ====================

  @Test
  void givenObjectSchema_whenBodyIsJsonArray_thenExpectFails() {
    // Given: GET /v1/deliveries documents an object with required deliveries and limit
    HttpResponse<String> response = deliveryList("application/json", "[]");

    // When / Then
    assertThatThrownBy(() -> OpenApiContract.expect(response, 200))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("is a JSON object");
  }

  @Test
  void givenObjectSchema_whenBodyIsDocumentedObject_thenExpectPasses() {
    // Given
    HttpResponse<String> response = deliveryList("application/json", LIST_BODY);

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, 200)).doesNotThrowAnyException();
  }

  // ==================== MEDIA TYPE TESTS (M13) ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "application/json",
        "Application/JSON",
        "application/json; charset=UTF-8",
        "APPLICATION/json;charset=utf-8"
      })
  void givenDocumentedTypeAndSubtype_whenComparedWithParameters_thenAccepted(String contentType) {
    // Given
    HttpResponse<String> response = deliveryList(contentType, LIST_BODY);

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, 200)).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"application/json-extra", "application/jsonx; charset=UTF-8", "text/json", "json"})
  void givenOtherOrInvalidMediaType_whenChecked_thenExpectFails(String contentType) {
    // Given
    HttpResponse<String> response = deliveryList(contentType, LIST_BODY);

    // When / Then
    assertThatThrownBy(() -> OpenApiContract.expect(response, 200))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Content-Type");
  }

  // ==================== BODY REPRESENTATION TESTS (M14) ====================

  @Test
  void givenByteArrayBody_whenItViolatesTheSchema_thenExpectFails() {
    // Given: the same wrong body as bytes
    HttpResponse<byte[]> response =
        response("GET", DELIVERIES, 200, listHeaders("application/json"), bytes("{\"limit\":20}"));

    // When / Then: the bytes reach the content checks
    assertThatThrownBy(() -> OpenApiContract.expect(response, 200))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("required members");
  }

  @Test
  void givenByteArrayBody_whenDocumented_thenExpectPasses() {
    // Given
    HttpResponse<byte[]> response =
        response("GET", DELIVERIES, 200, listHeaders("application/json"), bytes(LIST_BODY));

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, 200)).doesNotThrowAnyException();
  }

  @Test
  void givenUnsupportedBodyRepresentation_whenNotHead_thenExpectFailsExplicitly() {
    // Given: a body type the harness cannot read, and a discarded (null) body
    HttpResponse<Integer> number =
        response("GET", DELIVERIES, 200, listHeaders("application/json"), 42);
    HttpResponse<Void> discarded =
        response("GET", DELIVERIES, 200, listHeaders("application/json"), null);

    // When / Then
    assertThatThrownBy(() -> OpenApiContract.expect(number, 200))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("java.lang.Integer body cannot be checked");
    assertThatThrownBy(() -> OpenApiContract.expect(discarded, 200))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("null body cannot be checked");
  }

  @Test
  void givenHeadResponse_whenChecked_thenAnsweredAsGetWithoutBodyCheck() {
    // Given: a HEAD response carries the GET operation's headers and no body
    HttpResponse<Void> response =
        response("HEAD", DELIVERIES, 200, listHeaders("application/json"), null);

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, 200)).doesNotThrowAnyException();
  }

  // ==================== CONTEXT PATH TESTS (M12) ====================

  @ParameterizedTest
  @CsvSource({
    "http://localhost/v1/events, ''",
    "http://localhost/relay/v1/events, /relay",
  })
  void givenRequestUnderTheConfiguredContext_whenExpected_thenPasses(String uri, String context) {
    // Given
    HttpResponse<String> response = unauthorized("POST", uri);

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, context, "POST", "/v1/events", 401))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @CsvSource({
    "http://localhost/other/v1/events, ''",
    "http://localhost/relay/v1/events, ''",
    "http://localhost/other/relay/v1/events, /relay",
    "http://localhost/relay/x/v1/events, /relay",
    "http://localhost/v1/events, /relay"
  })
  void givenRequestOutsideTheConfiguredContext_whenExpected_thenFails(String uri, String context) {
    // Given: the 401 a request without a key gets before routing, whatever its path
    HttpResponse<String> response = unauthorized("POST", uri);

    // When / Then: only the configured context path is stripped, and the rest must match
    assertThatThrownBy(() -> OpenApiContract.expect(response, context, "POST", "/v1/events", 401))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void givenRootContextOverload_whenRequestHasAnyPrefix_thenFails() {
    // Given
    HttpResponse<String> response = unauthorized("POST", "http://localhost/other/v1/events");

    // When / Then
    assertThatThrownBy(() -> OpenApiContract.expect(response, "POST", "/v1/events", 401))
        .isInstanceOf(AssertionError.class);
  }

  // ==================== NON-CANONICAL TARGET TESTS (M10) ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1/endpoints/.",
        "/v1/endpoints/..",
        "/v1/endpoints/%2e",
        "/v1/endpoints/%2E%2E/subscriptions",
        "/v1//endpoints",
        "/v1/endpoints/;x",
        "/v1/endpoints/a%2Fb",
        "/v1/endpoints/a%5Cb",
        "/v1/endpoints/a%7F"
      })
  void givenNonCanonicalTarget_whenClassified_thenMatchesNoOperation(String path) {
    // Given
    HttpResponse<String> response = pathRejected("http://localhost" + path);

    // When / Then: it is an unmatched request, never the operation its shape resembles
    assertThat(OpenApiContract.canonical(path)).isFalse();
    assertThatCode(() -> OpenApiContract.expectUnmatched(response, "GET", path, 400))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> OpenApiContract.expect(response, 400))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("not a canonical request-target");
  }

  /**
   * Targets that only Spring Security's {@code StrictHttpFirewall} rejects (decision D-A16, step
   * A.2 of {@code docs/AUTH_PLAN.md}): a path parameter on any segment, an encoded percent sign,
   * period or semicolon, and an encoded line or paragraph separator. They are unmatched requests.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v1;x/events",
        "/v1/endpoints;x",
        "/v1/endpoints/%25",
        "/v1/endpoints/a%2eb",
        "/v1/endpoints/a%3Bb",
        "/v1/endpoints/%E2%80%A8",
        "/v1/endpoints/%E2%80%A9"
      })
  void givenFirewallRejectedTarget_whenClassified_thenMatchesNoOperation(String path) {
    // Given
    HttpResponse<String> response = pathRejected("http://localhost" + path);

    // When / Then
    assertThat(OpenApiContract.canonical(path)).isFalse();
    assertThatCode(() -> OpenApiContract.expectUnmatched(response, "GET", path, 400))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> OpenApiContract.expect(response, 400))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("not a canonical request-target");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/v1/endpoints/%zz", "/v1/endpoints/%2", "v1/endpoints", ""})
  void givenMalformedEscapeOrRelativePath_whenClassified_thenNotCanonical(String path) {
    // When / Then (java.net.URI refuses these targets, so only the classifier is exercised)
    assertThat(OpenApiContract.canonical(path)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"/", "/v1/endpoints", "/v1/endpoints/", "/v1/endpoints/not-a-uuid", "/v1/%41b"})
  void givenCanonicalTarget_whenClassified_thenCanonical(String path) {
    // When / Then
    assertThat(OpenApiContract.canonical(path)).isTrue();
  }

  @Test
  void givenInvalidParameterValueOnCanonicalTarget_whenChecked_thenItIsTheOperations400() {
    // Given
    String path = "/v1/endpoints/not-a-uuid";
    HttpResponse<String> response =
        response(
            "GET",
            "http://localhost" + path,
            400,
            headers(Map.of("Content-Type", "application/problem+json")),
            BAD_REQUEST_BODY);

    // When / Then
    assertThatCode(() -> OpenApiContract.expect(response, 400)).doesNotThrowAnyException();
    assertThatThrownBy(() -> OpenApiContract.expectUnmatched(response, "GET", path, 400))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("matches a documented operation");
  }

  // ==================== REQUEST BUILDER TESTS (M9) ====================

  @ParameterizedTest
  @CsvSource({
    "http://localhost:8080/, /v1/events",
    "http://localhost:8080, /v1/events",
    "http://localhost:8080/relay/, /relay/v1/events",
    "http://localhost:8080/relay, /relay/v1/events"
  })
  void givenBaseWithOrWithoutContextPath_whenBuildingRequest_thenContextPathKept(
      String base, String expectedPath) {
    // Given
    Operation ingest = new Operation("post", "/v1/events");

    // When
    HttpRequest request =
        ContractRequests.request(URI.create(base), ingest, UUID.randomUUID(), "key").build();

    // Then
    assertThat(request.uri().getRawPath()).isEqualTo(expectedPath);
    assertThat(request.method()).isEqualTo("POST");
  }

  @Test
  void givenIdRoute_whenBuildingRequestUnderContext_thenIdReplacedUnderContext() {
    // Given
    Operation delivery = new Operation("get", "/v1/deliveries/{deliveryId}");
    UUID id = UUID.randomUUID();

    // When
    URI uri =
        ContractRequests.request(URI.create("http://localhost/relay"), delivery, id, null)
            .build()
            .uri();

    // Then
    assertThat(uri.getRawPath()).isEqualTo("/relay/v1/deliveries/" + id);
  }

  // ==================== HELPERS ====================

  private static HttpResponse<String> deliveryList(String contentType, String body) {
    return response("GET", DELIVERIES, 200, listHeaders(contentType), body);
  }

  private static HttpHeaders listHeaders(String contentType) {
    return headers(Map.of("Content-Type", contentType, "Cache-Control", "no-store"));
  }

  private static HttpResponse<String> unauthorized(String method, String uri) {
    return response(
        method,
        uri,
        401,
        headers(
            Map.of(
                "Content-Type", "application/problem+json",
                "WWW-Authenticate", "ApiKey realm=\"hookrelay\"",
                "Cache-Control", "no-store")),
        UNAUTHORIZED_BODY);
  }

  private static HttpResponse<String> pathRejected(String uri) {
    return response(
        "GET",
        uri,
        400,
        headers(Map.of("Content-Type", "application/problem+json", "Cache-Control", "no-store")),
        PATH_REJECTED_BODY);
  }

  /** {@code values} plus the X-Request-Id every response carries. */
  private static HttpHeaders headers(Map<String, String> values) {
    Map<String, List<String>> all = new LinkedHashMap<>();
    values.forEach((name, value) -> all.put(name, List.of(value)));
    all.put("X-Request-Id", List.of("harness-test-1"));
    return HttpHeaders.of(all, (name, value) -> true);
  }

  private static <T> HttpResponse<T> response(
      String method, String uri, int status, HttpHeaders headers, T body) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(uri))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
    return new SyntheticResponse<>(request, status, headers, body);
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  /** A response as {@link HttpClient} would return it, without a connection. */
  private record SyntheticResponse<T>(
      HttpRequest request, int statusCode, HttpHeaders headers, T body) implements HttpResponse<T> {

    @Override
    public Optional<HttpResponse<T>> previousResponse() {
      return Optional.empty();
    }

    @Override
    public Optional<SSLSession> sslSession() {
      return Optional.empty();
    }

    @Override
    public URI uri() {
      return request.uri();
    }

    @Override
    public HttpClient.Version version() {
      return HttpClient.Version.HTTP_1_1;
    }
  }
}
