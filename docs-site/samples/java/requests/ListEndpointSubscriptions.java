// List an endpoint's subscriptions (GET /v1/endpoints/{endpointId}/subscriptions) with the JDK's
// HTTP client. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID the
// endpoint's ID.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ListEndpointSubscriptions {
  private ListEndpointSubscriptions() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/endpoints/" + System.getenv("ENDPOINT_ID") + "/subscriptions?page=0&size=20");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .method("GET", HttpRequest.BodyPublishers.noBody())
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
