package com.hookrelay.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.retention.RetentionStore.BatchResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link RetentionJob}: the batch loop and its stop rules, rule isolation on
 * database failures, the meters and the SQLSTATE extraction. The store is a Mockito mock; the meter
 * registry is a real {@link SimpleMeterRegistry}.
 */
@ExtendWith(MockitoExtension.class)
class RetentionJobTest {

  private static final Duration OUTBOX_AGE = Duration.ofHours(24);
  private static final Duration EVENT_RETENTION = Duration.ofDays(30);
  private static final Duration DELETED_ROW_AGE = Duration.ofDays(30);
  private static final Duration AUDIT_AGE = Duration.ofDays(90);
  private static final Duration REJECTION_AGE = Duration.ofDays(30);
  private static final Duration ORGANIZATION_AUDIT_AGE = Duration.ofDays(400);

  /** Rule R11 of docs/EMAIL_PLAN.md: terminal email rows are kept 30 days (a setting). */
  private static final Duration EMAIL_MESSAGE_AGE = Duration.ofDays(30);

  /** Step A.4 of docs/AUTH_PLAN.md: closed invitations are kept 30 days (fixed, not a setting). */
  private static final Duration CLOSED_INVITATION_AGE = Duration.ofDays(30);

  /** Step A.8 of docs/AUTH_PLAN.md: expired console limit rows are kept one day (fixed). */
  private static final Duration EXPIRED_CONSOLE_LIMIT_AGE = Duration.ofDays(1);

  @Mock private RetentionStore store;

  private SimpleMeterRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
  }

  @AfterEach
  void clearTransactionState() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== BATCH LOOP TESTS ====================

  @Test
  void givenEveryBatchFull_whenRunOnce_thenEachRuleStopsAtMaxBatchesPerRun() {
    // Given: batches of 10, at most 3 per rule; the store always returns a full batch
    RetentionJob job = job(10, 3);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 10))
        .thenReturn(full(RetentionTable.OUTBOX_MESSAGES, 10));
    when(store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 10))
        .thenReturn(full(RetentionTable.EVENTS, 10));
    when(store.purgeDeletedSubscriptions(DELETED_ROW_AGE, 10))
        .thenReturn(full(RetentionTable.ENDPOINT_SUBSCRIPTIONS, 10));
    when(store.purgeDeletedEndpoints(DELETED_ROW_AGE, 10))
        .thenReturn(full(RetentionTable.ENDPOINTS, 10));
    when(store.purgeEndpointAuditEvents(AUDIT_AGE, 10))
        .thenReturn(full(RetentionTable.ENDPOINT_AUDIT_EVENTS, 10));
    when(store.purgeReplayAuditEvents(AUDIT_AGE, 10))
        .thenReturn(full(RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS, 10));
    when(store.purgeFanoutRejections(REJECTION_AGE, 10))
        .thenReturn(full(RetentionTable.FANOUT_REJECTIONS, 10));
    when(store.purgeOrganizationAuditEvents(ORGANIZATION_AUDIT_AGE, 10))
        .thenReturn(full(RetentionTable.ORGANIZATION_AUDIT_EVENTS, 10));
    when(store.purgeClosedInvitations(CLOSED_INVITATION_AGE, 10))
        .thenReturn(full(RetentionTable.ORGANIZATION_INVITATIONS, 10));
    when(store.purgeExpiredConsoleLimits(EXPIRED_CONSOLE_LIMIT_AGE, 10))
        .thenReturn(full(RetentionTable.CONSOLE_ACTION_LIMITS, 10));
    when(store.purgeEmailMessages(EMAIL_MESSAGE_AGE, 10))
        .thenReturn(full(RetentionTable.EMAIL_MESSAGES, 10));

    // When
    RetentionRun run = job.runOnce();

    // Then: three batches per rule, never more
    assertThat(run.batches())
        .hasSize(RetentionRule.values().length)
        .allSatisfy((rule, batches) -> assertThat(batches).isEqualTo(3));
    verify(store, times(3)).purgePublishedOutbox(OUTBOX_AGE, 10);
    verify(store, times(3)).purgeEvents(EVENT_RETENTION, AUDIT_AGE, 10);
    verify(store, times(3)).purgeReplayAuditEvents(AUDIT_AGE, 10);
    verify(store, times(3)).purgeFanoutRejections(REJECTION_AGE, 10);
    verify(store, times(3)).purgeOrganizationAuditEvents(ORGANIZATION_AUDIT_AGE, 10);
    verify(store, times(3)).purgeClosedInvitations(CLOSED_INVITATION_AGE, 10);
    verify(store, times(3)).purgeExpiredConsoleLimits(EXPIRED_CONSOLE_LIMIT_AGE, 10);
    verify(store, times(3)).purgeEmailMessages(EMAIL_MESSAGE_AGE, 10);
    assertThat(run.deletedFrom(RetentionTable.FANOUT_REJECTIONS)).isEqualTo(30);
    assertThat(run.deletedFrom(RetentionTable.ORGANIZATION_AUDIT_EVENTS)).isEqualTo(30);
    assertThat(run.deletedFrom(RetentionTable.ORGANIZATION_INVITATIONS)).isEqualTo(30);
    assertThat(run.deletedFrom(RetentionTable.CONSOLE_ACTION_LIMITS)).isEqualTo(30);
    assertThat(run.deletedFrom(RetentionTable.EMAIL_MESSAGES)).isEqualTo(30);
    assertThat(run.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isEqualTo(30);
    assertThat(run.failedRules()).isEmpty();
  }

  @Test
  void givenShortBatch_whenRunOnce_thenRuleStopsAfterIt() {
    // Given: the outbox rule's second batch is short; the event rule's limit is 50 events
    RetentionJob job = job(500, 100);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 500))
        .thenReturn(
            full(RetentionTable.OUTBOX_MESSAGES, 500), full(RetentionTable.OUTBOX_MESSAGES, 7));
    when(store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500))
        .thenReturn(full(RetentionTable.EVENTS, 50), full(RetentionTable.EVENTS, 49));
    stubEmpty(500);

    // When
    RetentionRun run = job.runOnce();

    // Then
    assertThat(run.batches())
        .containsEntry(RetentionRule.PUBLISHED_OUTBOX, 2)
        .containsEntry(RetentionRule.EVENTS, 2)
        .containsEntry(RetentionRule.DELETED_SUBSCRIPTIONS, 1);
    assertThat(run.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isEqualTo(507);
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isEqualTo(99);
  }

  @Test
  void givenShortSelectionTruncatedByDeliveryBudget_whenRunOnce_thenEventRuleContinues() {
    // Given: the first event batch selected 49 events but its delivery budget took only 25; the
    // second takes the other 24 without truncation
    RetentionJob job = job(500, 100);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 500))
        .thenReturn(full(RetentionTable.OUTBOX_MESSAGES, 0));
    when(store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500))
        .thenReturn(
            new BatchResult(49, Map.of(RetentionTable.EVENTS, 25), 0, true),
            new BatchResult(24, Map.of(RetentionTable.EVENTS, 24), 0, false));
    stubEmpty(500);

    // When
    RetentionRun run = job.runOnce();

    // Then: a truncated batch does not end the rule; the untruncated short one does
    assertThat(run.batches()).containsEntry(RetentionRule.EVENTS, 2);
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isEqualTo(49);
    verify(store, times(2)).purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500);
  }

  // ==================== FAILURE ISOLATION TESTS ====================

  @Test
  void givenRuleFailsWithDatabaseError_whenRunOnce_thenFailureRecordedAndRemainingRulesRun() {
    // Given: the event rule's first batch fails with a lock timeout
    RetentionJob job = job(500, 100);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 500))
        .thenReturn(full(RetentionTable.OUTBOX_MESSAGES, 3));
    when(store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500))
        .thenThrow(
            new UncategorizedSQLException(
                "lock", "SELECT secret", new SQLException("lock timeout", "55P03")));
    stubEmpty(500);

    // When
    RetentionRun run = job.runOnce();

    // Then: the failure is recorded, the remaining rules and the samples still ran
    assertThat(run.failedRules()).containsExactly(RetentionRule.EVENTS);
    assertThat(run.batches()).containsEntry(RetentionRule.EVENTS, 0);
    assertThat(run.deletedFrom(RetentionTable.OUTBOX_MESSAGES)).isEqualTo(3);
    verify(store).purgeDeletedSubscriptions(DELETED_ROW_AGE, 500);
    verify(store).purgeReplayAuditEvents(AUDIT_AGE, 500);
    verify(store).purgeFanoutRejections(REJECTION_AGE, 500);
    verify(store).purgeOrganizationAuditEvents(ORGANIZATION_AUDIT_AGE, 500);
    verify(store).purgeClosedInvitations(CLOSED_INVITATION_AGE, 500);
    verify(store).purgeExpiredConsoleLimits(EXPIRED_CONSOLE_LIMIT_AGE, 500);
    verify(store).purgeEmailMessages(EMAIL_MESSAGE_AGE, 500);
    verify(store).sampleBlockedEvents(EVENT_RETENTION, AUDIT_AGE, 500);
  }

  @Test
  void givenTransactionCannotStart_whenRunOnce_thenRuleFailureRecordedNotThrown() {
    // Given
    RetentionJob job = job(500, 100);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 500))
        .thenThrow(new CannotCreateTransactionException("no connection"));
    stubEmptyAfterOutbox(500);

    // When
    RetentionRun run = job.runOnce();

    // Then
    assertThat(run.failedRules()).containsExactly(RetentionRule.PUBLISHED_OUTBOX);
    verify(store).purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500);
  }

  @Test
  void givenActiveTransaction_whenRunOnce_thenRefusedBeforeAnyStatement() {
    // Given
    RetentionJob job = job(500, 100);
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When / Then
    assertThatThrownBy(job::runOnce)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The retention job must not run inside a transaction");
    verify(store, never()).purgePublishedOutbox(any(), anyInt());
  }

  // ==================== METER TESTS ====================

  @Test
  void givenDeletedAndBlockedRows_whenRunOnce_thenCountersAndTimerRecordedWithBoundedTags() {
    // Given
    RetentionJob job = job(500, 100);
    when(store.purgePublishedOutbox(OUTBOX_AGE, 500))
        .thenReturn(full(RetentionTable.OUTBOX_MESSAGES, 4));
    when(store.purgeEvents(EVENT_RETENTION, AUDIT_AGE, 500))
        .thenReturn(
            new BatchResult(2, Map.of(RetentionTable.EVENTS, 2, RetentionTable.DELIVERIES, 6), 0));
    stubEmpty(500);
    when(store.countPublishedWithoutFanout(OUTBOX_AGE, 500)).thenReturn(5);
    when(store.sampleBlockedEvents(EVENT_RETENTION, AUDIT_AGE, 500))
        .thenReturn(Map.of(BlockedReason.MISSING_FANOUT, 1, BlockedReason.YOUNG_REPLAY_AUDIT, 2));

    // When
    RetentionRun run = job.runOnce();

    // Then: one counter per table and reason, registered at startup; one timer sample
    assertThat(deleted("outbox_messages")).isEqualTo(4.0);
    assertThat(deleted("events")).isEqualTo(2.0);
    assertThat(deleted("deliveries")).isEqualTo(6.0);
    assertThat(deleted("endpoints")).isZero();
    assertThat(blocked("missing_fanout")).isEqualTo(6.0);
    assertThat(blocked("young_replay_audit")).isEqualTo(2.0);
    assertThat(blocked("active_deliveries")).isZero();
    assertThat(registry.get(RetentionJob.DELETED_METRIC).counters())
        .hasSize(RetentionTable.values().length);
    assertThat(registry.get(RetentionJob.BLOCKED_METRIC).counters())
        .hasSize(BlockedReason.values().length);
    assertThat(registry.get(RetentionJob.RUN_METRIC).timer().count()).isEqualTo(1);
    assertThat(run.blockedBy(BlockedReason.MISSING_FANOUT)).isEqualTo(6);
  }

  // ==================== SQLSTATE TESTS ====================

  @ParameterizedTest
  @CsvSource({"55P03, 55P03", "57014, 57014", ", none"})
  void givenFailureChain_whenSqlState_thenFirstSqlStateOrNone(String state, String expected) {
    // Given: a translated exception whose cause may carry an SQLSTATE
    Throwable failure =
        state == null
            ? new DataAccessResourceFailureException("down")
            : new DataAccessResourceFailureException(
                "wrapped", new RuntimeException(new SQLException("detail", state)));

    // When
    String sqlState = RetentionJob.sqlState(failure);

    // Then
    assertThat(sqlState).isEqualTo(expected);
  }

  // ==================== HELPERS ====================

  private RetentionJob job(int batchSize, int maxBatches) {
    return new RetentionJob(
        store,
        new RetentionProperties(
            true, null, null, batchSize, maxBatches, null, null, null, null, null, null, null),
        registry);
  }

  private static BatchResult full(RetentionTable table, int rows) {
    return new BatchResult(rows, Map.of(table, rows), 0);
  }

  private void stubEmpty(int batch) {
    when(store.purgeDeletedSubscriptions(DELETED_ROW_AGE, batch)).thenReturn(empty());
    when(store.purgeDeletedEndpoints(DELETED_ROW_AGE, batch)).thenReturn(empty());
    when(store.purgeEndpointAuditEvents(AUDIT_AGE, batch)).thenReturn(empty());
    when(store.purgeReplayAuditEvents(AUDIT_AGE, batch)).thenReturn(empty());
    when(store.purgeFanoutRejections(REJECTION_AGE, batch)).thenReturn(empty());
    when(store.purgeOrganizationAuditEvents(ORGANIZATION_AUDIT_AGE, batch)).thenReturn(empty());
    when(store.purgeClosedInvitations(CLOSED_INVITATION_AGE, batch)).thenReturn(empty());
    when(store.purgeExpiredConsoleLimits(EXPIRED_CONSOLE_LIMIT_AGE, batch)).thenReturn(empty());
    when(store.purgeEmailMessages(EMAIL_MESSAGE_AGE, batch)).thenReturn(empty());
  }

  private void stubEmptyAfterOutbox(int batch) {
    when(store.purgeEvents(eq(EVENT_RETENTION), eq(AUDIT_AGE), eq(batch))).thenReturn(empty());
    stubEmpty(batch);
  }

  private static BatchResult empty() {
    return new BatchResult(0, Map.of(), 0);
  }

  private double deleted(String table) {
    return registry.get(RetentionJob.DELETED_METRIC).tag("table", table).counter().count();
  }

  private double blocked(String reason) {
    return registry.get(RetentionJob.BLOCKED_METRIC).tag("reason", reason).counter().count();
  }
}
