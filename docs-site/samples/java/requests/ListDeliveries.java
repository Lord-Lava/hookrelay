// List the project's dead-lettered deliveries (GET /v1/deliveries) with the JDK's HTTP client.
// API_BASE is the API's base URL and API_KEY your project API key.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ListDeliveries {
  private ListDeliveries() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/deliveries?status=DEAD_LETTERED&limit=20");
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
