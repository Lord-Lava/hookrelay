// Replay a dead-lettered delivery (POST /v1/deliveries/{deliveryId}/replay) with the JDK's HTTP
// client. API_BASE is the API's base URL, API_KEY your project API key, DELIVERY_ID the delivery's
// ID and IDEMPOTENCY_KEY your own ID for this replay, for example incident-4711-replay. Send the
// same IDEMPOTENCY_KEY and reason again to repeat the replay safely.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class ReplayDelivery {
  private ReplayDelivery() {}

  public static void main(String[] args) throws Exception {
    String idempotencyKey = System.getenv("IDEMPOTENCY_KEY");
    if (idempotencyKey == null || idempotencyKey.isEmpty()) {
      System.err.println("Set IDEMPOTENCY_KEY to your own ID for this replay, for example incident-4711-replay.");
      System.exit(1);
    }
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/deliveries/" + System.getenv("DELIVERY_ID") + "/replay");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", idempotencyKey)
        .method("POST", HttpRequest.BodyPublishers.ofString("""
            {"reason":"receiver fixed"}"""))
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
