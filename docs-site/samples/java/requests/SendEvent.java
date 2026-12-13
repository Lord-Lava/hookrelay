// Send one event (POST /v1/events) with the JDK's HTTP client. API_BASE is the API's base URL and
// API_KEY your project API key. Send the same Idempotency-Key again to repeat the request safely.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

public final class SendEvent {
  private SendEvent() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/events");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .method("POST", HttpRequest.BodyPublishers.ofString("""
            {"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}"""))
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
