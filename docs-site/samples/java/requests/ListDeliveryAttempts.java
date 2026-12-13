// List a delivery's attempts (GET /v1/deliveries/{deliveryId}/attempts) with the JDK's HTTP client.
// API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the delivery's ID.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ListDeliveryAttempts {
  private ListDeliveryAttempts() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/deliveries/" + System.getenv("DELIVERY_ID") + "/attempts?limit=50");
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
