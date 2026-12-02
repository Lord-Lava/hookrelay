package com.hookrelay.testsupport.http;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A response read by {@link RawHttpClient}.
 *
 * @param status the status code from the status line
 * @param headers the first value of each header, keyed by lower-case name
 * @param body the de-chunked body bytes; empty for {@code HEAD} and for responses without a body
 */
public record RawHttpResponse(int status, Map<String, String> headers, byte[] body) {

  public RawHttpResponse {
    headers = Map.copyOf(headers);
    body = body.clone();
  }

  /** Returns the first value of the named header; the name is matched case-insensitively. */
  public Optional<String> header(String name) {
    return Optional.ofNullable(headers.get(name.toLowerCase(Locale.ROOT)));
  }

  /** Returns the body decoded as UTF-8. */
  public String bodyAsString() {
    return new String(body, StandardCharsets.UTF_8);
  }

  @Override
  public byte[] body() {
    return body.clone();
  }
}
