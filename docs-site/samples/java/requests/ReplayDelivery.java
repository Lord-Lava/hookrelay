// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with the JDK's HTTP
// client. API_BASE is the API's base URL, API_KEY your project API key and DELIVERY_ID the
// delivery's ID. Send the same Idempotency-Key and reason again to repeat the replay safely.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

public final class ReplayDelivery {
  private ReplayDelivery() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/deliveries/" + System.getenv("DELIVERY_ID") + "/replay");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .method("POST", HttpRequest.BodyPublishers.ofString("""
            {"reason":"receiver fixed"}"""))
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
