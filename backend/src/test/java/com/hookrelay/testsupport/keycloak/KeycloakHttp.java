package com.hookrelay.testsupport.keycloak;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP, form and token helpers of the tests that drive a real Keycloak ({@link
 * KeycloakTestContainer}, steps A.1 and A.9 of {@code docs/AUTH_PLAN.md}). One JDK {@link
 * HttpClient} that never follows a redirect, so a test sees Keycloak's own {@code 302} answers and
 * captures the redirect to the registered callback without following it. Tokens are decoded for
 * inspection only; nothing here verifies a signature (the backend under test does that).
 */
public final class KeycloakHttp {

  /** Timeout of every request. */
  public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  /** A plain Jackson 3 mapper for Keycloak's JSON (test code; the application keeps its own). */
  public static final JsonMapper JSON = JsonMapper.builder().build();

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.NEVER)
          .connectTimeout(Duration.ofSeconds(10))
          .build();

  private KeycloakHttp() {}

  /** The shared client: no redirects, a 10 s connect timeout. */
  public static HttpClient client() {
    return CLIENT;
  }

  /** {@code GET url} with {@code headers}. */
  public static HttpResponse<String> get(String url, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET();
    headers.forEach(request::header);
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** {@code POST url} with the form {@code fields} and {@code headers}. */
  public static HttpResponse<String> post(
      String url, Map<String, String> fields, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(fields)));
    headers.forEach(request::header);
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** {@code application/x-www-form-urlencoded} of {@code fields}, in iteration order. */
  public static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(entry ->
            URLEncoder.encode(entry.getKey(), UTF_8)
                + "="
                + URLEncoder.encode(entry.getValue(), UTF_8))
        .collect(Collectors.joining("&"));
  }

  /** The {@code Location} header, or the empty string. */
  public static String location(HttpResponse<?> response) {
    return response.headers().firstValue("Location").orElse("");
  }

  /**
   * The decoded query parameters of {@code url}, in order; a repeated name keeps its last value.
   */
  public static Map<String, String> queryOf(String url) {
    Map<String, String> query = new LinkedHashMap<>();
    String raw = URI.create(url).getRawQuery();
    if (raw != null) {
      for (String pair : raw.split("&")) {
        String[] parts = pair.split("=", 2);
        query.put(
            URLDecoder.decode(parts[0], UTF_8),
            parts.length > 1 ? URLDecoder.decode(parts[1], UTF_8) : "");
      }
    }
    return query;
  }

  /** The claims (payload) of a compact JWT, decoded without verification. */
  public static JsonNode claims(String jwt) {
    return part(jwt, 1);
  }

  /** The JOSE header of a compact JWT ({@code alg}, {@code kid}, {@code typ}). */
  public static JsonNode header(String jwt) {
    return part(jwt, 0);
  }

  /** A claim or field that is a string or an array of strings, as a list. */
  public static List<String> strings(JsonNode node) {
    List<String> values = new ArrayList<>();
    if (node.isArray()) {
      node.forEach(item -> values.add(item.asString()));
    } else if (node.isString()) {
      values.add(node.asString());
    }
    return values;
  }

  /** {@code Basic base64(urlencode(client) ":" urlencode(secret))} (RFC 6749 section 2.3.1). */
  public static String basic(String clientId, String secret) {
    String credentials =
        URLEncoder.encode(clientId, UTF_8) + ":" + URLEncoder.encode(secret, UTF_8);
    return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(UTF_8));
  }

  /** {@code count} bytes of {@link SecureRandom}. */
  public static byte[] randomBytes(int count) {
    byte[] bytes = new byte[count];
    RANDOM.nextBytes(bytes);
    return bytes;
  }

  /** Unpadded base64url. */
  public static String base64Url(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** A per-run client secret: 43 base64url characters of 32 random bytes, never committed. */
  public static String randomSecret() {
    return base64Url(randomBytes(32));
  }

  private static JsonNode part(String jwt, int index) {
    String[] parts = jwt.split("\\.");
    if (parts.length != 3) {
      throw new IllegalArgumentException("Not a compact JWS: " + parts.length + " parts");
    }
    return JSON.readTree(new String(Base64.getUrlDecoder().decode(parts[index]), UTF_8));
  }
}
