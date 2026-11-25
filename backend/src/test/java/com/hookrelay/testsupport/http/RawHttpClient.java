package com.hookrelay.testsupport.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal HTTP/1.1 client that writes the request line byte-for-byte.
 *
 * <p>{@code java.net.http.HttpClient} needs a {@code java.net.URI}, which rejects malformed escapes
 * such as {@code %zz} and may re-encode other adversarial request-targets. This client sends the
 * target verbatim, asks the server to close the connection ({@code Connection: close}) and reads
 * the response until end of stream, so a test observes exactly what the server answered to exactly
 * the bytes it was sent. Responses with {@code Transfer-Encoding: chunked} are de-chunked; a {@code
 * HEAD} response has no body.
 */
public final class RawHttpClient {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
  private static final byte[] HEAD_TERMINATOR = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] LINE_TERMINATOR = "\r\n".getBytes(StandardCharsets.US_ASCII);

  private final String host;
  private final int port;

  public RawHttpClient(String host, int port) {
    this.host = host;
    this.port = port;
  }

  /**
   * Sends one request and returns the parsed response.
   *
   * @param method request method, written as given
   * @param target request-target, written as given (no encoding or normalization)
   * @param headers request headers; {@code Host}, {@code Connection} and, for a non-empty body,
   *     {@code Content-Length} are added by this client
   * @param body request body; empty for none
   */
  public RawHttpResponse send(
      String method, String target, Map<String, String> headers, byte[] body) throws IOException {
    StringBuilder head = new StringBuilder();
    head.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
    head.append("Host: ").append(host).append(':').append(port).append("\r\n");
    head.append("Connection: close\r\n");
    headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
    if (body.length > 0) {
      head.append("Content-Length: ").append(body.length).append("\r\n");
    }
    head.append("\r\n");
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(host, port), (int) CONNECT_TIMEOUT.toMillis());
      socket.setSoTimeout((int) READ_TIMEOUT.toMillis());
      OutputStream output = socket.getOutputStream();
      output.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
      output.write(body);
      output.flush();
      return parse(method, socket.getInputStream().readAllBytes());
    }
  }

  static RawHttpResponse parse(String method, byte[] raw) {
    int headEnd = indexOf(raw, HEAD_TERMINATOR, 0);
    if (headEnd < 0) {
      throw new IllegalStateException("Response has no complete header section");
    }
    String[] lines = new String(raw, 0, headEnd, StandardCharsets.ISO_8859_1).split("\r\n");
    String[] statusLine = lines[0].split(" ", 3);
    if (statusLine.length < 2 || !statusLine[0].startsWith("HTTP/")) {
      throw new IllegalStateException("Malformed status line");
    }
    int status = Integer.parseInt(statusLine[1]);
    Map<String, String> headers = new LinkedHashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon <= 0) {
        throw new IllegalStateException("Malformed header line");
      }
      headers.putIfAbsent(
          lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
          lines[i].substring(colon + 1).trim());
    }
    byte[] content = Arrays.copyOfRange(raw, headEnd + HEAD_TERMINATOR.length, raw.length);
    if ("HEAD".equals(method)) {
      content = new byte[0];
    } else if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
      content = dechunk(content);
    }
    return new RawHttpResponse(status, headers, content);
  }

  private static byte[] dechunk(byte[] chunked) {
    ByteArrayOutputStream decoded = new ByteArrayOutputStream();
    int position = 0;
    while (true) {
      int lineEnd = indexOf(chunked, LINE_TERMINATOR, position);
      if (lineEnd < 0) {
        throw new IllegalStateException("Truncated chunked body");
      }
      String sizeLine =
          new String(chunked, position, lineEnd - position, StandardCharsets.US_ASCII);
      int size = Integer.parseInt(sizeLine.split(";", 2)[0].trim(), 16);
      if (size == 0) {
        return decoded.toByteArray();
      }
      int dataStart = lineEnd + LINE_TERMINATOR.length;
      if (dataStart + size > chunked.length) {
        throw new IllegalStateException("Truncated chunked body");
      }
      decoded.write(chunked, dataStart, size);
      position = dataStart + size + LINE_TERMINATOR.length;
    }
  }

  private static int indexOf(byte[] data, byte[] needle, int from) {
    for (int i = from; i <= data.length - needle.length; i++) {
      if (Arrays.equals(data, i, i + needle.length, needle, 0, needle.length)) {
        return i;
      }
    }
    return -1;
  }
}
