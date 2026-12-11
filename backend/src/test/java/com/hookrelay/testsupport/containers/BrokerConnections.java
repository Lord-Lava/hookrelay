package com.hookrelay.testsupport.containers;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Closes client connections of one virtual host on the shared broker from the broker side, through
 * the RabbitMQ management HTTP API ({@code DELETE /api/connections/{name}}), as a broker restart or
 * a network failure would (remediation step R9.1). The broker requeues the unacknowledged messages
 * of a closed connection at once. The HTTP API answers in milliseconds, unlike {@code rabbitmqctl},
 * whose CLI start-up takes about a second; a test that must act inside a short window uses this
 * class.
 */
public final class BrokerConnections {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private BrokerConnections() {}

  /**
   * The client connections of {@code virtualHost} that the management API lists. A new connection
   * is listed only after the broker's next statistics emission ({@code
   * collect_statistics_interval}, 5 s by default), so a test that will close connections first
   * polls until the ones it means are listed.
   */
  public static int listed(String virtualHost) {
    return names(virtualHost).size();
  }

  /**
   * Closes every client connection of {@code virtualHost} that the management API lists.
   *
   * @return the number of connections closed
   */
  public static int closeAll(String virtualHost) {
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String authorization = authorization(broker);
    List<String> names = names(virtualHost);
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
      for (String name : names) {
        HttpResponse<String> closed =
            client.send(
                HttpRequest.newBuilder(
                        URI.create(broker.getHttpUrl() + "/api/connections/" + encode(name)))
                    .timeout(TIMEOUT)
                    .header("Authorization", authorization)
                    .header("X-Reason", "R9.1 failure injection")
                    .DELETE()
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        require(closed, 204, "close connection");
      }
      return names.size();
    } catch (IOException exception) {
      throw new IllegalStateException("RabbitMQ management API not reachable", exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted calling the management API", exception);
    }
  }

  private static List<String> names(String virtualHost) {
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
      HttpResponse<String> listed =
          client.send(
              HttpRequest.newBuilder(
                      URI.create(
                          broker.getHttpUrl()
                              + "/api/vhosts/"
                              + encode(virtualHost)
                              + "/connections"))
                  .timeout(TIMEOUT)
                  .header("Authorization", authorization(broker))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      require(listed, 200, "list connections");
      List<String> names = new ArrayList<>();
      for (JsonNode connection : JsonMapper.builder().build().readTree(listed.body())) {
        names.add(connection.path("name").asString());
      }
      return names;
    } catch (IOException exception) {
      throw new IllegalStateException("RabbitMQ management API not reachable", exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted calling the management API", exception);
    }
  }

  private static String authorization(RabbitMQContainer broker) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString(
                (broker.getAdminUsername() + ":" + broker.getAdminPassword())
                    .getBytes(StandardCharsets.UTF_8));
  }

  private static void require(HttpResponse<String> response, int status, String action) {
    if (response.statusCode() != status) {
      throw new IllegalStateException(
          "Management API could not " + action + ": HTTP " + response.statusCode());
    }
  }

  private static String encode(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
