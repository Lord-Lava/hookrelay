package com.hookrelay.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.FanoutRejection;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.security.ssrf.SsrfValidationException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link HookRelayMeters}: the bounded normalisers, the error-code vocabulary
 * pinned against the code constants and the transport's classification (ruling X-04), and the
 * catalogue documented in {@code docs/observability.md}.
 */
@ExtendWith(MockitoExtension.class)
class HookRelayMetersTest {

  private static final Path CATALOGUE = Path.of("../docs/observability.md");

  /** The X-04 union plus PR #26's LEASE_BUDGET_EXHAUSTED; changing it is a catalogue change. */
  private static final Set<String> PINNED_VOCABULARY =
      Set.of(
          "TRANSPORT_FAILURE",
          "TLS_FAILURE",
          "SSRF_REJECTED",
          "TIMEOUT",
          "DNS_FAILURE",
          "DNS_TIMEOUT",
          "DNS_INTERRUPTED",
          "DNS_CAPACITY_UNAVAILABLE",
          "RESPONSE_READ_FAILED",
          "TOTAL_DEADLINE_EXCEEDED",
          "HTTP_3XX",
          "HTTP_4XX",
          "HTTP_408",
          "HTTP_429",
          "HTTP_5XX",
          "SIGNING_UNAVAILABLE",
          "FANOUT_BODY_MISSING",
          "PREFLIGHT_FAILED",
          "RETRY_EXHAUSTED",
          "RETRY_HORIZON_EXPIRED",
          "LEASE_EXPIRED",
          "LEASE_BUDGET_EXHAUSTED",
          "ENDPOINT_DISABLED_HORIZON_EXPIRED",
          "ENDPOINT_DELETED",
          "WORKER_SATURATED",
          "INVARIANT_FAILURE",
          "FANOUT_CONTAINER_FAILURE");

  // ==================== NORMALISER TESTS ====================

  @ParameterizedTest(name = "HTTP {0} -> {1}")
  @CsvSource({
    "0, none",
    "-1, none",
    "99, none",
    "100, 1xx",
    "199, 1xx",
    "200, 2xx",
    "204, 2xx",
    "302, 3xx",
    "408, 4xx",
    "429, 4xx",
    "503, 5xx",
    "599, 5xx",
    "600, none",
    "2147483647, none"
  })
  void givenHttpStatus_whenClassified_thenBoundedClass(int httpStatus, String expected) {
    // When
    String statusClass = HookRelayMeters.statusClass(httpStatus);

    // Then
    assertThat(statusClass).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SOMETHING_NEW",
        "http_5xx",
        "",
        "550e8400-e29b-41d4-a716-446655440000",
        "https://receiver.example/hook"
      })
  void givenUnknownErrorCode_whenNormalised_thenOther(String code) {
    // When
    String normalised = HookRelayMeters.errorCode(code);

    // Then
    assertThat(normalised).isEqualTo("other");
  }

  @Test
  void givenNullErrorCode_whenNormalised_thenNone() {
    // When
    String normalised = HookRelayMeters.errorCode(null);

    // Then
    assertThat(normalised).isEqualTo("none");
  }

  @ParameterizedTest
  @MethodSource("vocabulary")
  void givenVocabularyCode_whenNormalised_thenUnchanged(String code) {
    // When
    String normalised = HookRelayMeters.errorCode(code);

    // Then
    assertThat(normalised).isEqualTo(code);
  }

  // ==================== VOCABULARY TESTS ====================

  @Test
  void givenVocabulary_whenCompared_thenEqualsThePinnedUnion() {
    // When / Then: adding or removing a code is a deliberate catalogue change (ruling X-04)
    assertThat(HookRelayMeters.ERROR_CODES).containsExactlyInAnyOrderElementsOf(PINNED_VOCABULARY);
  }

  @Test
  void givenDeliveryErrorCodeConstants_whenCompared_thenEveryCodeIsInTheVocabulary()
      throws IllegalAccessException {
    // Given: every public code constant of the delivery engine
    Set<String> codes = stringConstants(DeliveryErrorCodes.class);

    // When / Then
    assertThat(codes).isNotEmpty();
    assertThat(HookRelayMeters.ERROR_CODES).containsAll(codes);
  }

  @Test
  void givenTransportFailures_whenClassified_thenEveryCategoryIsInTheVocabulary() {
    // Given: one representative cause per classification rule of TransportException
    UnknownHostException interrupted = withCause(new InterruptedException());
    UnknownHostException timedOut = withCause(new TimeoutException());
    UnknownHostException rejected = withCause(new RejectedExecutionException());
    Stream<Throwable> causes =
        Stream.of(
            new SsrfValidationException("private address"),
            new SSLHandshakeException("handshake_failure"),
            new SSLException("unrecognized SSL message"),
            new SocketTimeoutException("read timed out"),
            interrupted,
            timedOut,
            rejected,
            new UnknownHostException("nxdomain"),
            new IOException("connection reset"));

    // When
    Set<String> categories =
        Stream.concat(
                causes.map(cause -> TransportException.classify("send", cause).failureCategory()),
                Stream.of(TransportException.deadlineExceeded("deadline", null).failureCategory()))
            .collect(Collectors.toSet());

    // Then
    assertThat(categories)
        .containsExactlyInAnyOrder(
            "SSRF_REJECTED",
            "TLS_FAILURE",
            "TRANSPORT_FAILURE",
            "TIMEOUT",
            "DNS_INTERRUPTED",
            "DNS_TIMEOUT",
            "DNS_CAPACITY_UNAVAILABLE",
            "DNS_FAILURE",
            "TOTAL_DEADLINE_EXCEEDED");
    assertThat(HookRelayMeters.ERROR_CODES).containsAll(categories);
  }

  @Test
  void givenFanoutInvariantReason_whenCompared_thenItIsInTheVocabulary() {
    // When / Then: the pre-existing fan-out code of X-04 is a rejection reason since R5.5
    assertThat(HookRelayMeters.ERROR_CODES)
        .contains(FanoutRejection.Reason.INVARIANT_FAILURE.name());
  }

  // ==================== CATALOGUE TESTS ====================

  @Test
  void givenCatalogue_whenDocumentationRead_thenEveryMeterNameAndTagKeyDocumented()
      throws IOException {
    // Given
    String catalogue = Files.readString(CATALOGUE);

    // When / Then: every catalogue name is a hookrelay meter listed in docs/observability.md
    assertThat(HookRelayMeters.METER_NAMES)
        .allSatisfy(name -> {
          assertThat(name).startsWith("hookrelay.").matches("[a-z0-9_.]+");
          assertThat(catalogue)
              .as("docs/observability.md lists %s", name)
              .contains("`" + name + "`");
        });
    assertThat(HookRelayMeters.TAG_KEYS)
        .allSatisfy(key -> assertThat(catalogue).contains("`" + key + "`"));
    assertThat(HookRelayMeters.ERROR_CODES)
        .allSatisfy(code -> assertThat(catalogue).contains("`" + code + "`"));
  }

  @Test
  void givenTagKeys_whenListed_thenOnlyTheCatalogueKeys() {
    // When / Then
    assertThat(HookRelayMeters.TAG_KEYS)
        .containsExactlyInAnyOrderElementsOf(
            Arrays.asList(
                "outcome",
                "status_class",
                "error_code",
                "reason",
                "loop",
                "status",
                "operation",
                "table",
                "kind",
                "application"));
  }

  // ==================== HELPERS ====================

  static Stream<String> vocabulary() {
    return HookRelayMeters.ERROR_CODES.stream().sorted();
  }

  private static Set<String> stringConstants(Class<?> type) throws IllegalAccessException {
    Set<String> values = new TreeSet<>();
    for (Field field : type.getFields()) {
      int modifiers = field.getModifiers();
      if (Modifier.isStatic(modifiers)
          && Modifier.isFinal(modifiers)
          && field.getType() == String.class) {
        values.add((String) field.get(null));
      }
    }
    return values;
  }

  private static UnknownHostException withCause(Throwable cause) {
    UnknownHostException failure = new UnknownHostException("resolver");
    failure.initCause(cause);
    return failure;
  }
}
