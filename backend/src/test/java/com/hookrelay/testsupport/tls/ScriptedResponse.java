package com.hookrelay.testsupport.tls;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;

/**
 * One scripted reply of the {@link TlsReceiver}.
 *
 * @param status HTTP status code
 * @param body response body bytes (empty for no body)
 * @param headers response headers
 * @param headerDelay pause before the status line is written
 * @param bodyChunkSize when positive, the body is written in chunks of this many bytes
 * @param bodyChunkDelay pause between two body chunks (slow drip)
 * @param closeWithoutResponse close the connection instead of answering
 * @param release when not null, the reply waits until this latch reaches zero (or the receiver
 *     closes) before anything else happens: a request held by a test until it decides to answer
 * @param chunkedTransferEncoding send a non-empty body with {@code Transfer-Encoding: chunked}
 *     instead of a {@code Content-Length}
 */
public record ScriptedResponse(
    int status,
    byte[] body,
    Map<String, List<String>> headers,
    Duration headerDelay,
    int bodyChunkSize,
    Duration bodyChunkDelay,
    boolean closeWithoutResponse,
    CountDownLatch release,
    boolean chunkedTransferEncoding) {

  public ScriptedResponse {
    if (status < 100 || status > 599) {
      throw new IllegalArgumentException("HTTP status must be 100-599: " + status);
    }
    body = body == null ? new byte[0] : body.clone();
    Map<String, List<String>> copy = new LinkedHashMap<>();
    if (headers != null) {
      headers.forEach((name, values) -> copy.put(name, List.copyOf(values)));
    }
    headers = Map.copyOf(copy);
    headerDelay = Objects.requireNonNullElse(headerDelay, Duration.ZERO);
    bodyChunkDelay = Objects.requireNonNullElse(bodyChunkDelay, Duration.ZERO);
    if (bodyChunkSize < 0 || headerDelay.isNegative() || bodyChunkDelay.isNegative()) {
      throw new IllegalArgumentException("Chunk size and delays must not be negative");
    }
  }

  /** {@code 204 No Content}. */
  public static ScriptedResponse ok() {
    return status(204);
  }

  /** The given status with no body. */
  public static ScriptedResponse status(int status) {
    return new ScriptedResponse(status, null, Map.of(), null, 0, null, false, null, false);
  }

  /** {@code 503} with {@code Retry-After: <seconds>}; use {@link #withStatus(int)} for 429. */
  public static ScriptedResponse retryAfterSeconds(int seconds) {
    return status(503).withHeader("Retry-After", Integer.toString(seconds));
  }

  /** {@code 302 Found} with the given {@code Location}. */
  public static ScriptedResponse redirect(String location) {
    return status(302).withHeader("Location", location);
  }

  /** {@code 200} whose body is written {@code chunk} bytes at a time, pausing between chunks. */
  public static ScriptedResponse slowDrip(byte[] body, int chunk, Duration delay) {
    if (chunk <= 0) {
      throw new IllegalArgumentException("Chunk size must be positive");
    }
    return new ScriptedResponse(200, body, Map.of(), null, chunk, delay, false, null, false);
  }

  /** {@code 200} with a body of {@code bytes} ASCII {@code x} characters. */
  public static ScriptedResponse oversized(int bytes) {
    byte[] body = new byte[bytes];
    Arrays.fill(body, (byte) 'x');
    return status(200).withBody(body);
  }

  /** Closes the TCP connection after reading the request, without any response bytes. */
  public static ScriptedResponse dropConnection() {
    return new ScriptedResponse(200, null, Map.of(), null, 0, null, true, null, false);
  }

  public ScriptedResponse withStatus(int newStatus) {
    return new ScriptedResponse(
        newStatus,
        body,
        headers,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        chunkedTransferEncoding);
  }

  public ScriptedResponse withBody(byte[] newBody) {
    return new ScriptedResponse(
        status,
        newBody,
        headers,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        chunkedTransferEncoding);
  }

  public ScriptedResponse withBody(String newBody) {
    return withBody(newBody.getBytes(StandardCharsets.UTF_8));
  }

  /** Adds a header value (existing values for the same name are kept). */
  public ScriptedResponse withHeader(String name, String value) {
    Map<String, List<String>> copy = new LinkedHashMap<>(headers);
    List<String> values = new ArrayList<>(copy.getOrDefault(name, List.of()));
    values.add(value);
    copy.put(name, values);
    return new ScriptedResponse(
        status,
        body,
        copy,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        chunkedTransferEncoding);
  }

  /** Delays the status line (and headers) by {@code delay}. */
  public ScriptedResponse withHeaderDelay(Duration delay) {
    return new ScriptedResponse(
        status,
        body,
        headers,
        delay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        chunkedTransferEncoding);
  }

  /**
   * Holds this reply until {@code latch} reaches zero, then answers as scripted (header delay,
   * body, close). The receiver records the request before the hold, so a test can observe that a
   * request is in flight, decide what happens meanwhile and release it with {@link
   * CountDownLatch#countDown()}. Closing the receiver ends a held request without an answer. Once
   * the latch is open, the reply is no longer held, so one latch can gate a whole path.
   */
  public ScriptedResponse heldUntil(CountDownLatch latch) {
    return new ScriptedResponse(
        status,
        body,
        headers,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        Objects.requireNonNull(latch, "latch"),
        chunkedTransferEncoding);
  }

  /**
   * Sends a non-empty body with {@code Transfer-Encoding: chunked} and no {@code Content-Length},
   * still written in {@link #bodyChunkSize} pieces when that is set.
   */
  public ScriptedResponse withChunkedTransferEncoding() {
    return new ScriptedResponse(
        status,
        body,
        headers,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        true);
  }

  /** Returns a copy of the body bytes. */
  @Override
  public byte[] body() {
    return body.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ScriptedResponse that
        && status == that.status
        && bodyChunkSize == that.bodyChunkSize
        && closeWithoutResponse == that.closeWithoutResponse
        && chunkedTransferEncoding == that.chunkedTransferEncoding
        && release == that.release
        && Arrays.equals(body, that.body)
        && headers.equals(that.headers)
        && headerDelay.equals(that.headerDelay)
        && bodyChunkDelay.equals(that.bodyChunkDelay);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        status,
        Arrays.hashCode(body),
        headers,
        headerDelay,
        bodyChunkSize,
        bodyChunkDelay,
        closeWithoutResponse,
        release,
        chunkedTransferEncoding);
  }

  @Override
  public String toString() {
    return "ScriptedResponse[status="
        + status
        + ", bodyBytes="
        + body.length
        + ", headers="
        + headers
        + ", headerDelay="
        + headerDelay
        + ", bodyChunkSize="
        + bodyChunkSize
        + ", bodyChunkDelay="
        + bodyChunkDelay
        + ", closeWithoutResponse="
        + closeWithoutResponse
        + ", held="
        + (release != null)
        + ", chunkedTransferEncoding="
        + chunkedTransferEncoding
        + "]";
  }
}
