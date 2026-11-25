package com.hookrelay.testsupport.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for the response parser of {@link RawHttpClient}; no sockets are opened. */
class RawHttpClientTest {

  // ==================== PARSING TESTS ====================

  @Test
  void givenContentLengthResponse_whenParsed_thenStatusHeadersAndBodyAreRead() {
    // Given
    byte[] raw =
        bytes(
            "HTTP/1.1 401 \r\nWWW-Authenticate: ApiKey realm=\"hookrelay\"\r\n"
                + "Content-Length: 2\r\n\r\n{}");

    // When
    RawHttpResponse response = RawHttpClient.parse("GET", raw);

    // Then
    assertThat(response.status()).isEqualTo(401);
    assertThat(response.header("www-authenticate")).contains("ApiKey realm=\"hookrelay\"");
    assertThat(response.header("WWW-AUTHENTICATE")).contains("ApiKey realm=\"hookrelay\"");
    assertThat(response.bodyAsString()).isEqualTo("{}");
  }

  @Test
  void givenChunkedResponse_whenParsed_thenBodyIsDechunked() {
    // Given
    byte[] raw =
        bytes(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "4;ext=1\r\nabcd\r\n3\r\nefg\r\n0\r\n\r\n");

    // When
    RawHttpResponse response = RawHttpClient.parse("GET", raw);

    // Then
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.bodyAsString()).isEqualTo("abcdefg");
  }

  @Test
  void givenHeadResponse_whenParsed_thenBodyIsEmpty() {
    // Given
    byte[] raw = bytes("HTTP/1.1 200 OK\r\nContent-Length: 15\r\n\r\n");

    // When
    RawHttpResponse response = RawHttpClient.parse("HEAD", raw);

    // Then
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.body()).isEmpty();
  }

  @Test
  void givenRepeatedHeader_whenParsed_thenFirstValueIsKept() {
    // Given
    byte[] raw = bytes("HTTP/1.1 204 No Content\r\nVary: Origin\r\nvary: Accept\r\n\r\n");

    // When
    RawHttpResponse response = RawHttpClient.parse("GET", raw);

    // Then
    assertThat(response.header("Vary")).contains("Origin");
  }

  // ==================== ERROR HANDLING TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n",
        "SMTP 200 OK\r\n\r\n",
        "HTTP/1.1 200 OK\r\nno-colon-here\r\n\r\n",
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nA\r\nabc"
      })
  void givenMalformedResponse_whenParsed_thenThrowsIllegalState(String response) {
    // Given
    byte[] raw = bytes(response);

    // When & Then
    assertThatThrownBy(() -> RawHttpClient.parse("GET", raw))
        .isInstanceOf(IllegalStateException.class);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.ISO_8859_1);
  }
}
