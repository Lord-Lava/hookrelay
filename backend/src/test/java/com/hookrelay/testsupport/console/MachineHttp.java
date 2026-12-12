package com.hookrelay.testsupport.console;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * A JDK {@link HttpClient} for machine API requests with an {@code X-Api-Key}, the twin side of the
 * console mirror tests (step A.6 of {@code docs/AUTH_PLAN.md}): bodies are JSON, responses are read
 * as {@code String} so {@code OpenApiContract} can check them and a test can compare them with the
 * console's.
 */
public final class MachineHttp implements AutoCloseable {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  private final HttpClient client;
  private final URI base;

  public MachineHttp(int port) {
    this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    this.base = URI.create("http://127.0.0.1:" + port + "/");
  }

  /** {@code GET path} with {@code apiKey}. */
  public HttpResponse<String> get(String path, String apiKey)
      throws IOException, InterruptedException {
    return send("GET", path, apiKey, null, Map.of());
  }

  /** {@code method path} with {@code apiKey}, unless null the JSON body, and extra headers. */
  public HttpResponse<String> send(
      String method, String path, String apiKey, String json, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(base.resolve(path.substring(1)))
            .timeout(TIMEOUT)
            .header("X-Api-Key", apiKey);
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
