package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.AdmissionPath.Decision;
import com.hookrelay.auth.AdmissionPath.Reason;
import com.hookrelay.auth.AdmissionPath.Rejected;
import com.hookrelay.auth.AdmissionPath.Resolved;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Pure unit tests for {@link AdmissionPath}. Requests are {@link MockHttpServletRequest} stubs
 * carrying the raw request URI and the context path exactly as a servlet container reports them;
 * the matrix rows referenced below are those of remediation step R2.1. The same shapes are sent
 * over real HTTP by {@code HttpSecurityIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class AdmissionPathTest {

  // ==================== REJECTION TESTS ====================

  @ParameterizedTest(name = "[{index}] {1} (context {0}) -> {2}")
  @CsvSource({
    // matrix row 5: doubled separator
    "/relay, /relay//v1/endpoints, EMPTY_SEGMENT",
    "/relay, /relay/v1/endpoints//, EMPTY_SEGMENT",
    // a segment that consists only of path parameters collapses to an empty segment
    "/relay, /relay/;x/v1/endpoints, EMPTY_SEGMENT",
    // matrix rows 6 and 7: dot segments, literal and percent-encoded
    "/relay, /relay/actuator/../v1/endpoints, DOT_SEGMENT",
    "/relay, /relay/actuator/%2e%2e/v1/endpoints, DOT_SEGMENT",
    "/relay, /relay/actuator/%2E%2E/v1/endpoints, DOT_SEGMENT",
    "/relay, /relay/actuator/./health, DOT_SEGMENT",
    "/relay, /relay/actuator/%2e/health, DOT_SEGMENT",
    "/relay, /relay/actuator/..;x/v1/endpoints, DOT_SEGMENT",
    // the rules cover the context path portion too
    "/foo/../relay, /foo/../relay/v1/endpoints, DOT_SEGMENT",
    // matrix rows 8 and 17: encoded separators and control characters
    "/relay, /relay/v1%2Fendpoints, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1%2fendpoints, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1%5Cendpoints, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1/endpoints%00, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1/endpoints%0A, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1/endpoints%1F, ENCODED_SEPARATOR_OR_CONTROL",
    "/relay, /relay/v1/endpoints%7F, ENCODED_SEPARATOR_OR_CONTROL",
    // matrix row 17: malformed escapes
    "/relay, /relay/v1/%zz/x, MALFORMED_PATH",
    "/relay, /relay/v1/%, MALFORMED_PATH",
    "/relay, /relay/v1/%7, MALFORMED_PATH",
    // context-path mismatch: Tomcat reports /relay for //relay/..., which the URI does not start
    // with
    "/relay, //relay/v1/endpoints, MALFORMED_PATH",
    "/relay, /relayx/v1/endpoints, MALFORMED_PATH"
  })
  void givenAdversarialTarget_whenResolved_thenRejectedWithReason(
      String contextPath, String requestUri, Reason expected) {
    // Given
    MockHttpServletRequest request = request("GET", contextPath, requestUri);

    // When
    Decision decision = AdmissionPath.resolve(request);

    // Then
    assertThat(decision).isEqualTo(new Rejected(expected));
  }

  // ==================== NORMALIZATION TESTS ====================

  @ParameterizedTest(name = "[{index}] {1} (context {0}) -> {2}")
  @CsvSource({
    // matrix row 1: path parameter in the prefix
    "/relay, /relay/v1;x/events, /v1/events",
    "/relay, /relay/v1;a=1;b=2/events;c, /v1/events",
    // matrix row 3: percent-encoded prefix
    "/relay, /relay/%76%31/events, /v1/events",
    // matrix row 11: parameters are stripped like Spring MVC strips them
    "/relay, /relay/actuator/health;x, /actuator/health",
    "/relay, /relay/actuator/health;jsessionid=abc, /actuator/health",
    // matrix row 18: legitimate UTF-8 is decoded, not rejected
    "/relay, /relay/v1/caf%C3%A9, /v1/café",
    // decoding happens once: an encoded percent stays a literal percent
    "/relay, /relay/v1/%2576, /v1/%76",
    // an encoded semicolon is data, not a parameter delimiter
    "/relay, /relay/v1%3Bx/events, /v1;x/events",
    // case, trailing dot and trailing slash are preserved for the exact-match allowlist
    "/relay, /relay/V1/endpoints, /V1/endpoints",
    "/relay, /relay/actuator/health., /actuator/health.",
    "/relay, /relay/actuator/health/, /actuator/health/",
    "/relay, /relay/, /",
    "/relay, /relay, /",
    // a container may report the context path with its own parameters
    "/relay;x, /relay;x/v1/events, /v1/events"
  })
  void givenEncodedOrParameterizedTarget_whenResolved_thenNormalizedPath(
      String contextPath, String requestUri, String expected) {
    // Given
    MockHttpServletRequest request = request("POST", contextPath, requestUri);

    // When
    Decision decision = AdmissionPath.resolve(request);

    // Then
    assertThat(decision).isEqualTo(new Resolved(expected));
  }

  @Test
  void givenContextPath_whenResolved_thenStripped() {
    // Given
    MockHttpServletRequest underContext = request("GET", "/relay", "/relay/actuator/health");
    MockHttpServletRequest atRoot = request("GET", "", "/actuator/health");
    MockHttpServletRequest rootPath = request("GET", "", "/");

    // When
    Decision underContextDecision = AdmissionPath.resolve(underContext);
    Decision atRootDecision = AdmissionPath.resolve(atRoot);
    Decision rootPathDecision = AdmissionPath.resolve(rootPath);

    // Then
    assertThat(underContextDecision).isEqualTo(new Resolved("/actuator/health"));
    assertThat(atRootDecision).isEqualTo(new Resolved("/actuator/health"));
    assertThat(rootPathDecision).isEqualTo(new Resolved("/"));
  }

  // ==================== PROBE ALLOWLIST TESTS ====================

  @ParameterizedTest(name = "[{index}] {0} {1} -> {2}")
  @CsvSource({
    "GET, /actuator/health, true",
    "HEAD, /actuator/health, true",
    "GET, /actuator/health/liveness, true",
    "HEAD, /actuator/health/liveness, true",
    "GET, /actuator/health/readiness, true",
    "HEAD, /actuator/health/readiness, true",
    "OPTIONS, /actuator/health, false",
    "POST, /actuator/health, false",
    "TRACE, /actuator/health, false",
    "get, /actuator/health, false",
    "GET, /actuator/health/, false",
    "GET, /actuator/health., false",
    "GET, /actuator/Health, false",
    "GET, /actuator/healthz, false",
    "GET, /actuator/health/liveness/, false",
    "GET, /actuator/health/liveness/x, false",
    "GET, /actuator, false",
    "GET, /actuator/metrics, false",
    "GET, /actuator/prometheus, false",
    "GET, /error, false",
    "GET, /, false",
    "GET, /relay/actuator/health, false",
    "GET, /v1/events, false"
  })
  void givenProbePathAndMethod_whenChecked_thenOnlyGetHeadExactMatchAllowed(
      String method, String path, boolean expected) {
    // Given: a request method and a resolved path supplied by the source

    // When
    boolean probe = AdmissionPath.isUnauthenticatedProbe(method, path);

    // Then
    assertThat(probe).isEqualTo(expected);
  }

  private static MockHttpServletRequest request(
      String method, String contextPath, String requestUri) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, requestUri);
    request.setContextPath(contextPath);
    return request;
  }
}
