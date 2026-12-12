package com.hookrelay.testsupport.console;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * A JDK {@link HttpClient} for console requests with a bearer token (step A.3 of {@code
 * docs/AUTH_PLAN.md}): bodies are JSON, responses are read as {@code String} so {@code
 * OpenApiContract} can check them.
 */
public final class ConsoleHttp implements AutoCloseable {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  private final HttpClient client;
  private final URI base;

  public ConsoleHttp(int port) {
    this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    this.base = URI.create("http://127.0.0.1:" + port + "/");
  }

  /** {@code GET path} with {@code token}. */
  public HttpResponse<String> get(String path, String token)
      throws IOException, InterruptedException {
    return send("GET", path, token, null);
  }

  /** {@code DELETE path} with {@code token}. */
  public HttpResponse<String> delete(String path, String token)
      throws IOException, InterruptedException {
    return send("DELETE", path, token, null);
  }

  /** {@code method path} with {@code token} and, unless null, the JSON body {@code json}. */
  public HttpResponse<String> send(String method, String path, String token, String json)
      throws IOException, InterruptedException {
    return send(method, path, token, json, Map.of());
  }

  /**
   * {@code method path} with {@code token}, unless null the JSON body {@code json}, and the extra
   * request {@code headers} (for example a replay's {@code Idempotency-Key}, step A.6).
   */
  public HttpResponse<String> send(
      String method, String path, String token, String json, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(base.resolve(path.substring(1))).timeout(TIMEOUT);
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    headers.forEach(request::header);
    if (json == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(json));
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Override
  public void close() {
    client.close();
  }
}
