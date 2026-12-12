package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Seeding and probing for the failure-injection tests that run the whole delivery engine against
 * the loopback {@link TlsReceiver} (remediation step R9.1): endpoints are created through the
 * production {@link EndpointService} and then pointed at the receiver's ephemeral port (ruling
 * X-01, {@code docs/testing.md}), events are ingested through the production {@link
 * EventIngestionService}, and signatures are verified with an independent JDK implementation of
 * {@code docs/receiving-webhooks.md} section 5, never with the production signer. Every scenario
 * seeds its own project and receiver path, so scenarios of one class cannot see each other.
 */
final class DeliveryScenario {

  static final String EVENT_TYPE = "resilience.delivered";
  static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(30);
  static final Duration POLL_INTERVAL = Duration.ofMillis(100);

  private static final String HMAC = "HmacSHA256";
  private static final String SECRET_PREFIX = "whsec_";

  private final JdbcTemplate jdbc;
  private final EndpointService endpoints;
  private final EndpointSubscriptionService subscriptions;
  private final EventIngestionService ingestion;
  private final ObjectMapper mapper;
  private final TlsReceiver receiver;

  DeliveryScenario(
      JdbcTemplate jdbc,
      EndpointService endpoints,
      EndpointSubscriptionService subscriptions,
      EventIngestionService ingestion,
      ObjectMapper mapper,
      TlsReceiver receiver) {
    this.jdbc = jdbc;
    this.endpoints = endpoints;
    this.subscriptions = subscriptions;
    this.ingestion = ingestion;
    this.mapper = mapper;
    this.receiver = receiver;
  }

  /**
   * A project and one active API key row (its ID is the replay actor); the key's secret is never
   * used, so a random hash is stored.
   *
   * @param project the project ID
   * @param apiKey the API key ID
   */
  record Tenant(UUID project, UUID apiKey) {}

  /** An endpoint and its one-time signing secret; {@link #toString()} never prints the secret. */
  record RegisteredEndpoint(UUID id, String path, String signingSecret) {
    @Override
    public String toString() {
      return "RegisteredEndpoint[id=" + id + ", path=" + path + ", signingSecret=redacted]";
    }
  }

  Tenant tenant(String label) {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, ?)", organization, label);
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, ?, 'development')",
        project,
        organization,
        label + "-" + project);
    jdbc.update(
        "INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash) VALUES (?, ?, ?, ?, ?)",
        apiKey,
        project,
        label,
        "r91" + UUID.randomUUID().toString().substring(0, 8),
        ApiKeyAuthService.sha256(UUID.randomUUID().toString()));
    return new Tenant(project, apiKey);
  }

  /** Registers {@code path} of the receiver under its own host name and subscribes it. */
  RegisteredEndpoint register(UUID project, String path) {
    return register(project, path, TlsReceiver.HOSTNAME);
  }

  /**
   * Registers {@code https://<host><path>} through the production endpoint service, subscribes it
   * to {@link #EVENT_TYPE} and stores the receiver's port in its URL (the canonical URL has none;
   * the test address policy admits the port only while the receiver runs).
   */
  RegisteredEndpoint register(UUID project, String path, String host) {
    EndpointService.CreatedEndpointResult created =
        endpoints.createEndpoint(project, "https://" + host + path, "r91");
    UUID id = created.endpoint().id();
    int updated =
        jdbc.update(
            "UPDATE endpoints SET url = ? WHERE project_id = ? AND id = ?",
            "https://" + host + ":" + receiver.port() + path,
            project,
            id);
    assertThat(updated).isEqualTo(1);
    subscriptions.createOrUpdateSubscription(project, id, EVENT_TYPE);
    return new RegisteredEndpoint(id, path, created.signingSecret());
  }

  /** Ingests one event through the production service; returns its ID. */
  UUID ingest(UUID project) {
    return ingestion
        .accept(
            project,
            new CreateEventRequest(EVENT_TYPE, mapper.readTree("{\"amount\":\"10.00\"}")),
            null)
        .eventId();
  }

  /** Polls until the delivery of {@code event} has {@code status}; returns the delivery ID. */
  UUID awaitStatus(UUID project, UUID event, String status) {
    Poll.untilEquals(
        DELIVERY_TIMEOUT,
        POLL_INTERVAL,
        "delivery of event " + event + " reaching " + status,
        status,
        () ->
            jdbc
                .queryForList(
                    "SELECT status FROM deliveries WHERE project_id = ? AND event_id = ?",
                    String.class,
                    project,
                    event)
                .stream()
                .findFirst()
                .orElse(null));
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id = ? AND event_id = ?",
        UUID.class,
        project,
        event);
  }

  Map<String, Object> delivery(UUID project, UUID delivery) {
    return jdbc.queryForMap(
        """
        SELECT status, attempt_count, last_error_code, next_attempt_at, lease_owner
        FROM deliveries WHERE project_id = ? AND id = ?
        """,
        project,
        delivery);
  }

  List<Map<String, Object>> attempts(UUID project, UUID delivery) {
    return jdbc.queryForList(
        """
        SELECT attempt_number, outcome, http_status, error_code, started_at, completed_at
        FROM delivery_attempts WHERE project_id = ? AND delivery_id = ? ORDER BY attempt_number
        """,
        project,
        delivery);
  }

  /** The receiver's recorded requests for {@code path}, in arrival order. */
  List<RecordedRequest> requests(String path) {
    return receiver.requests().stream()
        .filter(request -> request.requestTarget().equals(path))
        .toList();
  }

  /**
   * Receiver-side verification ({@code docs/receiving-webhooks.md} section 5) with the JDK only:
   * {@code HMAC-SHA256(key, webhook-id + "." + webhook-timestamp + "." + rawBody)}, standard
   * base64, compared in constant time with every {@code v1} item of the header.
   */
  static boolean signatureMatches(String signingSecret, RecordedRequest request)
      throws GeneralSecurityException {
    String id = request.firstHeader("webhook-id").orElseThrow();
    String timestamp = request.firstHeader("webhook-timestamp").orElseThrow();
    String header = request.firstHeader("webhook-signature").orElseThrow();
    assertThat(signingSecret.startsWith(SECRET_PREFIX))
        .as("signing secret carries the whsec_ prefix")
        .isTrue();
    byte[] key = Base64.getDecoder().decode(signingSecret.substring(SECRET_PREFIX.length()));
    Mac mac = Mac.getInstance(HMAC);
    mac.init(new SecretKeySpec(key, HMAC));
    mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected =
        ("v1," + Base64.getEncoder().encodeToString(mac.doFinal(request.body())))
            .getBytes(StandardCharsets.US_ASCII);
    for (String item : header.split(" ")) {
      if (MessageDigest.isEqual(expected, item.getBytes(StandardCharsets.US_ASCII))) {
        return true;
      }
    }
    return false;
  }
}
