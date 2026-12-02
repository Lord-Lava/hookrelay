package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.domain.FanoutRejection;
import com.hookrelay.delivery.domain.FanoutSnapshot;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Fan-out creates the endpoint dispatch control rows the claim locks (remediation step R3.2,
 * ADR-017): one per recipient, in the fan-out transaction, without waiting for a claim that holds
 * an existing row. Real PostgreSQL through {@link AbstractDeliveryIntegrationTest}.
 */
class FanoutStoreIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final DeliveryPolicy POLICY = new DeliveryPolicy("v1", 8, Duration.ofHours(24));
  private static final byte[] BODY = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  private FanoutStore fanouts;

  @BeforeEach
  protected void setUp() {
    super.setUp();
    fanouts = new FanoutStore(jdbc, tx);
  }

  // ==================== CONTROL ROW TESTS ====================

  @Test
  void givenFanout_whenCreate_thenControlRowsExistForEveryRecipient() {
    // Given: three recipients and one endpoint that is not a recipient
    List<UUID> recipients = endpoints(3);
    UUID bystander = endpoints(1).getFirst();

    // When
    FanoutSnapshot snapshot = fanouts.create(project, event, recipients, BODY, POLICY);

    // Then
    assertThat(snapshot.recipientCount()).isEqualTo(3);
    assertThat(controlRows()).containsExactlyInAnyOrderElementsOf(recipients);
    assertThat(controlRows()).doesNotContain(bystander);
  }

  @Test
  void givenSubscribedFanout_whenCreateSubscribed_thenControlRowsExistForEveryRecipient() {
    // Given: two of three endpoints subscribe to the event type
    List<UUID> endpoints = endpoints(3);
    subscribe(endpoints.get(0), "test.created");
    subscribe(endpoints.get(2), "test.created");

    // When
    FanoutSnapshot snapshot =
        fanouts.createSubscribed(project, event, "test.created", BODY, POLICY);

    // Then
    assertThat(snapshot.recipientCount()).isEqualTo(2);
    assertThat(controlRows()).containsExactlyInAnyOrder(endpoints.get(0), endpoints.get(2));
  }

  @Test
  void givenFanoutRolledBack_whenInspectingControls_thenNoControlRowCommitted() {
    // Given
    List<UUID> recipients = endpoints(2);

    // When: the fan-out transaction rolls back
    tx.executeWithoutResult(status -> {
      fanouts.create(project, event, recipients, BODY, POLICY);
      status.setRollbackOnly();
    });

    // Then: control rows are part of the same transaction as the deliveries
    assertThat(controlRows()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class)).isZero();
  }

  @Test
  void givenControlRowLockedByAnotherSession_whenFanout_thenFanoutDoesNotWait() throws Exception {
    // Given: the recipient already has a control row, held FOR UPDATE by another session (as a
    // claim transaction holds it)
    UUID recipient = endpoints(1).getFirst();
    fanouts.create(project, event, List.of(recipient), BODY, POLICY);
    UUID nextEvent = UUID.randomUUID();
    seedEvent(nextEvent, project);
    FanoutSnapshot snapshot;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              """
              SELECT endpoint_id FROM endpoint_dispatch_controls
              WHERE project_id=? AND endpoint_id=? FOR UPDATE
              """)) {
        lock.setObject(1, project);
        lock.setObject(2, recipient);
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).as("control row locked").isTrue();
        }
      }

      // When: ON CONFLICT DO NOTHING meets the locked row
      snapshot =
          assertTimeoutPreemptively(
              Duration.ofSeconds(2),
              () -> fanouts.create(project, nextEvent, List.of(recipient), BODY, POLICY));
      holder.commit();
    }

    // Then
    assertThat(snapshot.recipientCount()).isEqualTo(1);
    assertThat(controlRows()).containsExactly(recipient);
  }

  // ==================== DESTINATION LENGTH TESTS ====================

  @ParameterizedTest(name = "{0} bytes")
  @ValueSource(ints = {2000, 2001, 2048})
  void
      givenSubscriberWithUrlUpToTheEndpointLimit_whenCreateSubscribed_thenEverySubscriberGetsADelivery(
          int urlBytes) {
    // Given: two endpoints subscribe to the event type; one has a URL of up to the 2,048 bytes an
    // endpoint admits. Before V15 a 2,001-byte URL failed ck_delivery_destination and the single
    // fan-out statement created no delivery for any subscriber (the notification was dead-lettered)
    List<UUID> subscribers = endpoints(2);
    String prefix = "https://8.8.8.8/";
    String longUrl = prefix + "a".repeat(urlBytes - prefix.length());
    jdbc.update(
        "UPDATE endpoints SET url=? WHERE project_id=? AND id=?",
        longUrl,
        project,
        subscribers.get(1));
    subscribers.forEach(subscriber -> subscribe(subscriber, "test.created"));

    // When
    FanoutSnapshot snapshot =
        fanouts.createSubscribed(project, event, "test.created", BODY, POLICY);

    // Then: both subscribers have a delivery and cycle 0, each to its own URL
    assertThat(snapshot.recipientCount()).isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT destination_url FROM deliveries WHERE project_id=? AND endpoint_id=?",
                String.class,
                project,
                subscribers.get(1)))
        .isEqualTo(longUrl);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE project_id=? AND event_id=?",
                Integer.class,
                project,
                event))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_cycles WHERE project_id=? AND cycle_number=0",
                Integer.class,
                project))
        .isEqualTo(2);
  }

  // ==================== REJECTION RECORD TESTS (R5.5) ====================

  @Test
  void
      givenCallerTransactionRolledBack_whenRecordRejection_thenRecordCommittedInItsOwnTransaction() {
    // Given
    FanoutRejection rejection =
        new FanoutRejection(
            project,
            UUID.randomUUID(),
            event,
            "outbox-message-1",
            FanoutRejection.Reason.INVARIANT_FAILURE,
            IllegalStateException.class.getName(),
            42,
            true,
            "host-1");

    // When: the caller's transaction rolls back after the record was written
    UUID id =
        tx.execute(status -> {
          UUID recorded = fanouts.recordRejection(rejection);
          status.setRollbackOnly();
          return recorded;
        });

    // Then: REQUIRES_NEW committed the record independently
    assertThat(
            jdbc.queryForMap(
                """
                SELECT project_id, event_id, message_id, reason, detail, body_bytes, redelivered,
                  consumer_instance, rejected_at IS NOT NULL AS stamped
                FROM fanout_rejections WHERE id = ?
                """,
                id))
        .containsEntry("project_id", project)
        .containsEntry("event_id", event)
        .containsEntry("message_id", "outbox-message-1")
        .containsEntry("reason", "INVARIANT_FAILURE")
        .containsEntry("detail", "java.lang.IllegalStateException")
        .containsEntry("body_bytes", 42)
        .containsEntry("redelivered", true)
        .containsEntry("consumer_instance", "host-1")
        .containsEntry("stamped", true);
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @EnumSource(FanoutRejection.Reason.class)
  void givenEveryRejectionReason_whenRecordRejection_thenAcceptedByTheSchema(
      FanoutRejection.Reason reason) {
    // When
    UUID id =
        fanouts.recordRejection(
            new FanoutRejection(null, null, null, null, reason, null, 0, false, "host-1"));

    // Then: the V22 CHECK admits every reason the consumer can write
    assertThat(
            jdbc.queryForObject(
                "SELECT reason FROM fanout_rejections WHERE id = ?", String.class, id))
        .isEqualTo(reason.name());
  }

  // ==================== HELPERS ====================

  private List<UUID> endpoints(int count) {
    List<UUID> ids = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      UUID id = UUID.randomUUID();
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,signing_secret_key_version)
          VALUES (?,?,?,'synthetic-ciphertext',?,'v1')
          """,
          id,
          project,
          "https://8.8.8.8/fanout-" + id,
          new byte[12]);
      ids.add(id);
    }
    return ids;
  }

  private void subscribe(UUID endpointId, String eventType) {
    jdbc.update(
        "INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type) VALUES (?,?,?)",
        UUID.randomUUID(),
        endpointId,
        eventType);
  }

  private List<UUID> controlRows() {
    return jdbc.queryForList(
        "SELECT endpoint_id FROM endpoint_dispatch_controls WHERE project_id=?",
        UUID.class,
        project);
  }
}
