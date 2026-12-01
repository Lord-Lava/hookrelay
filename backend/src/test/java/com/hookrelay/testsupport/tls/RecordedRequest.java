package com.hookrelay.testsupport.tls;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * One request observed by the {@link TlsReceiver}.
 *
 * @param method HTTP method
 * @param requestTarget request target as it appeared in the request line (path and query,
 *     percent-encoding preserved); unlike {@code rawPath} it is not re-parsed. A target starting
 *     with {@code //} cannot be relied on here: on JDK 25.0.5 (the CI JDK; 25.0.2 still dispatched
 *     it) {@code com.sun.net.httpserver} answers it with {@code 400 Bad Request} before any handler
 *     runs, so such a request is not recorded. The raw TLS socket server of {@code
 *     SsrfSafeWebhookTransportTlsIntegrationTest} covers that case
 * @param httpVersion protocol version from the request line, for example {@code HTTP/1.1}
 * @param rawPath request path exactly as sent (percent-encoding preserved)
 * @param rawQuery raw query string, or {@code null} when absent
 * @param headers request headers under lower-case names ({@link Locale#ROOT}), looked up
 *     case-insensitively; values of names that differ only in case are merged in map order
 * @param body request body, capped at {@link TlsReceiver#MAX_RECORDED_BODY_BYTES}
 * @param receivedAt when the receiver finished reading the request
 * @param sniNames server names the client requested via SNI in this connection's handshake
 * @param tlsProtocol negotiated protocol, for example {@code TLSv1.3}
 * @param remoteAddress the client's address and port as seen by the receiver
 */
public record RecordedRequest(
    String method,
    String requestTarget,
    String httpVersion,
    String rawPath,
    String rawQuery,
    Map<String, List<String>> headers,
    byte[] body,
    Instant receivedAt,
    List<String> sniNames,
    String tlsProtocol,
    InetSocketAddress remoteAddress) {

  public RecordedRequest {
    // Canonical lower-case keys keep equals (case-insensitive lookups) and hashCode (the stored
    // key strings) consistent; merging keeps every value of a name sent under two spellings.
    TreeMap<String, List<String>> caseInsensitive = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    headers.forEach((name, values) ->
        caseInsensitive.merge(
            name.toLowerCase(Locale.ROOT), List.copyOf(values), RecordedRequest::concatenate));
    headers = Collections.unmodifiableMap(caseInsensitive);
    body = body.clone();
    sniNames = List.copyOf(sniNames);
  }

  private static List<String> concatenate(List<String> first, List<String> second) {
    return Stream.concat(first.stream(), second.stream()).toList();
  }

  /** First value of a header (case-insensitive name). */
  public Optional<String> firstHeader(String name) {
    List<String> values = headers.get(name);
    return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
  }

  /** Returns a copy of the body bytes. */
  @Override
  public byte[] body() {
    return body.clone();
  }

  /** The body decoded as UTF-8. */
  public String bodyAsString() {
    return new String(body, StandardCharsets.UTF_8);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof RecordedRequest that
        && Objects.equals(method, that.method)
        && Objects.equals(requestTarget, that.requestTarget)
        && Objects.equals(httpVersion, that.httpVersion)
        && Objects.equals(rawPath, that.rawPath)
        && Objects.equals(rawQuery, that.rawQuery)
        && headers.equals(that.headers)
        && Arrays.equals(body, that.body)
        && Objects.equals(receivedAt, that.receivedAt)
        && sniNames.equals(that.sniNames)
        && Objects.equals(tlsProtocol, that.tlsProtocol)
        && Objects.equals(remoteAddress, that.remoteAddress);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        method,
        requestTarget,
        httpVersion,
        rawPath,
        rawQuery,
        headers,
        Arrays.hashCode(body),
        receivedAt,
        sniNames,
        tlsProtocol,
        remoteAddress);
  }

  @Override
  public String toString() {
    return "RecordedRequest["
        + method
        + " "
        + requestTarget
        + " "
        + httpVersion
        + ", bodyBytes="
        + body.length
        + ", sniNames="
        + sniNames
        + ", tlsProtocol="
        + tlsProtocol
        + ", remoteAddress="
        + remoteAddress
        + "]";
  }
}
