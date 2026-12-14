package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests of {@link ResendProperties}: defaults, bounds and redaction (R1). */
class ResendPropertiesTest {

  @Test
  void givenNothingSet_whenBound_thenDefaultsAndNotConfigured() {
    // When
    ResendProperties properties = ResendProperties.defaults();

    // Then
    assertThat(properties.baseUrl()).isEqualTo("https://api.resend.com");
    assertThat(properties.configured()).isFalse();
    assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
    assertThat(properties.responseTimeout()).isEqualTo(Duration.ofSeconds(10));
    assertThat(properties.totalTimeout()).isEqualTo(Duration.ofSeconds(15));
    assertThat(properties.maxResponseBytes()).isEqualTo(65_536);
    assertThat(properties.maxConnections()).isEqualTo(4);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://api.resend.com",
        "https://api.resend.com/v1",
        "https://user@api.resend.com",
        "https://api.resend.com?x=1",
        "https://api.resend.com#f",
        "ftp://api.resend.com",
        "not a uri"
      })
  void givenUnsafeBaseUrl_whenBound_thenStartupFailsNamingTheProperty(String baseUrl) {
    // When / Then
    assertThatThrownBy(() -> new ResendProperties(baseUrl, null, null, null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("hookrelay.notification.email.resend.base-url");
  }

  @Test
  void givenTrailingSlash_whenBound_thenRemoved() {
    // When / Then
    assertThat(
            new ResendProperties("https://127.0.0.1:8443/", null, null, null, null, null, null)
                .baseUrl())
        .isEqualTo("https://127.0.0.1:8443");
  }

  @ParameterizedTest(name = "max-connections {0} accepted={1}")
  @CsvSource({"0, false", "1, true", "16, true", "17, false"})
  void givenMaxConnectionsAroundItsBounds_whenBound_thenOnlyTheRangeAccepted(
      int value, boolean accepted) {
    // When / Then
    if (accepted) {
      assertThat(new ResendProperties(null, null, null, null, null, null, value).maxConnections())
          .isEqualTo(value);
    } else {
      assertThatThrownBy(() -> new ResendProperties(null, null, null, null, null, null, value))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("max-connections");
    }
  }

  @ParameterizedTest(name = "max-response-bytes {0} accepted={1}")
  @CsvSource({"1023, false", "1024, true", "1048576, true", "1048577, false"})
  void givenMaxResponseBytesAroundItsBounds_whenBound_thenOnlyTheRangeAccepted(
      int value, boolean accepted) {
    // When / Then
    if (accepted) {
      assertThat(new ResendProperties(null, null, null, null, null, value, null).maxResponseBytes())
          .isEqualTo(value);
    } else {
      assertThatThrownBy(() -> new ResendProperties(null, null, null, null, null, value, null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void givenTotalTimeoutBelowResponseTimeout_whenBound_thenStartupFails() {
    // When / Then
    assertThatThrownBy(() ->
            new ResendProperties(
                null, null, null, Duration.ofSeconds(10), Duration.ofSeconds(9), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("total-timeout");
  }

  @Test
  void givenApiKey_whenPrinted_thenRedacted() {
    // Given
    ResendProperties properties =
        new ResendProperties(null, "re_synthetic_test_key_value", null, null, null, null, null);

    // When / Then
    assertThat(properties.configured()).isTrue();
    assertThat(properties.toString()).doesNotContain("re_synthetic").contains("<redacted>");
  }
}
