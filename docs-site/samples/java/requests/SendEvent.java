// Send one event (POST /v1/events) with the JDK's HTTP client. API_BASE is the API's base URL,
// API_KEY your project API key and IDEMPOTENCY_KEY your own ID for this event, for example
// order-1234-created. Send the same IDEMPOTENCY_KEY again to repeat the request safely.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class SendEvent {
  private SendEvent() {}

  public static void main(String[] args) throws Exception {
    String idempotencyKey = System.getenv("IDEMPOTENCY_KEY");
    if (idempotencyKey == null || idempotencyKey.isEmpty()) {
      System.err.println("Set IDEMPOTENCY_KEY to your own ID for this event, for example order-1234-created.");
      System.exit(1);
    }
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/events");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", idempotencyKey)
        .method("POST", HttpRequest.BodyPublishers.ofString("""
            {"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}"""))
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
