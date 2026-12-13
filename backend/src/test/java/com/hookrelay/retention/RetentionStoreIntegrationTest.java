package com.hookrelay.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.retention.RetentionFixtures.Outbox;
import com.hookrelay.retention.RetentionFixtures.SeededEvent;
import com.hookrelay.retention.RetentionStore.BatchResult;
import com.hookrelay.testsupport.concurrency.Races;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * The retention rules against real PostgreSQL (remediation step R5.2; audit M-14, M-26): what each
 * rule deletes and keeps, the blocked counters, bounded batches, two concurrent jobs and the
 * isolation of a failing rule. Each test runs on a schema of its own migrated to the latest
 * version; the job is constructed directly with a {@link SimpleMeterRegistry}.
 */
class RetentionStoreIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Duration DAY = Duration.ofDays(1);
  private static final Duration OUTBOX_AGE = Duration.ofHours(24);
  private static final Duration EVENT_RETENTION = Duration.ofDays(30);
  private static final Duration AUDIT_AGE = Duration.ofDays(90);
  private static final Duration DELETED_ROW_AGE = Duration.ofDays(30);
  private static final List<String> TERMINAL = List.of("DELIVERED", "DEAD_LETTERED", "CANCELLED");

  private RetentionFixtures fixtures;
  private RetentionStore store;
  private SimpleMeterRegistry registry;
  private RetentionJob job;
  private UUID liveEndpoint;
  private UUID apiKey;
  private ListAppender<ILoggingEvent> jobLogs;

  @BeforeEach
  void setUpRetention() {
    fixtures = new RetentionFixtures(jdbc, tx);
    store = new RetentionStore(jdbc, new DataSourceTransactionManager(source));
    registry = new SimpleMeterRegistry();
    job = new RetentionJob(store, RetentionProperties.defaults(), registry);
    liveEndpoint = fixtures.endpoint(project, "live-ciphertext", null);
    apiKey = fixtures.apiKey(project);
    jobLogs = new ListAppender<>();
    jobLogs.start();
    ((Logger) LoggerFactory.getLogger(RetentionJob.class)).addAppender(jobLogs);
  }

  @AfterEach
  void detachLogs() {
    ((Logger) LoggerFactory.getLogger(RetentionJob.class)).detachAppender(jobLogs);
    jobLogs.stop();
  }

  // ==================== OUTBOX RULE TESTS ====================

  @Test
  void givenPublishedOutboxRowOlderThanAgeWithFanoutMarker_whenPurgeOutbox_thenDeleted() {
    // Given: one row published 25 h ago and one published 2 h ago, both fanned out
    SeededEvent old =
        fixtures.event(project, liveEndpoint, hours(25), Outbox.PUBLISHED, true, List.of());
    SeededEvent recent =
        fixtures.event(project, liveEndpoint, hours(2), Outbox.PUBLISHED, true, List.of());

    // When
    BatchResult result = store.purgePublishedOutbox(OUTBOX_AGE, 500);

    // Then: only the old row is gone; events and fan-outs stay (they are the event rule's)
    assertThat(result.deleted()).containsExactly(Map.entry(RetentionTable.OUTBOX_MESSAGES, 1));
    assertThat(fixtures.exists("outbox_messages", "id", old.outbox())).isFalse();
    assertThat(fixtures.exists("outbox_messages", "id", recent.outbox())).isTrue();
    assertThat(fixtures.exists("events", "id", old.event())).isTrue();
    assertThat(fixtures.exists("event_fanouts", "event_id", old.event())).isTrue();
  }

  @Test
  void givenPublishedOutboxRowWithoutFanoutMarker_whenPurgeOutbox_thenRetainedAndBlockedCounted() {
    // Given: a row published 25 h ago whose event never fanned out
    SeededEvent unfanned =
        fixtures.event(project, liveEndpoint, hours(25), Outbox.PUBLISHED, false, List.of());

    // When
    RetentionRun run = job.runOnce();

    // Then: kept and counted; reconciliation still finds the published event without a fan-out
    assertThat(fixtures.exists("outbox_messages", "id", unfanned.outbox())).isTrue();
    assertThat(run.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isZero();
    assertThat(run.blockedBy(BlockedReason.MISSING_FANOUT)).isEqualTo(1);
    assertThat(blockedCounter("missing_fanout")).isEqualTo(1.0);
    assertThat(new FanoutStore(jdbc, tx).findPublishedWithoutSnapshot(project, 10))
        .containsExactly(unfanned.event());
  }

  @Test
  void givenPendingAndInFlightOutboxRows_whenPurgeOutbox_thenNeverDeleted() {
    // Given: 40-day-old events whose outbox rows are still PENDING and IN_FLIGHT (even with a
    // fan-out row), and a published, fanned-out control
    SeededEvent pending =
        fixtures.event(project, liveEndpoint, days(40), Outbox.PENDING, true, List.of());
    SeededEvent inFlight =
        fixtures.event(project, liveEndpoint, days(40), Outbox.IN_FLIGHT, true, List.of());
    SeededEvent published =
        fixtures.event(project, liveEndpoint, days(40), Outbox.PUBLISHED, true, List.of());

    // When: every rule runs
    RetentionRun run = job.runOnce();

    // Then: unpublished rows and their events are untouched; the control is fully purged
    assertThat(
            jdbc.queryForList(
                "SELECT status FROM outbox_messages WHERE id IN (?, ?) ORDER BY status",
                String.class,
                pending.outbox(),
                inFlight.outbox()))
        .containsExactly("IN_FLIGHT", "PENDING");
    assertThat(fixtures.exists("events", "id", pending.event())).isTrue();
    assertThat(fixtures.exists("events", "id", inFlight.event())).isTrue();
    assertThat(fixtures.exists("outbox_messages", "id", published.outbox())).isFalse();
    assertThat(fixtures.exists("events", "id", published.event())).isFalse();
    assertThat(run.blockedBy(BlockedReason.UNPUBLISHED_OUTBOX)).isEqualTo(2);
    assertThat(run.failedRules()).isEmpty();
  }

  // ==================== EVENT RULE TESTS ====================

  @Test
  void
      givenEventPastRetentionWithTerminalDeliveries_whenPurgeEvents_thenAttemptsCyclesDeliveriesFanoutOutboxAndEventDeleted() {
    // Given: a 31-day-old event with three terminal deliveries (cycle 0 and one attempt each) and
    // a replay-audit row older than the audit age on one of them; a 29-day-old event of the same
    // project and a 31-day-old event of another project with an active delivery
    SeededEvent doomed =
        fixtures.event(project, liveEndpoint, days(31), Outbox.PUBLISHED, true, TERMINAL);
    UUID oldAudit =
        fixtures.replayAudit(project, doomed.deliveries().getFirst(), apiKey, days(100));
    SeededEvent young =
        fixtures.event(project, liveEndpoint, days(29), Outbox.PUBLISHED, true, TERMINAL);
    UUID otherProject = fixtures.project(organizationId);
    UUID otherEndpoint = fixtures.endpoint(otherProject, "other-ciphertext", null);
    SeededEvent otherTenant =
        fixtures.event(
            otherProject, otherEndpoint, days(31), Outbox.PUBLISHED, true, List.of("PENDING"));

    // When
    BatchResult result = store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500);

    // Then: every dependent row of the doomed event is deleted, each table counted
    assertThat(result.selected()).isEqualTo(1);
    assertThat(result.deleted())
        .containsOnly(
            Map.entry(RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS, 1),
            Map.entry(RetentionTable.DELIVERY_ATTEMPTS, 3),
            Map.entry(RetentionTable.DELIVERY_CYCLES, 4),
            Map.entry(RetentionTable.DELIVERIES, 3),
            Map.entry(RetentionTable.EVENT_FANOUTS, 1),
            Map.entry(RetentionTable.OUTBOX_MESSAGES, 1),
            Map.entry(RetentionTable.EVENTS, 1));
    assertThat(fixtures.exists("events", "id", doomed.event())).isFalse();
    assertThat(fixtures.exists("outbox_messages", "aggregate_id", doomed.event())).isFalse();
    assertThat(fixtures.exists("event_fanouts", "event_id", doomed.event())).isFalse();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", oldAudit)).isFalse();
    for (UUID delivery : doomed.deliveries()) {
      assertThat(fixtures.exists("deliveries", "id", delivery)).isFalse();
      assertThat(fixtures.exists("delivery_cycles", "delivery_id", delivery)).isFalse();
      assertThat(fixtures.exists("delivery_attempts", "delivery_id", delivery)).isFalse();
    }
    // Then: the younger event and the other tenant's blocked event are untouched
    assertIntact(young);
    assertIntact(otherTenant);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "RETRY_SCHEDULED", "IN_PROGRESS"})
  void
      givenEventPastRetentionWithActiveDelivery_whenPurgeEvents_thenRetainedAndBlockedActiveDeliveries(
          String activeStatus) {
    // Given: a 31-day-old, fanned-out event with one terminal and one active delivery
    SeededEvent active =
        fixtures.event(
            project,
            liveEndpoint,
            days(31),
            Outbox.PUBLISHED,
            true,
            List.of("DELIVERED", activeStatus));

    // When
    RetentionRun run = job.runOnce();

    // Then: the event, its deliveries and its fan-out are kept and the reason is counted
    assertThat(fixtures.exists("events", "id", active.event())).isTrue();
    assertThat(fixtures.exists("event_fanouts", "event_id", active.event())).isTrue();
    for (UUID delivery : active.deliveries()) {
      assertThat(fixtures.exists("deliveries", "id", delivery)).isTrue();
      assertThat(fixtures.exists("delivery_attempts", "delivery_id", delivery)).isTrue();
    }
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isZero();
    assertThat(run.blockedBy(BlockedReason.ACTIVE_DELIVERIES)).isEqualTo(1);
    assertThat(blockedCounter("active_deliveries")).isEqualTo(1.0);
  }

  @Test
  void
      givenEventPastRetentionWithUnpublishedOutboxRow_whenPurgeEvents_thenRetainedAndBlockedUnpublishedOutbox() {
    // Given: a 31-day-old event whose outbox row was never published (the broker was down)
    SeededEvent unpublished =
        fixtures.event(project, liveEndpoint, days(31), Outbox.PENDING, false, List.of());

    // When
    RetentionRun run = job.runOnce();

    // Then
    assertThat(fixtures.exists("events", "id", unpublished.event())).isTrue();
    assertThat(fixtures.exists("outbox_messages", "id", unpublished.outbox())).isTrue();
    assertThat(run.blockedBy(BlockedReason.UNPUBLISHED_OUTBOX)).isEqualTo(1);
    assertThat(run.blockedBy(BlockedReason.MISSING_FANOUT)).isZero();
    assertThat(blockedCounter("unpublished_outbox")).isEqualTo(1.0);
  }

  @Test
  void givenDeliveryWithYoungReplayAudit_whenPurgeEvents_thenRetained() {
    // Given: a 31-day-old event with only terminal deliveries, one replayed 10 days ago
    SeededEvent replayed =
        fixtures.event(
            project,
            liveEndpoint,
            days(31),
            Outbox.PUBLISHED,
            true,
            List.of("DEAD_LETTERED", "DELIVERED"));
    UUID audit = fixtures.replayAudit(project, replayed.deliveries().getFirst(), apiKey, days(10));

    // When
    RetentionRun first = job.runOnce();

    // Then: event, deliveries and audit row are kept (the audit foreign key cascades)
    assertThat(fixtures.exists("events", "id", replayed.event())).isTrue();
    assertThat(fixtures.exists("deliveries", "id", replayed.deliveries().getFirst())).isTrue();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", audit)).isTrue();
    assertThat(first.blockedBy(BlockedReason.YOUNG_REPLAY_AUDIT)).isEqualTo(1);
    assertThat(blockedCounter("young_replay_audit")).isEqualTo(1.0);

    // When: the audit row has passed the audit age
    jdbc.update(
        "UPDATE delivery_replay_audit_events SET created_at = ? WHERE id = ? AND project_id = ?",
        fixtures.ago(days(91)),
        audit,
        project);
    RetentionRun second = job.runOnce();

    // Then: the event is purged with its deliveries and the audit row
    assertThat(fixtures.exists("events", "id", replayed.event())).isFalse();
    assertThat(fixtures.exists("deliveries", "id", replayed.deliveries().getFirst())).isFalse();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", audit)).isFalse();
    assertThat(second.deletedFrom(RetentionTable.EVENTS)).isEqualTo(1);
    assertThat(second.deletedFrom(RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS)).isEqualTo(1);
    assertThat(second.blockedBy(BlockedReason.YOUNG_REPLAY_AUDIT)).isZero();
  }

  @Test
  void
      givenReplayCommittedAfterSelectionAndBeforeDeliveryLock_whenPurgeEvents_thenEventAndYoungAuditKept()
          throws Exception {
    // Given: a 31-day-old event with only terminal deliveries and no replay audit, so the
    // candidate query selects it; a second session (the replay) holds one delivery FOR UPDATE
    SeededEvent replayed =
        fixtures.event(
            project,
            liveEndpoint,
            days(31),
            Outbox.PUBLISHED,
            true,
            List.of("DEAD_LETTERED", "DELIVERED"));
    UUID delivery = replayed.deliveries().getFirst();
    UUID audit = UUID.randomUUID();
    BatchResult result;
    try (Connection replay = source.getConnection();
        ExecutorService purge = Executors.newSingleThreadExecutor()) {
      replay.setAutoCommit(false);
      try (PreparedStatement lock =
          replay.prepareStatement(
              "SELECT id FROM deliveries WHERE project_id = ? AND id = ? FOR UPDATE")) {
        lock.setObject(1, project);
        lock.setObject(2, delivery);
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).isTrue();
        }
      }
      Future<BatchResult> batch =
          purge.submit(() -> store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500));
      // The purge has selected the event and now waits for the delivery lock (2 s lock timeout)
      await()
          .atMost(Duration.ofSeconds(2))
          .pollInterval(Duration.ofMillis(20))
          .until(() ->
              jdbc.queryForObject(
                      """
                      SELECT count(*) FROM pg_stat_activity
                      WHERE datname = current_database() AND wait_event_type = 'Lock'
                        AND query LIKE '%FOR UPDATE OF d%'
                      """,
                      Integer.class)
                  == 1);

      // When: the replay commits its cycle and audit row, its delivery terminal again (as after
      // horizon expiry), between the purge's selection and its delivery lock
      try (PreparedStatement cycle =
              replay.prepareStatement(
                  """
                  INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,
                    deadline,policy_version,max_attempts,terminal_status,terminal_at,replay_key,
                    replay_fingerprint,actor_api_key_id,reason)
                  VALUES (?,?,1,now(),now() + interval '1 hour','v2',8,'DEAD_LETTERED',now(),'late-replay',?,?,
                    'manual-replay')
                  """);
          PreparedStatement auditRow =
              replay.prepareStatement(
                  """
                  INSERT INTO delivery_replay_audit_events(id,project_id,delivery_id,
                    previous_cycle_number,new_cycle_number,actor_api_key_id,replay_fingerprint,
                    action,created_at)
                  VALUES (?,?,?,0,1,?,?,'REPLAYED',now())
                  """)) {
        cycle.setObject(1, project);
        cycle.setObject(2, delivery);
        cycle.setString(3, "c".repeat(64));
        cycle.setObject(4, apiKey);
        cycle.executeUpdate();
        auditRow.setObject(1, audit);
        auditRow.setObject(2, project);
        auditRow.setObject(3, delivery);
        auditRow.setObject(4, apiKey);
        auditRow.setString(5, "c".repeat(64));
        auditRow.executeUpdate();
      }
      replay.commit();
      result = batch.get(10, TimeUnit.SECONDS);
    }

    // Then: the re-check under the lock sees the young audit row and keeps event and audit
    assertThat(result.selected()).isEqualTo(1);
    assertThat(result.raceBlocked()).isEqualTo(1);
    assertThat(result.deleted()).isEmpty();
    assertIntact(replayed);
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", audit)).isTrue();
  }

  @Test
  void givenFractionalAuditAge_whenPurgeReplayAudits_thenAuditYoungerThanTheAgeKept() {
    // Given: an audit-age of 1.5 s and a replay-audit row 1.1 s old (whole seconds would cut at 1
    // s)
    SeededEvent event =
        fixtures.event(
            project, liveEndpoint, days(1), Outbox.PUBLISHED, true, List.of("DEAD_LETTERED"));
    UUID audit =
        fixtures.replayAudit(
            project, event.deliveries().getFirst(), apiKey, Duration.ofMillis(1100));

    // When
    BatchResult result = store.purgeReplayAuditEvents(Duration.ofMillis(1500), 500);

    // Then: the row is not deleted before its configured age
    assertThat(result.selected()).isZero();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", audit)).isTrue();
  }

  @Test
  void givenDeliveryBudgetTruncatesAShortSelection_whenRunOnce_thenRuleContinuesWithinTheRun() {
    // Given: batches of 10 rows and five eligible events of three terminal deliveries each, so a
    // batch selects all five (fewer than its limit of 10) but its delivery budget admits only three
    for (int index = 0; index < 5; index++) {
      fixtures.event(
          project,
          liveEndpoint,
          days(31),
          Outbox.PUBLISHED,
          true,
          List.of("DELIVERED", "DEAD_LETTERED", "CANCELLED"));
    }
    RetentionJob bounded = new RetentionJob(store, properties(10, 5), registry);

    // When
    RetentionRun run = bounded.runOnce();

    // Then: the truncated batch did not end the rule; one run purged all five events
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isEqualTo(5);
    assertThat(run.batches()).containsEntry(RetentionRule.EVENTS, 2);
    assertThat(oldEventCount()).isZero();
  }

  // ==================== SOFT-DELETE RULE TESTS ====================

  @Test
  void givenSoftDeletedSubscriptionPastAge_whenPurgeSubscriptions_thenHardDeleted() {
    // Given: one subscription soft-deleted 31 days ago, one 5 days ago, one active
    UUID expired = fixtures.subscription(liveEndpoint, "retention.expired", days(31));
    UUID recent = fixtures.subscription(liveEndpoint, "retention.recent", days(5));
    UUID active = fixtures.subscription(liveEndpoint, "retention.active", null);

    // When
    BatchResult result = store.purgeDeletedSubscriptions(DELETED_ROW_AGE, 500);

    // Then
    assertThat(result.deleted())
        .containsExactly(Map.entry(RetentionTable.ENDPOINT_SUBSCRIPTIONS, 1));
    assertThat(fixtures.exists("endpoint_subscriptions", "id", expired)).isFalse();
    assertThat(fixtures.exists("endpoint_subscriptions", "id", recent)).isTrue();
    assertThat(fixtures.exists("endpoint_subscriptions", "id", active)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"delivery", "audit"})
  void givenSoftDeletedEndpointWithDeliveriesOrAuditRows_whenPurgeEndpoints_thenRetained(
      String reference) {
    // Given: an endpoint deleted 31 days ago that a delivery or a security audit row references
    UUID deleted = fixtures.endpoint(project, "referenced-ciphertext", days(31));
    if (reference.equals("delivery")) {
      fixtures.event(project, deleted, DAY, Outbox.PUBLISHED, true, List.of("CANCELLED"));
    } else {
      fixtures.endpointAudit(project, deleted, days(10));
    }

    // When
    BatchResult result = store.purgeDeletedEndpoints(DELETED_ROW_AGE, 500);

    // Then
    assertThat(result.selected()).isZero();
    assertThat(fixtures.exists("endpoints", "id", deleted)).isTrue();
    assertThat(fixtures.exists("endpoint_dispatch_controls", "endpoint_id", deleted)).isTrue();
  }

  @Test
  void givenSoftDeletedEndpointWithoutReferences_whenPurgeEndpoints_thenRowAndCiphertextGone() {
    // Given: an unreferenced endpoint deleted 31 days ago with an active and a soft-deleted
    // subscription, one deleted 10 days ago, and the live endpoint
    UUID expired = fixtures.endpoint(project, "expired-ciphertext", days(31));
    fixtures.subscription(expired, "retention.left-active", null);
    fixtures.subscription(expired, "retention.left-deleted", days(2));
    UUID recent = fixtures.endpoint(project, "recent-ciphertext", days(10));

    // When
    BatchResult result = store.purgeDeletedEndpoints(DELETED_ROW_AGE, 500);

    // Then: the row with its signing-secret ciphertext, subscriptions and control row are gone
    assertThat(result.deleted())
        .containsOnly(
            Map.entry(RetentionTable.ENDPOINT_SUBSCRIPTIONS, 2),
            Map.entry(RetentionTable.ENDPOINT_DISPATCH_CONTROLS, 1),
            Map.entry(RetentionTable.ENDPOINTS, 1));
    assertThat(fixtures.exists("endpoints", "id", expired)).isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoints WHERE signing_secret_ciphertext = ?",
                Integer.class,
                "expired-ciphertext"))
        .isZero();
    assertThat(fixtures.exists("endpoint_subscriptions", "endpoint_id", expired)).isFalse();
    assertThat(fixtures.exists("endpoint_dispatch_controls", "endpoint_id", expired)).isFalse();
    assertThat(fixtures.exists("endpoints", "id", recent)).isTrue();
    assertThat(fixtures.exists("endpoints", "id", liveEndpoint)).isTrue();
  }

  @Test
  void givenAuditRowsPastAuditAge_whenRunOnce_thenOnlyOldAuditRowsDeleted() {
    // Given: endpoint and replay audit rows 91 and 10 days old, on retained data
    UUID oldEndpointAudit = fixtures.endpointAudit(project, liveEndpoint, days(91));
    UUID recentEndpointAudit = fixtures.endpointAudit(project, liveEndpoint, days(10));
    SeededEvent recentEvent =
        fixtures.event(project, liveEndpoint, days(2), Outbox.PUBLISHED, true, TERMINAL);
    UUID oldReplayAudit =
        fixtures.replayAudit(project, recentEvent.deliveries().get(0), apiKey, days(91));
    UUID recentReplayAudit =
        fixtures.replayAudit(project, recentEvent.deliveries().get(1), apiKey, days(10));

    // When
    RetentionRun run = job.runOnce();

    // Then
    assertThat(fixtures.exists("endpoint_audit_events", "id", oldEndpointAudit)).isFalse();
    assertThat(fixtures.exists("endpoint_audit_events", "id", recentEndpointAudit)).isTrue();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", oldReplayAudit)).isFalse();
    assertThat(fixtures.exists("delivery_replay_audit_events", "id", recentReplayAudit)).isTrue();
    assertThat(run.deletedFrom(RetentionTable.ENDPOINT_AUDIT_EVENTS)).isEqualTo(1);
    assertThat(run.deletedFrom(RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS)).isEqualTo(1);
    assertThat(fixtures.exists("deliveries", "id", recentEvent.deliveries().get(0))).isTrue();
  }

  // ==================== FAN-OUT REJECTION RULE TESTS (R7, R5.5) ====================

  @Test
  void givenFanoutRejectionOlderThanAge_whenPurge_thenDeleted() {
    // Given: rejection records 31 and 10 days old, one of them for the project
    UUID old = rejection(project, days(31));
    UUID anonymousOld = rejection(null, days(45));
    UUID recent = rejection(project, days(10));

    // When
    RetentionRun run = job.runOnce();

    // Then: rule R7 deletes the records past the 30-day default and keeps the younger one
    assertThat(fixtures.exists("fanout_rejections", "id", old)).isFalse();
    assertThat(fixtures.exists("fanout_rejections", "id", anonymousOld)).isFalse();
    assertThat(fixtures.exists("fanout_rejections", "id", recent)).isTrue();
    assertThat(run.deletedFrom(RetentionTable.FANOUT_REJECTIONS)).isEqualTo(2);
    assertThat(run.batches()).containsEntry(RetentionRule.FANOUT_REJECTIONS, 1);
    assertThat(
            registry
                .get(RetentionJob.DELETED_METRIC)
                .tag("table", "fanout_rejections")
                .counter()
                .count())
        .isEqualTo(2.0);
  }

  @Test
  void givenFanoutRejectionsPastAge_whenPurgeInBatches_thenAtMostBatchRowsPerStatement() {
    // Given: five old records
    for (int index = 0; index < 5; index++) {
      rejection(project, days(40));
    }

    // When
    BatchResult first = store.purgeFanoutRejections(Duration.ofDays(30), 2);
    BatchResult rest = store.purgeFanoutRejections(Duration.ofDays(30), 10);

    // Then
    assertThat(first.selected()).isEqualTo(2);
    assertThat(rest.selected()).isEqualTo(3);
    assertThat(fixtures.count("fanout_rejections")).isZero();
  }

  // ==================== ORGANIZATION AUDIT RULE TESTS (R8, STEP A.3) ====================

  @Test
  void givenAuditOlderThanAge_whenRetentionRuns_thenDeletedInBatches() {
    // Given: five organization audit rows 401 days old and one 399 days old (age 400 days)
    for (int index = 0; index < 5; index++) {
      organizationAudit(days(401));
    }
    UUID young = organizationAudit(days(399));
    RetentionJob batched = new RetentionJob(store, properties(2, 100), registry);

    // When
    RetentionRun run = batched.runOnce();

    // Then: three batches of at most two rows, each past the append-only trigger through the
    // purge setting of its own transaction; the younger row is kept
    assertThat(run.failedRules()).isEmpty();
    assertThat(run.deletedFrom(RetentionTable.ORGANIZATION_AUDIT_EVENTS)).isEqualTo(5);
    assertThat(run.batches()).containsEntry(RetentionRule.ORGANIZATION_AUDIT, 3);
    assertThat(fixtures.exists("organization_audit_events", "id", young)).isTrue();
    assertThat(fixtures.count("organization_audit_events")).isEqualTo(1);
    assertThat(
            registry
                .get(RetentionJob.DELETED_METRIC)
                .tag("table", "organization_audit_events")
                .counter()
                .count())
        .isEqualTo(5.0);
  }

  @Test
  void givenAuditYoungerThanAge_whenRetentionRuns_thenKept() {
    // Given: rows of 10 and 399 days, both younger than the 400-day default
    UUID recent = organizationAudit(days(10));
    UUID almost = organizationAudit(days(399));

    // When
    RetentionRun run = job.runOnce();

    // Then
    assertThat(run.deletedFrom(RetentionTable.ORGANIZATION_AUDIT_EVENTS)).isZero();
    assertThat(run.batches()).containsEntry(RetentionRule.ORGANIZATION_AUDIT, 1);
    assertThat(fixtures.exists("organization_audit_events", "id", recent)).isTrue();
    assertThat(fixtures.exists("organization_audit_events", "id", almost)).isTrue();
  }

  @Test
  void givenPurgeBatchCommitted_whenAnotherStatementDeletes_thenAppendOnlyTriggerRefusesIt() {
    // Given: a purge batch ran (and set hookrelay.audit_purge for its own transaction only)
    organizationAudit(days(500));
    UUID kept = organizationAudit(days(1));
    assertThat(store.purgeOrganizationAuditEvents(Duration.ofDays(400), 10).selected())
        .isEqualTo(1);

    // When / Then: an ordinary delete outside the purge is still refused
    assertThatThrownBy(
            () -> jdbc.update("DELETE FROM organization_audit_events WHERE id = ?", kept))
        .rootCause()
        .hasMessageContaining("organization_audit_events is append-only");
    assertThat(fixtures.exists("organization_audit_events", "id", kept)).isTrue();
  }

  // ==================== CLOSED INVITATION RULE TESTS (R9, STEP A.4) ====================

  @Test
  void givenClosedInvitationOlderThan30Days_whenRetentionRuns_thenDeleted() {
    // Given: invitations accepted, revoked and expired 31 days ago, the same 29 days ago, one
    // accepted 10 days ago although it expired 5 days ago, and a pending one
    UUID user = consoleUser();
    UUID acceptedOld = invitation(days(40), days(33), Closed.ACCEPTED, days(31), user);
    UUID revokedOld = invitation(days(40), days(33), Closed.REVOKED, days(31), user);
    UUID expiredOld = invitation(days(38), days(31), Closed.OPEN, null, user);
    UUID acceptedYoung = invitation(days(35), days(28), Closed.ACCEPTED, days(29), user);
    UUID revokedYoung = invitation(days(35), days(28), Closed.REVOKED, days(29), user);
    UUID expiredYoung = invitation(days(36), days(29), Closed.OPEN, null, user);
    UUID acceptedLately = invitation(days(12), days(5), Closed.ACCEPTED, days(10), user);
    UUID pending = invitation(days(1), days(-6), Closed.OPEN, null, user);

    // When
    RetentionRun run = job.runOnce();

    // Then: rule R9 deletes what closed more than 30 days ago, by acceptance, revocation or
    // expiry in that order, and keeps the rest
    assertThat(run.failedRules()).isEmpty();
    assertThat(run.deletedFrom(RetentionTable.ORGANIZATION_INVITATIONS)).isEqualTo(3);
    assertThat(run.batches()).containsEntry(RetentionRule.CLOSED_INVITATIONS, 1);
    for (UUID gone : List.of(acceptedOld, revokedOld, expiredOld)) {
      assertThat(fixtures.exists("organization_invitations", "id", gone)).isFalse();
    }
    for (UUID kept : List.of(acceptedYoung, revokedYoung, expiredYoung, acceptedLately, pending)) {
      assertThat(fixtures.exists("organization_invitations", "id", kept)).isTrue();
    }
    assertThat(
            registry
                .get(RetentionJob.DELETED_METRIC)
                .tag("table", "organization_invitations")
                .counter()
                .count())
        .isEqualTo(3.0);
  }

  @Test
  void givenClosedInvitationsPastAge_whenPurgeInBatches_thenAtMostBatchRowsPerStatement() {
    // Given: five invitations revoked 40 days ago
    UUID user = consoleUser();
    for (int index = 0; index < 5; index++) {
      invitation(days(45), days(38), Closed.REVOKED, days(40), user);
    }

    // When
    BatchResult first = store.purgeClosedInvitations(RetentionStore.CLOSED_INVITATION_AGE, 2);
    BatchResult rest = store.purgeClosedInvitations(RetentionStore.CLOSED_INVITATION_AGE, 10);

    // Then
    assertThat(first.selected()).isEqualTo(2);
    assertThat(rest.selected()).isEqualTo(3);
    assertThat(fixtures.count("organization_invitations")).isZero();
  }

  // ==================== EMAIL MESSAGE RULE TESTS (R11, docs/EMAIL_PLAN.md Section 14.1) ====

  @Test
  void givenTerminalEmailOlderThanThirtyDays_whenRetentionRuns_thenDeleted() {
    // Given: terminal rows 33, 31 and 29 days past their terminal transition, and a message that
    // is still waiting or sending although it was created 90 days ago; a SENT row 31 days old still
    // counts towards the budget's rolling 31-day window
    UUID sentOld = emailRow("SENT", days(33));
    UUID failedOld = emailRow("FAILED", days(31));
    UUID cancelledOld = emailRow("CANCELLED", days(31));
    UUID sentCounted = emailRow("SENT", days(31));
    UUID sentYoung = emailRow("SENT", days(29));
    UUID failedYoung = emailRow("FAILED", days(29));
    UUID pending = emailRow("PENDING", null);
    UUID retryScheduled = emailRow("RETRY_SCHEDULED", null);
    UUID sending = emailRow("SENDING", null);

    // When
    RetentionRun run = job.runOnce();

    // Then: rule R11 deletes only terminal rows past the age
    assertThat(run.failedRules()).isEmpty();
    assertThat(run.deletedFrom(RetentionTable.EMAIL_MESSAGES)).isEqualTo(3);
    assertThat(run.batches()).containsEntry(RetentionRule.EMAIL_MESSAGES, 1);
    for (UUID gone : List.of(sentOld, failedOld, cancelledOld)) {
      assertThat(fixtures.exists("email_messages", "id", gone)).isFalse();
    }
    for (UUID kept :
        List.of(sentCounted, sentYoung, failedYoung, pending, retryScheduled, sending)) {
      assertThat(fixtures.exists("email_messages", "id", kept)).isTrue();
    }
    assertThat(
            registry
                .get(RetentionJob.DELETED_METRIC)
                .tag("table", "email_messages")
                .counter()
                .count())
        .isEqualTo(3.0);
  }

  @Test
  void givenTerminalEmailAroundTheAge_whenPurged_thenOnlyThoseStrictlyOlderGo() {
    // Given: ages one hour either side of a 30-day cut-off, and one a minute inside it
    UUID before = emailRow("FAILED", days(30).plusHours(1));
    UUID inside = emailRow("CANCELLED", days(30).minusMinutes(1));
    UUID after = emailRow("FAILED", days(30).minusHours(1));

    // When
    BatchResult result = store.purgeEmailMessages(Duration.ofDays(30), 500);

    // Then
    assertThat(result.deleted()).containsExactly(Map.entry(RetentionTable.EMAIL_MESSAGES, 1));
    assertThat(fixtures.exists("email_messages", "id", before)).isFalse();
    assertThat(fixtures.exists("email_messages", "id", inside)).isTrue();
    assertThat(fixtures.exists("email_messages", "id", after)).isTrue();
  }

  @Test
  void givenSentEmailAroundTheBudgetFloor_whenPurged_thenKeptUntilOlderThanThirtyTwoDays() {
    // Given: SENT rows an hour either side of the 32-day floor, all past a 30-day age (D-E45)
    UUID older = emailRow("SENT", RetentionStore.SENT_EMAIL_MIN_AGE.plusHours(1));
    UUID younger = emailRow("SENT", RetentionStore.SENT_EMAIL_MIN_AGE.minusHours(1));

    // When
    BatchResult result = store.purgeEmailMessages(Duration.ofDays(30), 500);

    // Then: the floor, not the age, keeps the younger one
    assertThat(result.deleted()).containsExactly(Map.entry(RetentionTable.EMAIL_MESSAGES, 1));
    assertThat(fixtures.exists("email_messages", "id", older)).isFalse();
    assertThat(fixtures.exists("email_messages", "id", younger)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"FAILED", "CANCELLED"})
  void givenPossiblyDeliveredEmailAroundTheBudgetFloor_whenPurged_thenKeptLikeASentOne(
      String state) {
    // Given: rows the budget counts (an attempt's outcome was unknown) an hour either side of the
    // 32-day floor, and one whose answers were all definitive inside the floor
    UUID older = emailRow(state, RetentionStore.SENT_EMAIL_MIN_AGE.plusHours(1), 1, true);
    UUID younger = emailRow(state, RetentionStore.SENT_EMAIL_MIN_AGE.minusHours(1), 1, true);
    UUID known = emailRow(state, RetentionStore.SENT_EMAIL_MIN_AGE.minusHours(1), 40, false);

    // When
    store.purgeEmailMessages(Duration.ofDays(30), 500);

    // Then: the floor keeps the counted younger row; the known one goes at the 30-day age
    assertThat(fixtures.exists("email_messages", "id", older)).isFalse();
    assertThat(fixtures.exists("email_messages", "id", younger)).isTrue();
    assertThat(fixtures.exists("email_messages", "id", known)).isFalse();
  }

  @Test
  void givenAgeAboveTheBudgetFloor_whenPurged_thenTheAgeGovernsSentRows() {
    // Given: SENT rows on either side of a 40-day age
    UUID older = emailRow("SENT", days(41));
    UUID younger = emailRow("SENT", days(39));

    // When
    store.purgeEmailMessages(Duration.ofDays(40), 500);

    // Then
    assertThat(fixtures.exists("email_messages", "id", older)).isFalse();
    assertThat(fixtures.exists("email_messages", "id", younger)).isTrue();
  }

  @Test
  void givenBudgetWindow_whenComparedWithTheRetentionFloor_thenTheFloorIsLonger() {
    // Given / When / Then: retention never deletes a SENT row the budget still counts (D-E45)
    assertThat(RetentionStore.SENT_EMAIL_MIN_AGE)
        .isGreaterThan(EmailMessageRepository.MONTHLY_WINDOW);
  }

  @Test
  void givenTerminalEmailsPastAge_whenPurgeInBatches_thenAtMostBatchRowsPerStatement() {
    // Given: five cancelled messages 40 days past their terminal transition
    for (int index = 0; index < 5; index++) {
      emailRow("CANCELLED", days(40));
    }

    // When
    BatchResult first = store.purgeEmailMessages(Duration.ofDays(30), 2);
    BatchResult rest = store.purgeEmailMessages(Duration.ofDays(30), 10);

    // Then
    assertThat(first.selected()).isEqualTo(2);
    assertThat(rest.selected()).isEqualTo(3);
    assertThat(fixtures.count("email_messages")).isZero();
  }

  // ==================== EXPIRED CONSOLE LIMIT RULE TESTS (R10, STEP A.8) ====================

  @Test
  void givenConsoleLimitWindowsEndedMoreThanADayAgo_whenRetentionRuns_thenOnlyThoseDeleted() {
    // Given: request and action windows that ended 25 hours ago, 23 hours ago and one still open
    UUID oldUser = consoleUser();
    UUID recentUser = consoleUser();
    UUID openUser = consoleUser();
    requestWindow(oldUser, Duration.ofHours(25));
    requestWindow(recentUser, Duration.ofHours(23));
    requestWindow(openUser, Duration.ofMinutes(-1));
    UUID oldSubject = UUID.randomUUID();
    UUID recentSubject = UUID.randomUUID();
    UUID openSubject = UUID.randomUUID();
    actionWindow("organization-create", oldSubject, Duration.ofHours(25));
    actionWindow("invitation-accept", oldSubject, Duration.ofDays(3));
    actionWindow("organization-create", recentSubject, Duration.ofHours(23));
    actionWindow("account-delete", openSubject, Duration.ofHours(-20));

    // When
    RetentionRun run = job.runOnce();

    // Then: rule R10 deletes the windows that ended more than a day ago and keeps the rest
    assertThat(run.failedRules()).isEmpty();
    assertThat(run.batches()).containsEntry(RetentionRule.EXPIRED_CONSOLE_LIMITS, 1);
    assertThat(run.deletedFrom(RetentionTable.CONSOLE_REQUEST_LIMITS)).isEqualTo(1);
    assertThat(run.deletedFrom(RetentionTable.CONSOLE_ACTION_LIMITS)).isEqualTo(2);
    assertThat(fixtures.exists("console_request_limits", "user_id", oldUser)).isFalse();
    assertThat(fixtures.exists("console_request_limits", "user_id", recentUser)).isTrue();
    assertThat(fixtures.exists("console_request_limits", "user_id", openUser)).isTrue();
    assertThat(fixtures.exists("console_action_limits", "subject_id", oldSubject)).isFalse();
    assertThat(fixtures.exists("console_action_limits", "subject_id", recentSubject)).isTrue();
    assertThat(fixtures.exists("console_action_limits", "subject_id", openSubject)).isTrue();
    assertThat(
            registry
                .get(RetentionJob.DELETED_METRIC)
                .tag("table", "console_action_limits")
                .counter()
                .count())
        .isEqualTo(2.0);
  }

  @Test
  void givenExpiredConsoleLimits_whenPurgeInBatches_thenAtMostBatchRowsPerTablePerStatement() {
    // Given: three request windows and four action windows that ended two days ago
    for (int index = 0; index < 3; index++) {
      requestWindow(consoleUser(), Duration.ofDays(2));
    }
    for (int index = 0; index < 4; index++) {
      actionWindow("api-key-create", UUID.randomUUID(), Duration.ofDays(2));
    }

    // When
    BatchResult first =
        store.purgeExpiredConsoleLimits(RetentionStore.EXPIRED_CONSOLE_LIMIT_AGE, 2);
    BatchResult rest =
        store.purgeExpiredConsoleLimits(RetentionStore.EXPIRED_CONSOLE_LIMIT_AGE, 10);

    // Then: a full first batch (the job continues), then the rest
    assertThat(first.selected()).isEqualTo(2);
    assertThat(first.deleted())
        .containsEntry(RetentionTable.CONSOLE_REQUEST_LIMITS, 2)
        .containsEntry(RetentionTable.CONSOLE_ACTION_LIMITS, 2);
    assertThat(rest.selected()).isEqualTo(2);
    assertThat(rest.deleted())
        .containsEntry(RetentionTable.CONSOLE_REQUEST_LIMITS, 1)
        .containsEntry(RetentionTable.CONSOLE_ACTION_LIMITS, 2);
    assertThat(fixtures.count("console_request_limits")).isZero();
    assertThat(fixtures.count("console_action_limits")).isZero();
  }

  // ==================== BOUNDED WORK TESTS ====================

  @Test
  void givenThousandsOfEligibleRows_whenRunOnce_thenBatchesBoundedAndStopsAtMaxBatchesPerRun() {
    // Given: 2,500 fanned-out rows published two days ago and 300 bare events 31 days old;
    // batches of 100 rows, at most 5 batches per rule and run
    seedPublishedFannedOut(2500);
    seedBareOldEvents(300);
    RetentionJob bounded = new RetentionJob(store, properties(100, 5), registry);

    // When
    RetentionRun first = bounded.runOnce();

    // Then: each rule stopped after 5 batches; the event rule took at most 50 events each
    assertThat(first.batches())
        .containsEntry(RetentionRule.PUBLISHED_OUTBOX, 5)
        .containsEntry(RetentionRule.EVENTS, 5);
    assertThat(first.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isEqualTo(500);
    assertThat(first.deletedFrom(RetentionTable.EVENTS)).isEqualTo(250);
    assertThat(fixtures.count("outbox_messages")).isEqualTo(2000);
    assertThat(oldEventCount()).isEqualTo(50);

    // When: a single batch, then the next run
    BatchResult single = store.purgePublishedOutbox(OUTBOX_AGE, 100);
    RetentionRun second = bounded.runOnce();

    // Then: a statement never exceeds its batch size, and the next run continues
    assertThat(single.selected()).isEqualTo(100);
    assertThat(second.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isEqualTo(500);
    assertThat(second.deletedFrom(RetentionTable.EVENTS)).isEqualTo(50);
    assertThat(second.batches()).containsEntry(RetentionRule.EVENTS, 2);
    assertThat(fixtures.count("outbox_messages")).isEqualTo(1400);
    assertThat(oldEventCount()).isZero();
  }

  // ==================== MULTI-INSTANCE TESTS ====================

  @Test
  void givenTwoJobsRunningConcurrently_whenPurge_thenNoErrorAndEachRowDeletedExactlyOnce()
      throws Exception {
    // Given: 3,000 fanned-out rows published two days ago, 400 bare events 31 days old with a
    // published, fanned-out outbox row, 600 subscriptions deleted 31 days ago; two jobs with
    // small batches so that they interleave
    seedPublishedFannedOut(3000);
    seedOldPublishedEvents(400);
    seedDeletedSubscriptions(600);
    int outboxRows = fixtures.count("outbox_messages");
    List<RetentionJob> jobs =
        List.of(
            new RetentionJob(store, properties(50, 1000), new SimpleMeterRegistry()),
            new RetentionJob(
                new RetentionStore(jdbc, new DataSourceTransactionManager(source)),
                properties(50, 1000),
                new SimpleMeterRegistry()));
    AtomicInteger next = new AtomicInteger();

    // When
    List<RetentionRun> runs = Races.race(2, () -> jobs.get(next.getAndIncrement()).runOnce());

    // Then: no rule failed, and together the jobs deleted every eligible row exactly once
    assertThat(runs).allSatisfy(run -> assertThat(run.failedRules()).isEmpty());
    assertThat(sum(runs, RetentionTable.OUTBOX_MESSAGES)).isEqualTo(outboxRows).isEqualTo(3400);
    assertThat(sum(runs, RetentionTable.EVENTS)).isEqualTo(400);
    assertThat(sum(runs, RetentionTable.EVENT_FANOUTS)).isEqualTo(400);
    assertThat(sum(runs, RetentionTable.ENDPOINT_SUBSCRIPTIONS)).isEqualTo(600);
    assertThat(fixtures.count("outbox_messages")).isZero();
    assertThat(oldEventCount()).isZero();
    assertThat(fixtures.count("event_fanouts")).isEqualTo(3000);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoint_subscriptions WHERE deleted_at IS NOT NULL",
                Integer.class))
        .isZero();
  }

  // ==================== FAILURE ISOLATION TESTS ====================

  @Test
  void
      givenDeliveryRowLockedElsewhere_whenRunOnce_thenEventRuleFailsWithLockTimeoutAndOtherRulesRun()
          throws Exception {
    // Given: an eligible event whose delivery another session holds, and an eligible subscription
    SeededEvent held =
        fixtures.event(
            project, liveEndpoint, days(31), Outbox.PUBLISHED, true, List.of("DELIVERED"));
    UUID subscription = fixtures.subscription(liveEndpoint, "retention.locked", days(31));
    RetentionRun run;
    long started;
    try (Connection holder = source.getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement(
              "SELECT id FROM deliveries WHERE project_id = ? AND id = ? FOR UPDATE")) {
        lock.setObject(1, project);
        lock.setObject(2, held.deliveries().getFirst());
        try (ResultSet locked = lock.executeQuery()) {
          assertThat(locked.next()).isTrue();
        }
      }

      // When
      started = System.nanoTime();
      run = job.runOnce();
      holder.rollback();
    }

    // Then: the event rule failed within its 2 s lock timeout, logged by class and SQLSTATE only;
    // the event is intact and the later rules still ran
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    assertThat(run.failedRules()).containsExactly(RetentionRule.EVENTS);
    assertIntact(held);
    assertThat(fixtures.exists("endpoint_subscriptions", "id", subscription)).isFalse();
    assertThat(run.deletedFrom(RetentionTable.ENDPOINT_SUBSCRIPTIONS)).isEqualTo(1);
    assertThat(warnings())
        .anySatisfy(line ->
            assertThat(line)
                .contains("Retention rule events failed")
                .contains("SQLSTATE 55P03")
                .doesNotContain("SELECT"));
  }

  // ==================== HELPERS ====================

  /** A fan-out rejection record {@code age} old. */
  private UUID organizationAudit(Duration age) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO organization_audit_events(id,organization_id,actor_type,action,target_type,
          created_at)
        VALUES (?,?,'SYSTEM','ORGANIZATION_RENAMED','ORGANIZATION',now() - (? * interval '1 second'))
        """,
        id,
        organizationId,
        age.toSeconds());
    return id;
  }

  /** How an invitation fixture ended. */
  private enum Closed {
    OPEN,
    ACCEPTED,
    REVOKED
  }

  /**
   * An {@code email_messages} row of the base organization in {@code state}, created 90 days ago;
   * terminal rows reached their terminal state {@code terminalAgo} ago.
   */
  private UUID emailRow(String state, Duration terminalAgo) {
    return emailRow(state, terminalAgo, 0, false);
  }

  private UUID emailRow(String state, Duration terminalAgo, int attempts, boolean outcomeUnknown) {
    UUID id = UUID.randomUUID();
    boolean terminal = terminalAgo != null;
    boolean waiting = !terminal;
    jdbc.update(
        """
        INSERT INTO email_messages(id, kind, template_version, organization_id, recipient_address,
          subject_type, subject_id, dedupe_key, priority, state, content_ciphertext, content_nonce,
          content_key_version, available_at, expires_at, locked_by, locked_until, created_at,
          sent_at, terminal_at, attempts, outcome_unknown)
        VALUES (?, 'API_KEY_CREATED', 1, ?, 'recipient@example.com', 'API_KEY', ?, ?, 1, ?,
          CASE WHEN ? THEN '\\x00'::bytea END,
          CASE WHEN ? THEN decode('000000000000000000000000', 'hex') END,
          CASE WHEN ? THEN 'v1' END,
          now() - interval '90 days', now() + interval '23 hours',
          CASE WHEN ? = 'SENDING' THEN 'worker' END,
          CASE WHEN ? = 'SENDING' THEN now() + interval '2 minutes' END,
          now() - interval '90 days',
          CASE WHEN ? = 'SENT' THEN now() - (?::bigint * interval '1 second') END,
          CASE WHEN ? THEN now() - (?::bigint * interval '1 second') END, ?, ?)
        """,
        id,
        organizationId,
        UUID.randomUUID(),
        "API_KEY_CREATED:" + id,
        state,
        waiting,
        waiting,
        waiting,
        state,
        state,
        state,
        terminal ? terminalAgo.toSeconds() : 0L,
        terminal,
        terminal ? terminalAgo.toSeconds() : 0L,
        attempts,
        outcomeUnknown);
    return id;
  }

  /** A console user for the invitations' user references. */
  private UUID consoleUser() {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO users(id,subject,email,email_normalized,email_verified) VALUES (?,?,?,?,true)",
        id,
        id.toString(),
        "inviter-" + id + "@example.com",
        "inviter-" + id + "@example.com");
    return id;
  }

  /**
   * An invitation of the base organization created {@code createdAgo} ago that expires {@code
   * expiresAgo} ago (negative: in the future), accepted or revoked {@code closedAgo} ago.
   */
  private UUID invitation(
      Duration createdAgo, Duration expiresAgo, Closed closed, Duration closedAgo, UUID user) {
    UUID id = UUID.randomUUID();
    Long closedSeconds = closedAgo == null ? null : closedAgo.toSeconds();
    jdbc.update(
        """
        INSERT INTO organization_invitations(id,organization_id,email_normalized,role,token_hash,
          created_by_user_id,created_at,expires_at,accepted_at,accepted_by_user_id,revoked_at,
          revoked_by_user_id)
        VALUES (?,?,?,'viewer',encode(sha256(convert_to(?::text,'UTF8')),'hex'),?,
          now() - (? * interval '1 second'),now() - (? * interval '1 second'),
          CASE WHEN ? THEN now() - (?::bigint * interval '1 second') END,
          CASE WHEN ? THEN ?::uuid END,
          CASE WHEN ? THEN now() - (?::bigint * interval '1 second') END,
          CASE WHEN ? THEN ?::uuid END)
        """,
        id,
        organizationId,
        "invitee-" + id + "@example.com",
        id,
        user,
        createdAgo.toSeconds(),
        expiresAgo.toSeconds(),
        closed == Closed.ACCEPTED,
        closedSeconds,
        closed == Closed.ACCEPTED,
        user,
        closed == Closed.REVOKED,
        closedSeconds,
        closed == Closed.REVOKED,
        user);
    return id;
  }

  private UUID rejection(UUID owner, Duration age) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO fanout_rejections(id,project_id,outbox_id,event_id,message_id,reason,detail,
          body_bytes,redelivered,consumer_instance,rejected_at)
        VALUES (?,?,NULL,NULL,'retention-test','MALFORMED',NULL,8,false,'retention-host',
          now() - (? * interval '1 second'))
        """,
        id,
        owner,
        age.toSeconds());
    return id;
  }

  /** A request window of {@code user} that ended {@code endedAgo} ago (negative: still open). */
  private void requestWindow(UUID user, Duration endedAgo) {
    jdbc.update(
        "INSERT INTO console_request_limits(user_id,window_end,requests)"
            + " VALUES (?, now() - (? * interval '1 second'), 3)",
        user,
        endedAgo.toSeconds());
  }

  /** An action window of {@code subject} that ended {@code endedAgo} ago (negative: open). */
  private void actionWindow(String action, UUID subject, Duration endedAgo) {
    jdbc.update(
        "INSERT INTO console_action_limits(action,subject_id,window_end,count)"
            + " VALUES (?, ?, now() - (? * interval '1 second'), 2)",
        action,
        subject,
        endedAgo.toSeconds());
  }

  private static Duration days(long days) {
    return Duration.ofDays(days);
  }

  private static Duration hours(long hours) {
    return Duration.ofHours(hours);
  }

  private static RetentionProperties properties(int batchSize, int maxBatches) {
    return new RetentionProperties(
        true, null, null, batchSize, maxBatches, null, null, null, null, null, null, null);
  }

  private double blockedCounter(String reason) {
    return registry.get(RetentionJob.BLOCKED_METRIC).tag("reason", reason).counter().count();
  }

  private static long sum(List<RetentionRun> runs, RetentionTable table) {
    return runs.stream().mapToLong(run -> run.deletedFrom(table)).sum();
  }

  private int oldEventCount() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM events WHERE created_at < now() - interval '30 days'", Integer.class);
  }

  private void assertIntact(SeededEvent event) {
    assertThat(fixtures.exists("events", "id", event.event())).isTrue();
    assertThat(fixtures.exists("event_fanouts", "event_id", event.event())).isTrue();
    for (UUID delivery : event.deliveries()) {
      assertThat(fixtures.exists("deliveries", "id", delivery)).isTrue();
      assertThat(fixtures.exists("delivery_cycles", "delivery_id", delivery)).isTrue();
      assertThat(fixtures.exists("delivery_attempts", "delivery_id", delivery)).isTrue();
    }
  }

  private List<String> warnings() {
    return jobLogs.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  /** {@code count} events two days old, each with a PUBLISHED outbox row and a fan-out. */
  private void seedPublishedFannedOut(int count) {
    seedEvents(count, "2 days", true, true);
  }

  /** {@code count} events 31 days old without outbox row, fan-out or delivery. */
  private void seedBareOldEvents(int count) {
    seedEvents(count, "31 days", false, false);
  }

  /** {@code count} events 31 days old with a PUBLISHED outbox row and a fan-out, no delivery. */
  private void seedOldPublishedEvents(int count) {
    seedEvents(count, "31 days", true, true);
  }

  /**
   * One statement (the harness opens a connection per call): {@code count} events {@code age} old,
   * one millisecond apart, optionally with a PUBLISHED outbox row and a fan-out each.
   */
  private void seedEvents(int count, String age, boolean outbox, boolean fanout) {
    // The age is a constant of this class, never external input.
    jdbc.queryForObject(
        """
        WITH seeded AS (
            INSERT INTO events(id,project_id,event_type,payload,request_fingerprint,created_at)
            SELECT gen_random_uuid(), ?, 'retention.bulk', '{}', ?,
                clock_timestamp() - interval '%s' + g * interval '1 millisecond'
            FROM generate_series(1, ?) g
            RETURNING id, created_at
        ), outbox AS (
            INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
              available_at,created_at,published_at)
            SELECT gen_random_uuid(), ?, id, 'EVENT_INGESTED', '{"schemaVersion":2}',
                'PUBLISHED', created_at, created_at, created_at + interval '1 second'
            FROM seeded WHERE ?
            RETURNING 1
        ), fanouts AS (
            INSERT INTO event_fanouts(project_id,event_id,snapshot_at,recipient_count,
              body_version,body)
            SELECT ?, id, created_at + interval '2 seconds', 0, 'v1', '\\x7b7d'::bytea
            FROM seeded WHERE ?
            RETURNING 1
        )
        SELECT (SELECT count(*) FROM seeded) + (SELECT count(*) FROM outbox)
            + (SELECT count(*) FROM fanouts)
        """
            .formatted(age),
        Long.class,
        project,
        "a".repeat(64),
        count,
        project,
        outbox,
        project,
        fanout);
  }

  private void seedDeletedSubscriptions(int count) {
    jdbc.update(
        """
        INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type,deleted_at)
        SELECT gen_random_uuid(), ?, 'retention.bulk-' || g,
          clock_timestamp() - interval '31 days'
        FROM generate_series(1, ?) g
        """,
        liveEndpoint,
        count);
  }
}
