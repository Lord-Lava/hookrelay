package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Seeds execution scenarios through the production write paths and reads their state back.
 *
 * <p>Projects are inserted directly (there is no project API). Endpoints are created through {@link
 * EndpointService#createEndpoint}, so their secrets are encrypted with the scenario's key, then
 * pointed at the receiver's ephemeral port (ruling X-01). Deliveries are frozen through {@link
 * FanoutStore#create}, exactly as fan-out freezes them, so they are due at once and their endpoint
 * control rows exist. Every query here reads one scenario's database, which holds nothing else.
 */
final class ExecutionScenario {

  static final DeliveryPolicy POLICY = new DeliveryPolicy("v1", 8, Duration.ofHours(24));

  private static final Duration STATE_BOUND = Duration.ofSeconds(10);
  private static final Duration PROBE_INTERVAL = Duration.ofMillis(20);
  private static final byte[] BODY =
      "{\"eventType\":\"invoice.paid\",\"data\":{\"amount\":\"49.99\"}}"
          .getBytes(StandardCharsets.UTF_8);

  private final JdbcTemplate jdbc;
  private final EndpointService endpointService;
  private final FanoutStore fanoutStore;
  private final TlsReceiver receiver;

  ExecutionScenario(
      JdbcTemplate jdbc,
      EndpointService endpointService,
      FanoutStore fanoutStore,
      TlsReceiver receiver) {
    this.jdbc = jdbc;
    this.endpointService = endpointService;
    this.fanoutStore = fanoutStore;
    this.receiver = receiver;
  }

  // ==================== SEEDING ====================

  /** Inserts an organisation and a project; returns the project id. */
  UUID project(String label) {
    UUID organizationId = UUID.randomUUID();
    UUID projectId = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,?)", organizationId, label);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        projectId,
        organizationId,
        label + "-" + projectId);
    return projectId;
  }

  /** Registers an endpoint whose receiver path answers every request with {@code reply}. */
  UUID endpoint(UUID projectId, String path, ScriptedResponse reply) {
    receiver.script(path).defaultResponse(reply);
    UUID endpointId =
        endpointService
            .createEndpoint(projectId, receiver.url(path), "execution-scenario")
            .endpoint()
            .id();
    int updated =
        jdbc.update(
            "UPDATE endpoints SET url=? WHERE project_id=? AND id=?",
            receiver.deliveryUrl(path),
            projectId,
            endpointId);
    assertThat(updated).isEqualTo(1);
    return endpointId;
  }

  /** Freezes one event for {@code endpoints}; returns the delivery ids in endpoint order. */
  List<UUID> fanOut(UUID projectId, List<UUID> endpoints) {
    UUID eventId = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
        VALUES (?,?,'invoice.paid','{}',?)
        """,
        eventId,
        projectId,
        "a".repeat(64));
    fanoutStore.create(projectId, eventId, endpoints, BODY, POLICY);
    return endpoints.stream()
        .map(endpointId ->
            jdbc.queryForObject(
                "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
                UUID.class,
                projectId,
                eventId,
                endpointId))
        .toList();
  }

  // ==================== STATE ====================

  String status(UUID projectId, UUID deliveryId) {
    return jdbc.queryForObject(
        "SELECT status FROM deliveries WHERE project_id=? AND id=?",
        String.class,
        projectId,
        deliveryId);
  }

  String lastErrorCode(UUID projectId, UUID deliveryId) {
    return jdbc.queryForObject(
        "SELECT last_error_code FROM deliveries WHERE project_id=? AND id=?",
        String.class,
        projectId,
        deliveryId);
  }

  int count(String sql, Object... arguments) {
    Integer value = jdbc.queryForObject(sql, Integer.class, arguments);
    return value == null ? 0 : value;
  }

  int deliveriesWithStatus(UUID projectId, String status) {
    return count(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND status=?", projectId, status);
  }

  int deliveriesWithStatus(String status) {
    return count("SELECT count(*) FROM deliveries WHERE status=?", status);
  }

  /** Attempt outcomes and error codes of one delivery in attempt order, e.g. {@code UNKNOWN/X}. */
  List<String> attempts(UUID projectId, UUID deliveryId) {
    return jdbc.queryForList(
        """
        SELECT outcome || '/' || coalesce(error_code, '-') FROM delivery_attempts
        WHERE project_id=? AND delivery_id=? ORDER BY attempt_number
        """,
        String.class,
        projectId,
        deliveryId);
  }

  Instant databaseNow() {
    return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  /** Waits, on the database clock, until the delivery's lease has expired. */
  void awaitLeaseExpired(UUID projectId, UUID deliveryId) {
    Poll.until(
        STATE_BOUND,
        PROBE_INTERVAL,
        "lease of " + deliveryId + " to expire on the database clock",
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    """
                    SELECT lease_expires_at <= clock_timestamp() FROM deliveries
                    WHERE project_id=? AND id=?
                    """,
                    Boolean.class,
                    projectId,
                    deliveryId)));
  }

  /** Waits, on the database clock, until the delivery is due again. */
  void awaitDue(UUID projectId, UUID deliveryId) {
    Poll.until(
        STATE_BOUND,
        PROBE_INTERVAL,
        "delivery " + deliveryId + " to be due on the database clock",
        () ->
            Boolean.TRUE.equals(
                jdbc.queryForObject(
                    """
                    SELECT status IN ('PENDING','RETRY_SCHEDULED')
                      AND next_attempt_at <= clock_timestamp()
                    FROM deliveries WHERE project_id=? AND id=?
                    """,
                    Boolean.class,
                    projectId,
                    deliveryId)));
  }

  /** Waits until the delivery has the given status. */
  void awaitStatus(UUID projectId, UUID deliveryId, String expected, Duration bound) {
    Poll.untilEquals(
        bound,
        PROBE_INTERVAL,
        "delivery " + deliveryId + " status",
        expected,
        () -> status(projectId, deliveryId));
  }
}
