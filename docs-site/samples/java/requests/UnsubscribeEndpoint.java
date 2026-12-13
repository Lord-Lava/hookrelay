// Remove an endpoint's subscription to an event type (DELETE
// /v1/endpoints/{endpointId}/subscriptions/{eventType}) with the JDK's HTTP client. API_BASE is the
// API's base URL, API_KEY your project API key, ENDPOINT_ID the endpoint's ID and EVENT_TYPE the
// event type, for example order.created.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class UnsubscribeEndpoint {
  private UnsubscribeEndpoint() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/endpoints/" + System.getenv("ENDPOINT_ID") + "/subscriptions/" + System.getenv("EVENT_TYPE"));
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .method("DELETE", HttpRequest.BodyPublishers.noBody())
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
