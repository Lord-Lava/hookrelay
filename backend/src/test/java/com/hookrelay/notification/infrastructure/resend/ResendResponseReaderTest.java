package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests of {@link ResendResponseReader}. */
class ResendResponseReaderTest {

  private final ResendResponseReader reader = new ResendResponseReader(1024);

  @Test
  void givenAcceptedBody_whenRead_thenMessageIdKept() {
    // When
    ResendResponse response =
        reader.response(200, null, bytes("{\"id\":\"49a3999c-0ce1-4ea6-ab68-afcd6dc2e794\"}"));

    // Then
    assertThat(response.messageId()).isEqualTo("49a3999c-0ce1-4ea6-ab68-afcd6dc2e794");
    assertThat(response.bodyUnusable()).isFalse();
  }

  @Test
  void givenErrorBody_whenRead_thenOnlyTheNameKept() {
    // When
    ResendResponse response =
        reader.response(
            401,
            null,
            bytes(
                "{\"message\":\"Missing API Key\",\"name\":\"missing_api_key\",\"statusCode\":401}"));

    // Then
    assertThat(response.errorName()).isEqualTo("missing_api_key");
    assertThat(response.messageId()).isNull();
    assertThat(response.toString()).doesNotContain("Missing API Key");
  }

  @Test
  void givenBodyOverTheLimit_whenRead_thenUnusable() {
    // When
    ResendResponse response = reader.response(200, null, new byte[1025]);

    // Then
    assertThat(response.bodyUnusable()).isTrue();
    assertThat(response.messageId()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "not json", "[1,2]", "{\"id\":42}", "{\"id\":\"has space\"}"})
  void givenUnexpectedAcceptedBody_whenRead_thenUnusableWithoutId(String body) {
    // When
    ResendResponse response = reader.response(200, null, bytes(body));

    // Then
    assertThat(response.bodyUnusable()).isTrue();
    assertThat(response.messageId()).isNull();
  }

  @Test
  void givenNullBody_whenRead_thenStatusKeptAndUnusable() {
    // When
    ResendResponse response = reader.response(503, "5", null);

    // Then
    assertThat(response.status()).isEqualTo(503);
    assertThat(response.retryAfter()).isEqualTo(Duration.ofSeconds(5));
    assertThat(response.bodyUnusable()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Wed, 21 Oct 2015 07:28:00 GMT", "-1", "1.5", "abc", "9999999999"})
  void givenRetryAfterNotDeltaSeconds_whenRead_thenAbsent(String header) {
    // When / Then
    assertThat(ResendResponseReader.retryAfter(header)).isNull();
  }

  @Test
  void givenHugeDeltaSeconds_whenRead_thenCappedAtOneDay() {
    // When / Then
    assertThat(ResendResponseReader.retryAfter(" 999999999 ")).isEqualTo(Duration.ofDays(1));
    assertThat(ResendResponseReader.retryAfter("0")).isEqualTo(Duration.ZERO);
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
