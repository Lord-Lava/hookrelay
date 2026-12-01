package com.hookrelay.testsupport.tls;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Pure unit tests for {@link RecordedRequest}: header-name case and the equality contract. */
class RecordedRequestTest {

  private static final Instant RECEIVED_AT = Instant.parse("2026-12-01T10:15:30.123456Z");
  private static final InetSocketAddress CLIENT = new InetSocketAddress("127.0.0.1", 50_000);

  // ==================== EQUALITY TESTS ====================

  @Test
  void givenRecordsDifferingOnlyInHeaderNameCase_whenCompared_thenEqualWithEqualHashCodes() {
    // Given
    RecordedRequest upper = request(Map.of("X-Test", List.of("1"), "Content-Type", List.of("a")));
    RecordedRequest lower = request(Map.of("x-test", List.of("1"), "content-type", List.of("a")));

    // When
    boolean equal = upper.equals(lower);

    // Then
    assertThat(equal).isTrue();
    assertThat(lower).isEqualTo(upper);
    assertThat(upper.hashCode()).isEqualTo(lower.hashCode());
  }

  @Test
  void givenRecordsWithDifferentHeaderValues_whenCompared_thenNotEqual() {
    // Given
    RecordedRequest first = request(Map.of("X-Test", List.of("1")));
    RecordedRequest second = request(Map.of("X-Test", List.of("2")));

    // When / Then
    assertThat(first).isNotEqualTo(second);
  }

  // ==================== HEADER NAME TESTS ====================

  @Test
  void givenOneHeaderUnderTwoSpellings_whenRecorded_thenBothValuesKeptInMapOrder() {
    // Given
    Map<String, List<String>> headers = new LinkedHashMap<>();
    headers.put("X-A", List.of("1"));
    headers.put("x-a", List.of("2"));

    // When
    RecordedRequest recorded = request(headers);

    // Then
    assertThat(recorded.headers()).containsOnlyKeys("x-a");
    assertThat(recorded.headers().get("X-A")).containsExactly("1", "2");
    assertThat(recorded.firstHeader("X-a")).contains("1");
  }

  @Test
  void givenMixedCaseHeaderNames_whenRecorded_thenNamesAreLowerCaseAndLookupIsCaseInsensitive() {
    // Given
    Map<String, List<String>> headers = Map.of("Webhook-Id", List.of("msg_1"));

    // When
    RecordedRequest recorded = request(headers);

    // Then
    assertThat(recorded.headers()).containsOnlyKeys("webhook-id");
    assertThat(recorded.firstHeader("WEBHOOK-ID")).contains("msg_1");
  }

  // ==================== HELPERS ====================

  private static RecordedRequest request(Map<String, List<String>> headers) {
    return new RecordedRequest(
        "POST",
        "/hook",
        "HTTP/1.1",
        "/hook",
        null,
        headers,
        "{}".getBytes(StandardCharsets.UTF_8),
        RECEIVED_AT,
        List.of(TlsReceiver.HOSTNAME),
        "TLSv1.3",
        CLIENT);
  }
}
