package com.hookrelay.testsupport.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Endpoints, subscriptions, events and deliveries of a project for the console mirror tests (step
 * A.6 of {@code docs/AUTH_PLAN.md}), made through the same services and stores the machine API
 * uses, on the test's own thread: no console request is running there, so the mutation listeners
 * lock nothing and write no organization audit row. Endpoint URLs are public IPv4 literals (no
 * DNS), unique per call; event data holds a number and a nested object, so a body comparison covers
 * the stored JSON.
 */
public final class ProjectResourceFixtures {

  /** The fan-out body of every fixture delivery. */
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  private static final Duration LEASE = Duration.ofSeconds(60);

  private final JdbcTemplate jdbc;
  private final EndpointService endpoints;
  private final EndpointSubscriptionService subscriptions;
  private final FanoutStore fanout;
  private final DeliveryStore deliveries;
  private final DeliveryPolicyProvider policies;

  public ProjectResourceFixtures(
      JdbcTemplate jdbc,
      EndpointService endpoints,
      EndpointSubscriptionService subscriptions,
      FanoutStore fanout,
      DeliveryStore deliveries,
      DeliveryPolicyProvider policies) {
    this.jdbc = jdbc;
    this.endpoints = endpoints;
    this.subscriptions = subscriptions;
    this.fanout = fanout;
    this.deliveries = deliveries;
    this.policies = policies;
  }

  /**
   * One dead-lettered delivery with its story: the endpoint (enabled, subscribed to {@code
   * order.created}), the event, the delivery and its one permanent-failure attempt.
   */
  public record DeadLetter(UUID endpoint, UUID event, UUID delivery) {}

  /** A unique HTTPS URL on a public IPv4 literal. */
  public static String newUrl() {
    return "https://8.8.4.62/console-" + UUID.randomUUID();
  }

  /** An enabled endpoint of {@code project}. */
  public UUID endpoint(UUID project) {
    return endpoints.createEndpoint(project, newUrl(), "console fixture").endpoint().id();
  }

  /** A disabled endpoint of {@code project}. */
  public UUID disabledEndpoint(UUID project) {
    UUID endpoint = endpoint(project);
    endpoints.disableEndpoint(endpoint, project);
    return endpoint;
  }

  /** Subscribes {@code endpoint} to {@code eventType}. */
  public void subscribe(UUID project, UUID endpoint, String eventType) {
    subscriptions.createOrUpdateSubscription(project, endpoint, eventType);
  }

  /**
   * An accepted event of {@code project} whose data is {@code {"amount": 10.50, "items": {...}}}.
   */
  public UUID event(UUID project) {
    UUID event = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO events (id, project_id, event_type, payload, request_fingerprint)"
            + " VALUES (?, ?, 'order.created', CAST(? AS jsonb), ?)",
        event,
        project,
        "{\"amount\": 10.50, \"items\": {\"sku\": \"A-1\", \"count\": 2}}",
        "c".repeat(64));
    return event;
  }

  /** The pending delivery that fan-out creates for {@code event} and {@code endpoint}. */
  public UUID delivery(UUID project, UUID endpoint, UUID event) {
    return fanOut(project, event, List.of(endpoint)).getFirst();
  }

  /**
   * The one fan-out of {@code event} (an event fans out once) to {@code recipients}: their pending
   * deliveries, in the order of {@code recipients}.
   */
  public List<UUID> fanOut(UUID project, UUID event, List<UUID> recipients) {
    fanout.create(project, event, recipients, BODY, policies.current());
    return recipients.stream()
        .map(endpoint ->
            jdbc.queryForObject(
                "SELECT id FROM deliveries WHERE project_id = ? AND event_id = ? AND endpoint_id = ?",
                UUID.class,
                project,
                event,
                endpoint))
        .toList();
  }

  /** A delivery of a new endpoint, dead-lettered by one permanent failure (HTTP 404). */
  public DeadLetter deadLetter(UUID project) {
    UUID endpoint = endpoint(project);
    subscribe(project, endpoint, "order.created");
    UUID event = event(project);
    UUID delivery = delivery(project, endpoint, event);
    deadLetter(project, delivery);
    return new DeadLetter(endpoint, event, delivery);
  }

  /** Dead-letters the pending {@code delivery} by one permanent failure (HTTP 404). */
  public void deadLetter(UUID project, UUID delivery) {
    Delivery claimed = deliveries.claim(project, delivery, "console-worker", LEASE).orElseThrow();
    UUID attempt =
        deliveries
            .startAttempt(project, delivery, claimed.leaseToken(), Duration.ZERO)
            .attempt()
            .orElseThrow()
            .id();
    assertThat(
            deliveries.finishAttempt(
                project,
                delivery,
                claimed.leaseToken(),
                attempt,
                AttemptOutcome.PERMANENT_FAILURE,
                404,
                5L,
                "HTTP_4XX",
                null))
        .isTrue();
  }

  /** The number of cycles of {@code delivery}, cycle 0 included. */
  public int cycles(UUID project, UUID delivery) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM delivery_cycles WHERE project_id = ? AND delivery_id = ?",
        Integer.class,
        project,
        delivery);
  }

  /**
   * Every column of the endpoint row, the signing-secret nonce as hex (a {@code bytea} reads as an
   * array, which a map comparison would compare by identity).
   */
  public Map<String, Object> endpointRow(UUID endpoint) {
    return jdbc.queryForMap(
        "SELECT id, project_id, url, description, enabled, signing_secret_ciphertext,"
            + " encode(signing_secret_nonce, 'hex') AS signing_secret_nonce,"
            + " signing_secret_key_version, signing_secret_format, created_at, updated_at,"
            + " deleted_at FROM endpoints WHERE id = ?",
        endpoint);
  }

  /** Every column of the delivery row (none is a {@code bytea}), for a comparison. */
  public Map<String, Object> deliveryRow(UUID delivery) {
    return jdbc.queryForMap("SELECT * FROM deliveries WHERE id = ?", delivery);
  }

  /** The nondeleted endpoints of {@code project}. */
  public int liveEndpoints(UUID project) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM endpoints WHERE project_id = ? AND deleted_at IS NULL",
        Integer.class,
        project);
  }
}
