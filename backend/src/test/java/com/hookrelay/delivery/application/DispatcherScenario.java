package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seeds dispatcher scenarios through the production write paths of a running context.
 *
 * <p>Projects are inserted directly (there is no project API). Endpoints are created through {@link
 * EndpointService#createEndpoint}, so their signing secrets are encrypted with the context's key,
 * and then pointed at the receiver's ephemeral port (ruling X-01). Deliveries are frozen through
 * {@link FanoutStore#create}, exactly as fan-out does, so they are due at once. Each scenario
 * records the receiver paths it scripted, so a test can reset them afterwards.
 */
final class DispatcherScenario {

  static final DeliveryPolicy POLICY = new DeliveryPolicy("v1", 8, Duration.ofHours(24));

  private static final byte[] BODY =
      "{\"eventType\":\"order.created\",\"data\":{\"amount\":\"10.00\"}}"
          .getBytes(StandardCharsets.UTF_8);

  private final JdbcTemplate jdbc;
  private final EndpointService endpointService;
  private final FanoutStore fanoutStore;
  private final TransactionTemplate transactions;
  private final TlsReceiver receiver;
  private final List<UUID> projects = new ArrayList<>();
  private final List<String> paths = new ArrayList<>();

  DispatcherScenario(
      JdbcTemplate jdbc,
      EndpointService endpointService,
      FanoutStore fanoutStore,
      TransactionTemplate transactions,
      TlsReceiver receiver) {
    this.jdbc = jdbc;
    this.endpointService = endpointService;
    this.fanoutStore = fanoutStore;
    this.transactions = transactions;
    this.receiver = receiver;
  }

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
    projects.add(projectId);
    return projectId;
  }

  /** Registers an endpoint whose receiver path answers every request with {@code reply}. */
  UUID endpoint(UUID projectId, String path, ScriptedResponse reply) {
    receiver.script(path).defaultResponse(reply);
    paths.add(path);
    UUID endpointId =
        endpointService
            .createEndpoint(projectId, receiver.url(path), "dispatcher-scenario")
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
    UUID eventId = event(projectId);
    fanoutStore.create(projectId, eventId, endpoints, BODY, POLICY);
    return endpoints.stream()
        .map(endpointId -> deliveryId(projectId, eventId, endpointId))
        .toList();
  }

  /**
   * Seeds a delivery whose lease was abandoned by another node 30 s ago. Fan-out and the lease
   * rewrite commit together, so no dispatcher can claim the row while it is still PENDING.
   */
  UUID abandonedLease(UUID projectId, UUID endpointId, String owner) {
    UUID eventId = event(projectId);
    transactions.executeWithoutResult(status -> {
      fanoutStore.create(projectId, eventId, List.of(endpointId), BODY, POLICY);
      int leased =
          jdbc.update(
              """
              UPDATE deliveries SET status='IN_PROGRESS', next_attempt_at=NULL, lease_owner=?,
                lease_token=?, lease_expires_at=clock_timestamp() - interval '30 seconds',
                updated_at=clock_timestamp()
              WHERE project_id=? AND event_id=? AND status='PENDING'
              """,
              owner,
              UUID.randomUUID(),
              projectId,
              eventId);
      assertThat(leased).isEqualTo(1);
    });
    return deliveryId(projectId, eventId, endpointId);
  }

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

  Instant updatedAt(UUID projectId, UUID deliveryId) {
    return jdbc.queryForObject(
            "SELECT updated_at FROM deliveries WHERE project_id=? AND id=?",
            OffsetDateTime.class,
            projectId,
            deliveryId)
        .toInstant();
  }

  Instant nextAttemptAt(UUID projectId, UUID deliveryId) {
    return jdbc.queryForObject(
            "SELECT next_attempt_at FROM deliveries WHERE project_id=? AND id=?",
            OffsetDateTime.class,
            projectId,
            deliveryId)
        .toInstant();
  }

  /** Attempts of the project that were started and not yet finished. */
  int startedAttempts(UUID projectId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND outcome='STARTED'",
        Integer.class,
        projectId);
  }

  int deliveriesWithStatus(UUID projectId, String status) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND status=?",
        Integer.class,
        projectId,
        status);
  }

  /** Deliveries of every scenario project that are not terminal yet. */
  int unfinishedDeliveries() {
    int unfinished = 0;
    for (UUID projectId : projects) {
      unfinished +=
          jdbc.queryForObject(
              """
              SELECT count(*) FROM deliveries
              WHERE project_id=? AND status IN ('PENDING','IN_PROGRESS','RETRY_SCHEDULED')
              """,
              Integer.class,
              projectId);
    }
    return unfinished;
  }

  Instant databaseNow() {
    return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  /** Makes every scripted path answer at once, so queued and in-flight work can finish. */
  void answerEverythingImmediately() {
    paths.forEach(path -> receiver.script(path).reset());
  }

  private UUID event(UUID projectId) {
    UUID eventId = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
        VALUES (?,?,'order.created','{}',?)
        """,
        eventId,
        projectId,
        "a".repeat(64));
    return eventId;
  }

  private UUID deliveryId(UUID projectId, UUID eventId, UUID endpointId) {
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        UUID.class,
        projectId,
        eventId,
        endpointId);
  }
}
