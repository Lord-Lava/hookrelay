package com.hookrelay.testsupport;

import com.hookrelay.testsupport.OpenApiContract.Operation;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Builds one well-formed request for any documented operation (remediation step R7.2), so a test
 * can call every operation of {@code docs/openapi.yaml} and prove a status that applies to all of
 * them: path IDs are the given UUID, the subscription event type is {@value #EVENT_TYPE}, the
 * replay carries an {@code Idempotency-Key}, and an operation with a request body gets a minimal
 * valid JSON body.
 */
public final class ContractRequests {

  /** The event type used for {@code {eventType}} path parameters and event bodies. */
  public static final String EVENT_TYPE = "contract.event";

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  /** Minimal valid bodies of the operations that declare one, keyed by method and template. */
  private static final Map<String, String> BODIES =
      Map.ofEntries(
          Map.entry("post /v1/events", "{\"eventType\":\"" + EVENT_TYPE + "\",\"data\":{}}"),
          Map.entry("post /v1/endpoints", "{\"url\":\"https://8.8.8.8/contract\"}"),
          Map.entry("patch /v1/endpoints/{endpointId}", "{}"),
          Map.entry("post /v1/deliveries/{deliveryId}/replay", "{}"),
          Map.entry("post /v1/console/organizations", "{\"name\":\"Contract organization\"}"),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}",
              "{\"name\":\"Contract organization\"}"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate",
              "{\"confirmName\":\"Contract organization\"}"),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId}",
              "{\"role\":\"viewer\"}"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations",
              "{\"email\":\"contract@example.com\",\"role\":\"viewer\"}"),
          Map.entry(
              "post /v1/console/invitations/accept",
              "{\"token\":\"hri_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects",
              "{\"name\":\"Contract project\",\"environment\":\"staging\"}"),
          Map.entry("patch /v1/console/projects/{projectId}", "{\"name\":\"Contract project\"}"),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys", "{\"name\":\"Contract key\"}"),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints",
              "{\"url\":\"https://8.8.8.8/contract\"}"),
          Map.entry("patch /v1/console/projects/{projectId}/endpoints/{endpointId}", "{}"),
          Map.entry("post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay", "{}"));

  private ContractRequests() {}

  /** The operation's path with every UUID parameter set to {@code id}. */
  public static String path(Operation operation, UUID id) {
    return operation.path(name -> operation.uuidPathParameter(name) ? id.toString() : EVENT_TYPE);
  }

  /** The minimal valid JSON body of {@code operation}, or null when it declares none. */
  public static String body(Operation operation) {
    String body = BODIES.get(operation.method() + " " + operation.pathTemplate());
    if (operation.hasRequestBody() && body == null) {
      throw new IllegalStateException("No sample body for " + operation);
    }
    return body;
  }

  /**
   * A request for {@code operation} on {@code base} with its minimal valid body (if any), the
   * replay's {@code Idempotency-Key} and, unless null, the {@code X-Api-Key}. {@code base} is the
   * application's root, with or without a trailing slash, and keeps its servlet context path:
   * {@code http://host/relay} sends {@code POST /v1/events} to {@code /relay/v1/events}.
   */
  public static HttpRequest.Builder request(URI base, Operation operation, UUID id, String apiKey) {
    String body = body(operation);
    return request(
        base,
        operation,
        id,
        apiKey,
        body == null ? null : body.getBytes(StandardCharsets.UTF_8),
        "application/json");
  }

  /** As {@link #request(URI, Operation, UUID, String)} with the given body and content type. */
  public static HttpRequest.Builder request(
      URI base, Operation operation, UUID id, String apiKey, byte[] body, String contentType) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(uri(base, path(operation, id))).timeout(TIMEOUT);
    if (apiKey != null) builder.header("X-Api-Key", apiKey);
    if (operation.pathTemplate().endsWith("/replay")) {
      builder.header("Idempotency-Key", "contract-" + UUID.randomUUID());
    }
    if (body == null) {
      return builder.method(operation.httpMethod(), HttpRequest.BodyPublishers.noBody());
    }
    return builder
        .header("Content-Type", contentType)
        .method(operation.httpMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
  }

  /**
   * {@code path} (absolute within the application) under {@code base}. {@link URI#resolve} with an
   * absolute path would drop the context path, so the path is resolved relative to {@code base} as
   * a directory.
   */
  static URI uri(URI base, String path) {
    if (!path.startsWith("/")) {
      throw new IllegalArgumentException("An operation path starts with /: " + path);
    }
    String root = base.toString();
    URI directory = URI.create(root.endsWith("/") ? root : root + "/");
    return directory.resolve(path.substring(1));
  }
}
