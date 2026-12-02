package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link SsrfSafeWebhookTransport#parseRetryAfter(String, Instant)}: the parser
 * is total (never throws), ignores values at or before {@code now} and clamps values beyond the
 * 24-hour transport sanity bound.
 */
@ExtendWith(MockitoExtension.class)
class RetryAfterParserTest {

  private static final Instant NOW = Instant.parse("2026-11-25T12:00:00Z");
  private static final Instant BOUND = NOW.plus(Duration.ofHours(24));

  // ==================== DELTA-SECONDS TESTS ====================

  @ParameterizedTest
  @CsvSource({"1, 1", "120, 120", "' 120 ', 120", "0120, 120", "86400, 86400"})
  void givenSeconds_whenParsed_thenNowPlusSeconds(String headerValue, long expectedSeconds) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).contains(NOW.plusSeconds(expectedSeconds));
  }

  @ParameterizedTest
  @ValueSource(strings = {"999999999", "86401", "1000000000"})
  void givenNineDigitSeconds_whenParsed_thenClampedTo24Hours(String headerValue) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).contains(BOUND);
  }

  @ParameterizedTest
  @ValueSource(strings = {"9223372036854775807", "9999999999999999999"})
  void givenLongMaxValue_whenParsed_thenClampedTo24Hours(String headerValue) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).contains(BOUND);
  }

  @ParameterizedTest
  @ValueSource(strings = {"12345678901234567890", "99999999999999999999999999999999"})
  void givenTwentyDigits_whenParsed_thenEmpty(String headerValue) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "00", "-1", "-120", "-9223372036854775808", "+120"})
  void givenNegativeOrZero_whenParsed_thenEmpty(String headerValue) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).isEmpty();
  }

  // ==================== HTTP-DATE TESTS ====================

  @Test
  void givenRfc1123FutureDate_whenParsed_thenInstant() {
    // Given
    Instant expected = NOW.plus(Duration.ofHours(2));

    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(httpDate(expected), NOW);

    // Then
    assertThat(retryAt).contains(expected);
  }

  @Test
  void givenRfc1123DateBeyondBound_whenParsed_thenClampedTo24Hours() {
    // Given
    String farFuture = httpDate(Instant.parse("2030-01-15T10:00:00Z"));

    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(farFuture, NOW);

    // Then
    assertThat(retryAt).contains(BOUND);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1, 86_400})
  void givenRfc1123PastDate_whenParsed_thenEmpty(long secondsBeforeNow) {
    // Given
    String pastDate = httpDate(NOW.minusSeconds(secondsBeforeNow));

    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(pastDate, NOW);

    // Then
    assertThat(retryAt).isEmpty();
  }

  // ==================== INVALID INPUT TESTS ====================

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "soon",
        "   ",
        "1.5",
        "1e3",
        "12 34",
        "0x10",
        "\u0661\u0662\u0660",
        "Wed, 32 Nov 2026 12:00:00 GMT",
        "2026-11-25T14:00:00Z"
      })
  void givenGarbage_whenParsed_thenEmpty(String headerValue) {
    // When
    Optional<Instant> retryAt = SsrfSafeWebhookTransport.parseRetryAfter(headerValue, NOW);

    // Then
    assertThat(retryAt).isEmpty();
  }

  // ==================== HELPERS ====================

  private static String httpDate(Instant instant) {
    return DateTimeFormatter.RFC_1123_DATE_TIME.format(instant.atOffset(ZoneOffset.UTC));
  }
}
