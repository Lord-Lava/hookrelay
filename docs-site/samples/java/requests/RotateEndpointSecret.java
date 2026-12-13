// Rotate an endpoint's signing secret (POST /v1/endpoints/{endpointId}/rotate-secret) with the
// JDK's HTTP client. API_BASE is the API's base URL, API_KEY your project API key and ENDPOINT_ID
// the endpoint's ID. The response shows the new signing secret once: store it in your secret
// manager.
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class RotateEndpointSecret {
  private RotateEndpointSecret() {}

  public static void main(String[] args) throws Exception {
    URI uri = URI.create(System.getenv("API_BASE") + "/v1/endpoints/" + System.getenv("ENDPOINT_ID") + "/rotate-secret");
    HttpRequest request = HttpRequest.newBuilder(uri)
        .timeout(Duration.ofSeconds(10))
        .header("X-Api-Key", System.getenv("API_KEY"))
        .method("POST", HttpRequest.BodyPublishers.noBody())
        .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      System.out.println(response.statusCode() + " " + response.body());
    }
  }
}
