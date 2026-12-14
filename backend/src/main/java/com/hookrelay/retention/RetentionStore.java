package com.hookrelay.retention;

import com.hookrelay.notification.repository.EmailMessageRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bounded deletes of the retention job, one method per rule (ADR-021 addendum, ADR-013 amendment;
 * audit M-14, M-26). This is a system job: it works for every tenant, so a selection carries no
 * project predicate, but every statement after it is keyed by the selected {@code (project_id, id)}
 * pairs and repeats its guard ({@code status = 'PUBLISHED'}, a terminal delivery status, {@code
 * deleted_at IS NOT NULL}).
 *
 * <p>Every purge method runs one batch in a transaction of its own that commits before it returns,
 * with {@code SET LOCAL lock_timeout = '2s'} and {@code statement_timeout = '10s'}. The batch is
 * selected oldest first through a partial or age index ({@code V19}) with {@code LIMIT} and {@code
 * FOR UPDATE SKIP LOCKED}, so concurrent jobs on several instances take disjoint batches and never
 * wait for each other. Ages are compared with {@code statement_timestamp()}, the database clock:
 * unlike {@code clock_timestamp()} it is stable within a statement and can be an index condition
 * (the rule of ADR-017's R3.3 addendum).
 *
 * <p>Cascading foreign keys are a backstop, never the mechanism: dependents are deleted explicitly,
 * so each table's count is known. No method performs network I/O.
 */
@Repository
public class RetentionStore {

  /** Most events one event batch deletes (one transaction), whatever {@code batch-size} is. */
  public static final int MAX_EVENTS_PER_BATCH = 50;

  /**
   * How long an invitation is kept after it was accepted, revoked or expired (rule R9, step A.4 of
   * {@code docs/AUTH_PLAN.md}): fixed by the plan, not a setting.
   */
  public static final Duration CLOSED_INVITATION_AGE = Duration.ofDays(30);

  /**
   * How long a console rate-limit row is kept after its window ended (rule R10, step A.8 of {@code
   * docs/AUTH_PLAN.md}): fixed by the plan, not a setting. An expired window counts as a new one,
   * so deleting it changes no limit.
   */
  public static final Duration EXPIRED_CONSOLE_LIMIT_AGE = Duration.ofDays(1);

  static final String LOCK_TIMEOUT = "2s";
  static final String STATEMENT_TIMEOUT = "10s";

  /** Backstop for a whole batch transaction; each statement is bounded by the timeout above. */
  private static final int TRANSACTION_TIMEOUT_SECONDS = 30;

  private static final Set<String> TERMINAL_STATUSES =
      Set.of("DELIVERED", "DEAD_LETTERED", "CANCELLED");

  /**
   * Rule R1: PUBLISHED rows published before the age whose event has a fan-out (ruling X-16).
   * Without the fan-out the row is kept: the consumer's identity check and {@code
   * FanoutStore.findPublishedWithoutSnapshot} need it until fan-out is proven. Placeholders: age in
   * seconds, batch size.
   */
  private static final String PURGE_PUBLISHED_OUTBOX =
      """
      WITH doomed AS MATERIALIZED (
          SELECT o.id
          FROM outbox_messages o
          WHERE o.status = 'PUBLISHED'
            AND o.published_at < statement_timestamp() - (? * interval '1 second')
            AND EXISTS (
                SELECT 1 FROM event_fanouts f
                WHERE f.project_id = o.project_id AND f.event_id = o.aggregate_id)
          ORDER BY o.published_at
          LIMIT ?
          FOR UPDATE OF o SKIP LOCKED
      )
      DELETE FROM outbox_messages o
      WHERE o.id = ANY (ARRAY(SELECT d.id FROM doomed d)) AND o.status = 'PUBLISHED'
      """;

  /**
   * The oldest PUBLISHED rows past the age, at most {@code window} of them, that have no fan-out.
   * Bounded by the window, not by the number of blocked rows. Placeholders: age, window.
   */
  private static final String COUNT_PUBLISHED_WITHOUT_FANOUT =
      """
      SELECT count(*) FILTER (WHERE NOT EXISTS (
                 SELECT 1 FROM event_fanouts f
                 WHERE f.project_id = w.project_id AND f.event_id = w.aggregate_id OFFSET 0))
      FROM (
          SELECT o.project_id, o.aggregate_id
          FROM outbox_messages o
          WHERE o.status = 'PUBLISHED'
            AND o.published_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY o.published_at
          LIMIT ?
      ) w
      """;

  /**
   * Why event {@code e} must be kept, or NULL when it may be deleted (rule R2): a PENDING,
   * RETRY_SCHEDULED or IN_PROGRESS delivery; an outbox row that is not PUBLISHED; an outbox row
   * without a fan-out (fan-out not proven; an event without an outbox row needs no proof); a
   * delivery with a replay-audit row younger than the audit age (ruling X-14: that row's foreign
   * key cascades, so deleting the delivery would delete the audit row early). Placeholder: audit
   * age in seconds.
   *
   * <p>The tests are written as {@code CASE WHEN EXISTS (... OFFSET 0)} on purpose. As plain {@code
   * NOT EXISTS} the planner turns them into anti-joins or hashed subplans that read every active
   * delivery, every unpublished outbox row or every replay-audit row of the table, because it
   * assumes each old event is probed, not the few the {@code LIMIT} reaches (measured on PostgreSQL
   * 18.7: a hashed subplan scanned all 400,000 deliveries, 60 ms per batch and growing with the
   * table). The {@code CASE} keeps each test out of the join tree and {@code OFFSET 0} keeps it
   * from being hashed, so every test is an index probe per candidate in both custom and generic
   * plans ({@code RetentionStoreIntegrationTest} checks the plans).
   */
  private static final String EVENT_BLOCK_REASON =
      """
      CASE
        WHEN EXISTS (
            SELECT 1 FROM deliveries d
            WHERE d.event_id = e.id AND d.project_id = e.project_id
              AND d.status IN ('PENDING', 'RETRY_SCHEDULED', 'IN_PROGRESS')
            OFFSET 0)
          THEN 'active_deliveries'
        WHEN EXISTS (
            SELECT 1 FROM outbox_messages o
            WHERE o.aggregate_id = e.id AND o.project_id = e.project_id
              AND o.status <> 'PUBLISHED'
            OFFSET 0)
          THEN 'unpublished_outbox'
        WHEN EXISTS (
                SELECT 1 FROM outbox_messages o
                WHERE o.aggregate_id = e.id AND o.project_id = e.project_id
                OFFSET 0)
             AND NOT EXISTS (
                SELECT 1 FROM event_fanouts f
                WHERE f.project_id = e.project_id AND f.event_id = e.id
                OFFSET 0)
          THEN 'missing_fanout'
        WHEN EXISTS (
            SELECT 1 FROM deliveries d
            WHERE d.event_id = e.id AND d.project_id = e.project_id
              AND EXISTS (
                  SELECT 1 FROM delivery_replay_audit_events a
                  WHERE a.project_id = d.project_id AND a.delivery_id = d.id
                    AND a.created_at > statement_timestamp() - (? * interval '1 second')
                  OFFSET 0)
            OFFSET 0)
          THEN 'young_replay_audit'
      END
      """;

  /**
   * Rule R2, step 1: the oldest events past the retention age that nothing blocks, locked; with
   * each event's delivery count. Placeholders: retention age, audit age, limit.
   */
  private static final String EVENT_CANDIDATES =
      """
      WITH candidate AS MATERIALIZED (
          SELECT e.project_id, e.id, e.created_at
          FROM events e
          WHERE e.created_at < statement_timestamp() - (? * interval '1 second')
            AND (%s) IS NULL
          ORDER BY e.created_at
          LIMIT ?
          FOR UPDATE OF e SKIP LOCKED
      )
      SELECT c.project_id, c.id,
          (SELECT count(*) FROM deliveries d
           WHERE d.event_id = c.id AND d.project_id = c.project_id) AS deliveries
      FROM candidate c
      ORDER BY c.created_at, c.id
      """
          .formatted(EVENT_BLOCK_REASON);

  /**
   * The block reasons of the oldest events past the retention age, at most {@code window} of them.
   * Placeholders: retention age, audit age, window.
   */
  private static final String SAMPLE_BLOCKED_EVENTS =
      """
      SELECT w.reason, count(*) AS events
      FROM (
          SELECT e.created_at, (%s) AS reason
          FROM events e
          WHERE e.created_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY e.created_at
          LIMIT ?
      ) w
      WHERE w.reason IS NOT NULL
      GROUP BY w.reason
      """
          .formatted(EVENT_BLOCK_REASON);

  /**
   * Rule R2, step 2: lock the deliveries of the selected events, in id order, before their attempts
   * and cycles (the canonical order of ADR-017). Waits at most the lock timeout.
   */
  private static final String LOCK_EVENT_DELIVERIES =
      """
      SELECT d.project_id, d.event_id, d.status
      FROM deliveries d
      JOIN unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
        ON d.project_id = x.project_id AND d.event_id = x.event_id
      ORDER BY d.id
      FOR UPDATE OF d
      """;

  /**
   * Rule R2, step 3: of the selected events, those with a delivery whose replay-audit row is
   * younger than the audit age, read after step 2 locked their deliveries (ruling X-14). The
   * candidate query checked this on its own snapshot; a replay that committed after that snapshot
   * and whose delivery horizon expiry made terminal again before the lock passes step 2. This
   * statement takes a new snapshot after the lock, so it sees every replay committed before the
   * lock, and a later replay waits for the delivery lock and then finds the delivery deleted. Each
   * delivery is probed through an audit index on {@code (project_id, delivery_id, ...)} ({@code
   * OFFSET 0} keeps the test from being hashed, as in {@link #EVENT_BLOCK_REASON}). Placeholders:
   * projects, events, audit age in seconds.
   */
  private static final String FIND_EVENTS_WITH_YOUNG_REPLAY_AUDIT =
      """
      SELECT DISTINCT d.project_id, d.event_id
      FROM deliveries d
      JOIN unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
        ON d.project_id = x.project_id AND d.event_id = x.event_id
      WHERE EXISTS (
          SELECT 1 FROM delivery_replay_audit_events a
          WHERE a.project_id = d.project_id AND a.delivery_id = d.id
            AND a.created_at > statement_timestamp() - (? * interval '1 second')
          OFFSET 0)
      """;

  private static final String DELETE_EVENT_REPLAY_AUDITS =
      """
      DELETE FROM delivery_replay_audit_events a
      USING deliveries d, unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE d.project_id = x.project_id AND d.event_id = x.event_id
        AND d.status IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')
        AND a.project_id = d.project_id AND a.delivery_id = d.id
      """;

  private static final String DELETE_EVENT_ATTEMPTS =
      """
      DELETE FROM delivery_attempts t
      USING deliveries d, unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE d.project_id = x.project_id AND d.event_id = x.event_id
        AND d.status IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')
        AND t.project_id = d.project_id AND t.delivery_id = d.id
      """;

  private static final String DELETE_EVENT_CYCLES =
      """
      DELETE FROM delivery_cycles c
      USING deliveries d, unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE d.project_id = x.project_id AND d.event_id = x.event_id
        AND d.status IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')
        AND c.project_id = d.project_id AND c.delivery_id = d.id
      """;

  private static final String DELETE_EVENT_DELIVERIES =
      """
      DELETE FROM deliveries d
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE d.project_id = x.project_id AND d.event_id = x.event_id
        AND d.status IN ('DELIVERED', 'DEAD_LETTERED', 'CANCELLED')
      """;

  private static final String DELETE_EVENT_FANOUTS =
      """
      DELETE FROM event_fanouts f
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE f.project_id = x.project_id AND f.event_id = x.event_id
      """;

  private static final String DELETE_EVENT_OUTBOX =
      """
      DELETE FROM outbox_messages o
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE o.project_id = x.project_id AND o.aggregate_id = x.event_id
        AND o.status = 'PUBLISHED'
      """;

  /**
   * Deleted last. If a delivery of one of these events were still present, its foreign key would
   * fail this statement and the whole batch would roll back: the guards above can only make the
   * batch fail, never delete part of an event that must be kept.
   */
  private static final String DELETE_EVENTS =
      """
      DELETE FROM events e
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, event_id)
      WHERE e.project_id = x.project_id AND e.id = x.event_id
      """;

  /** Rule R3: subscriptions soft-deleted before the age. Placeholders: age, batch size. */
  private static final String PURGE_DELETED_SUBSCRIPTIONS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT s.id
          FROM endpoint_subscriptions s
          WHERE s.deleted_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY s.deleted_at
          LIMIT ?
          FOR UPDATE OF s SKIP LOCKED
      )
      DELETE FROM endpoint_subscriptions s
      WHERE s.id = ANY (ARRAY(SELECT d.id FROM doomed d)) AND s.deleted_at IS NOT NULL
      """;

  /**
   * Rule R4: endpoints soft-deleted before the age that no delivery and no audit row references,
   * locked. The two tests are fenced as in {@link #EVENT_BLOCK_REASON}. Placeholders: age, batch
   * size.
   */
  private static final String ENDPOINT_CANDIDATES =
      """
      SELECT e.project_id, e.id
      FROM endpoints e
      WHERE e.deleted_at < statement_timestamp() - (? * interval '1 second')
        AND (CASE
               WHEN EXISTS (
                   SELECT 1 FROM deliveries d
                   WHERE d.endpoint_id = e.id AND d.project_id = e.project_id
                   OFFSET 0)
                 THEN false
               WHEN EXISTS (
                   SELECT 1 FROM endpoint_audit_events a
                   WHERE a.endpoint_id = e.id AND a.project_id = e.project_id
                   OFFSET 0)
                 THEN false
               ELSE true
             END)
      ORDER BY e.deleted_at
      LIMIT ?
      FOR UPDATE OF e SKIP LOCKED
      """;

  /**
   * Every subscription of the selected endpoints, soft-deleted or not (an endpoint's deletion does
   * not soft-delete its subscriptions). The endpoint ids come from the project-scoped selection,
   * whose rows this transaction holds.
   */
  private static final String DELETE_ENDPOINT_SUBSCRIPTIONS =
      """
      DELETE FROM endpoint_subscriptions s
      USING unnest(?::uuid[]) AS x(endpoint_id)
      WHERE s.endpoint_id = x.endpoint_id
      """;

  private static final String DELETE_ENDPOINT_CONTROLS =
      """
      DELETE FROM endpoint_dispatch_controls c
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, endpoint_id)
      WHERE c.project_id = x.project_id AND c.endpoint_id = x.endpoint_id
      """;

  /** The row and its signing-secret ciphertext; fenced on the soft delete. */
  private static final String DELETE_ENDPOINTS =
      """
      DELETE FROM endpoints e
      USING unnest(?::uuid[], ?::uuid[]) AS x(project_id, endpoint_id)
      WHERE e.project_id = x.project_id AND e.id = x.endpoint_id AND e.deleted_at IS NOT NULL
      """;

  /** Rule R5. Placeholders: audit age, batch size. */
  private static final String PURGE_ENDPOINT_AUDITS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT a.id
          FROM endpoint_audit_events a
          WHERE a.created_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY a.created_at
          LIMIT ?
          FOR UPDATE OF a SKIP LOCKED
      )
      DELETE FROM endpoint_audit_events a
      WHERE a.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """;

  /** Rule R6. Placeholders: audit age, batch size. */
  private static final String PURGE_REPLAY_AUDITS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT a.id
          FROM delivery_replay_audit_events a
          WHERE a.created_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY a.created_at
          LIMIT ?
          FOR UPDATE OF a SKIP LOCKED
      )
      DELETE FROM delivery_replay_audit_events a
      WHERE a.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """;

  /** Rule R7 (remediation step R5.5). Placeholders: age, batch size. */
  private static final String PURGE_FANOUT_REJECTIONS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT r.id
          FROM fanout_rejections r
          WHERE r.rejected_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY r.rejected_at
          LIMIT ?
          FOR UPDATE OF r SKIP LOCKED
      )
      DELETE FROM fanout_rejections r
      WHERE r.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """;

  /**
   * Rule R8 (step A.3 of {@code docs/AUTH_PLAN.md}, ADR-031). {@code organization_audit_events} is
   * append-only: its trigger refuses a DELETE unless the transaction set {@code
   * hookrelay.audit_purge} to {@code on}, which only this rule's batch does ({@code SET LOCAL}, so
   * the setting ends with the batch). Placeholders: age, batch size.
   */
  private static final String PURGE_ORGANIZATION_AUDITS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT a.id
          FROM organization_audit_events a
          WHERE a.created_at < statement_timestamp() - (? * interval '1 second')
          ORDER BY a.created_at
          LIMIT ?
          FOR UPDATE OF a SKIP LOCKED
      )
      DELETE FROM organization_audit_events a
      WHERE a.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """;

  /**
   * Rule R9 (step A.4 of {@code docs/AUTH_PLAN.md}). An invitation is closed at {@code
   * coalesce(accepted_at, revoked_at, expires_at)}: when it was accepted or revoked, otherwise when
   * it expired; a pending invitation's expiry lies ahead, so it is never selected. The expression
   * is exactly {@code idx_invitations_closed}'s, so the selection walks that index. Nothing
   * references invitation rows. Placeholders: age in seconds, batch size.
   */
  private static final String PURGE_CLOSED_INVITATIONS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT i.id
          FROM organization_invitations i
          WHERE coalesce(i.accepted_at, i.revoked_at, i.expires_at)
                < statement_timestamp() - (? * interval '1 second')
          ORDER BY coalesce(i.accepted_at, i.revoked_at, i.expires_at)
          LIMIT ?
          FOR UPDATE OF i SKIP LOCKED
      )
      DELETE FROM organization_invitations i
      WHERE i.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """;

  /**
   * Rule R10 (step A.8 of {@code docs/AUTH_PLAN.md}), first table: request windows that ended more
   * than the age ago. The tables hold one row per user, or per action and subject, and have no
   * index on {@code window_end}, so the selection reads the table until it has the batch. A row a
   * limiter's upsert holds is skipped ({@code SKIP LOCKED}); one it reopened after the statement's
   * snapshot is re-checked under the row lock and no longer selected. Nothing references these
   * rows. Placeholders: age in seconds, batch size.
   */
  private static final String PURGE_EXPIRED_REQUEST_LIMITS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT l.user_id
          FROM console_request_limits l
          WHERE l.window_end < statement_timestamp() - (? * interval '1 second')
          LIMIT ?
          FOR UPDATE OF l SKIP LOCKED
      )
      DELETE FROM console_request_limits l
      WHERE l.user_id = ANY (ARRAY(SELECT d.user_id FROM doomed d))
      """;

  /** Rule R10, second table: action windows that ended more than the age ago. */
  private static final String PURGE_EXPIRED_ACTION_LIMITS =
      """
      WITH doomed AS MATERIALIZED (
          SELECT l.action, l.subject_id
          FROM console_action_limits l
          WHERE l.window_end < statement_timestamp() - (? * interval '1 second')
          LIMIT ?
          FOR UPDATE OF l SKIP LOCKED
      )
      DELETE FROM console_action_limits l
      USING doomed d
      WHERE l.action = d.action AND l.subject_id = d.subject_id
      """;

  /**
   * Rule R11 ({@code docs/EMAIL_PLAN.md} Section 14.1): terminal email rows (SENT, FAILED,
   * CANCELLED) whose terminal transition is older than the age. The {@code IS NOT NULL} predicate
   * lets the selection walk the partial index {@code idx_email_messages_terminal}; a row that is
   * still waiting or sending has no {@code terminal_at} and is never selected. Their content was
   * wiped at the terminal transition. Nothing references these rows. A row the email budget counts
   * (SENT, or FAILED or CANCELLED by {@link EmailMessageRepository#BUDGET_COUNTED_UNSENT}, the same
   * predicate as the budget's, core re-review N3) also stays until it is older than {@link
   * #SENT_EMAIL_MIN_AGE}, so the budget's rolling 31-day window never loses a row it counts
   * (decision D-E45). Placeholders: age in seconds, the floor in seconds, batch size.
   */
  private static final String PURGE_EMAIL_MESSAGES =
      """
      WITH doomed AS MATERIALIZED (
          SELECT m.id
          FROM email_messages m
          WHERE m.terminal_at IS NOT NULL
            AND m.terminal_at < statement_timestamp() - (? * interval '1 second')
            AND (NOT (m.state = 'SENT' OR (%s))
                 OR m.terminal_at < statement_timestamp() - (? * interval '1 second'))
          ORDER BY m.terminal_at
          LIMIT ?
          FOR UPDATE OF m SKIP LOCKED
      )
      DELETE FROM email_messages m
      WHERE m.id = ANY (ARRAY(SELECT d.id FROM doomed d))
      """
          .formatted(EmailMessageRepository.BUDGET_COUNTED_UNSENT);

  /**
   * The least age of a SENT email row before rule R11 deletes it, whatever {@code
   * email-message-age} says: the email budget's rolling window (31 days, {@code
   * EmailMessageRepository.MONTHLY_WINDOW}) plus a day for the clock difference between the
   * application, which writes {@code sent_at}, and the database, whose clock this rule uses.
   */
  public static final Duration SENT_EMAIL_MIN_AGE = Duration.ofDays(32);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate batchTransaction;

  public RetentionStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    batchTransaction = new TransactionTemplate(transactionManager);
    // Every batch commits on its own, even if a caller had a transaction open.
    batchTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    batchTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    batchTransaction.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
  }

  /** Rule R1's statement exactly as it is issued (for the plan test). */
  static String outboxPurgeStatement() {
    return PURGE_PUBLISHED_OUTBOX;
  }

  /** Rule R2's selection exactly as it is issued (for the plan test). */
  static String eventCandidateStatement() {
    return EVENT_CANDIDATES;
  }

  /** Rule R2's under-lock replay-audit re-check exactly as it is issued (for the plan test). */
  static String youngReplayAuditRecheckStatement() {
    return FIND_EVENTS_WITH_YOUNG_REPLAY_AUDIT;
  }

  /** Rule R4's selection exactly as it is issued (for the plan test). */
  static String endpointCandidateStatement() {
    return ENDPOINT_CANDIDATES;
  }

  /** Rule R1: deletes at most {@code batch} PUBLISHED outbox rows older than {@code age}. */
  public BatchResult purgePublishedOutbox(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() -> {
      int deleted = jdbc.update(PURGE_PUBLISHED_OUTBOX, seconds(age), batch);
      return BatchResult.single(RetentionTable.OUTBOX_MESSAGES, deleted);
    });
  }

  /**
   * Of the oldest {@code window} PUBLISHED outbox rows older than {@code age}, how many have no
   * fan-out and are therefore kept.
   */
  public int countPublishedWithoutFanout(Duration age, int window) {
    checkBatch(window);
    return inBatch(() ->
        jdbc.queryForObject(COUNT_PUBLISHED_WITHOUT_FANOUT, Integer.class, seconds(age), window));
  }

  /**
   * Rule R2: deletes the oldest events older than {@code retention} that nothing blocks, with their
   * replay-audit rows, attempts, cycles, deliveries, fan-out and outbox row, in that order and in
   * one transaction. At most {@link #MAX_EVENTS_PER_BATCH} events, and only as many of them as keep
   * the batch at {@code batch} deliveries (one event is always taken: an event has at most 1,000
   * deliveries, the fan-out cap).
   *
   * <p>After the deliveries are locked, the selected events are checked again for an active
   * delivery and for a replay-audit row younger than {@code auditAge}; either keeps the event.
   *
   * @return {@link BatchResult#selected()} counts the events selected; {@link
   *     BatchResult#raceBlocked()} the selected events that had gained an active delivery or a
   *     young replay-audit row by the time their deliveries were locked and are kept; {@link
   *     BatchResult#budgetTruncated()} whether the delivery budget left selected events for a later
   *     batch
   */
  public BatchResult purgeEvents(Duration retention, Duration auditAge, int batch) {
    checkBatch(batch);
    int limit = Math.min(batch, MAX_EVENTS_PER_BATCH);
    return inBatch(() -> {
      List<EventCandidate> candidates =
          jdbc.query(
              EVENT_CANDIDATES,
              (rs, row) ->
                  new EventCandidate(
                      rs.getObject("project_id", UUID.class),
                      rs.getObject("id", UUID.class),
                      rs.getLong("deliveries")),
              seconds(retention),
              seconds(auditAge),
              limit);
      if (candidates.isEmpty()) {
        return BatchResult.empty();
      }
      List<EventCandidate> doomed = withinDeliveryBudget(candidates, batch);
      Set<RowKey> kept = lockDeliveriesAndFindActive(doomed);
      kept.addAll(findEventsWithYoungReplayAudit(doomed, auditAge));
      List<EventCandidate> deletable =
          doomed.stream().filter(event -> !kept.contains(event.key())).toList();
      Map<RetentionTable, Integer> deleted = new EnumMap<>(RetentionTable.class);
      if (!deletable.isEmpty()) {
        SqlArrayValue projects = uuids(deletable.stream().map(EventCandidate::projectId));
        SqlArrayValue events = uuids(deletable.stream().map(EventCandidate::id));
        deleted.put(
            RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS,
            jdbc.update(DELETE_EVENT_REPLAY_AUDITS, projects, events));
        deleted.put(
            RetentionTable.DELIVERY_ATTEMPTS, jdbc.update(DELETE_EVENT_ATTEMPTS, projects, events));
        deleted.put(
            RetentionTable.DELIVERY_CYCLES, jdbc.update(DELETE_EVENT_CYCLES, projects, events));
        deleted.put(
            RetentionTable.DELIVERIES, jdbc.update(DELETE_EVENT_DELIVERIES, projects, events));
        deleted.put(
            RetentionTable.EVENT_FANOUTS, jdbc.update(DELETE_EVENT_FANOUTS, projects, events));
        deleted.put(
            RetentionTable.OUTBOX_MESSAGES, jdbc.update(DELETE_EVENT_OUTBOX, projects, events));
        deleted.put(RetentionTable.EVENTS, jdbc.update(DELETE_EVENTS, projects, events));
      }
      return new BatchResult(
          candidates.size(), deleted, kept.size(), doomed.size() < candidates.size());
    });
  }

  /**
   * The block reasons of the oldest {@code window} events older than {@code retention}: after a
   * complete purge these are the events that are kept.
   */
  public Map<BlockedReason, Integer> sampleBlockedEvents(
      Duration retention, Duration auditAge, int window) {
    checkBatch(window);
    return inBatch(() -> {
      Map<BlockedReason, Integer> reasons = new EnumMap<>(BlockedReason.class);
      // Placeholder order follows the text: the reason's audit age precedes the retention age.
      jdbc.query(
          SAMPLE_BLOCKED_EVENTS,
          rs -> {
            reasons.put(BlockedReason.ofCode(rs.getString("reason")), rs.getInt("events"));
          },
          seconds(auditAge),
          seconds(retention),
          window);
      return reasons;
    });
  }

  /** Rule R3: deletes at most {@code batch} subscriptions soft-deleted before {@code age}. */
  public BatchResult purgeDeletedSubscriptions(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.ENDPOINT_SUBSCRIPTIONS,
            jdbc.update(PURGE_DELETED_SUBSCRIPTIONS, seconds(age), batch)));
  }

  /**
   * Rule R4: deletes at most {@code batch} endpoints soft-deleted before {@code age} that no
   * delivery and no audit row references, with their subscriptions and dispatch control rows; the
   * signing-secret ciphertext leaves the database with the row.
   */
  public BatchResult purgeDeletedEndpoints(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() -> {
      List<RowKey> doomed =
          jdbc.query(
              ENDPOINT_CANDIDATES,
              (rs, row) ->
                  new RowKey(
                      rs.getObject("project_id", UUID.class), rs.getObject("id", UUID.class)),
              seconds(age),
              batch);
      if (doomed.isEmpty()) {
        return BatchResult.empty();
      }
      SqlArrayValue projects = uuids(doomed.stream().map(RowKey::projectId));
      SqlArrayValue endpoints = uuids(doomed.stream().map(RowKey::id));
      Map<RetentionTable, Integer> deleted = new EnumMap<>(RetentionTable.class);
      deleted.put(
          RetentionTable.ENDPOINT_SUBSCRIPTIONS,
          jdbc.update(DELETE_ENDPOINT_SUBSCRIPTIONS, endpoints));
      deleted.put(
          RetentionTable.ENDPOINT_DISPATCH_CONTROLS,
          jdbc.update(DELETE_ENDPOINT_CONTROLS, projects, endpoints));
      deleted.put(RetentionTable.ENDPOINTS, jdbc.update(DELETE_ENDPOINTS, projects, endpoints));
      return new BatchResult(doomed.size(), deleted, 0);
    });
  }

  /** Rule R5: deletes at most {@code batch} endpoint audit rows older than {@code age}. */
  public BatchResult purgeEndpointAuditEvents(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.ENDPOINT_AUDIT_EVENTS,
            jdbc.update(PURGE_ENDPOINT_AUDITS, seconds(age), batch)));
  }

  /** Rule R6: deletes at most {@code batch} replay-audit rows older than {@code age}. */
  public BatchResult purgeReplayAuditEvents(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.DELIVERY_REPLAY_AUDIT_EVENTS,
            jdbc.update(PURGE_REPLAY_AUDITS, seconds(age), batch)));
  }

  /**
   * Rule R7: deletes at most {@code batch} fan-out rejection records older than {@code age}. The
   * records reference no row and nothing references them; the rejected events themselves are
   * governed by rule R2.
   */
  public BatchResult purgeFanoutRejections(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.FANOUT_REJECTIONS,
            jdbc.update(PURGE_FANOUT_REJECTIONS, seconds(age), batch)));
  }

  /**
   * Rule R8: deletes at most {@code batch} organization audit rows older than {@code age}, in a
   * batch transaction that sets {@code hookrelay.audit_purge = 'on'} for itself, the only way past
   * the table's append-only trigger. Nothing references these rows.
   */
  public BatchResult purgeOrganizationAuditEvents(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() -> {
      jdbc.execute("SET LOCAL hookrelay.audit_purge = 'on'");
      return BatchResult.single(
          RetentionTable.ORGANIZATION_AUDIT_EVENTS,
          jdbc.update(PURGE_ORGANIZATION_AUDITS, seconds(age), batch));
    });
  }

  /**
   * Rule R9: deletes at most {@code batch} invitations accepted, revoked or expired more than
   * {@code age} ago (the job passes {@link #CLOSED_INVITATION_AGE}).
   */
  public BatchResult purgeClosedInvitations(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.ORGANIZATION_INVITATIONS,
            jdbc.update(PURGE_CLOSED_INVITATIONS, seconds(age), batch)));
  }

  /**
   * Rule R10: deletes at most {@code batch} request windows and at most {@code batch} action
   * windows that ended more than {@code age} ago (the job passes {@link
   * #EXPIRED_CONSOLE_LIMIT_AGE}), in one batch transaction. The batch counts as full when either
   * table filled it.
   */
  public BatchResult purgeExpiredConsoleLimits(Duration age, int batch) {
    checkBatch(batch);
    long seconds = seconds(age);
    return inBatch(() -> {
      int requests = jdbc.update(PURGE_EXPIRED_REQUEST_LIMITS, seconds, batch);
      int actions = jdbc.update(PURGE_EXPIRED_ACTION_LIMITS, seconds, batch);
      return new BatchResult(
          Math.max(requests, actions),
          Map.of(
              RetentionTable.CONSOLE_REQUEST_LIMITS,
              requests,
              RetentionTable.CONSOLE_ACTION_LIMITS,
              actions),
          0);
    });
  }

  /**
   * Rule R11: deletes at most {@code batch} terminal email rows whose terminal transition is older
   * than {@code age}. A waiting or sending row is never selected, whatever its age.
   */
  public BatchResult purgeEmailMessages(Duration age, int batch) {
    checkBatch(batch);
    return inBatch(() ->
        BatchResult.single(
            RetentionTable.EMAIL_MESSAGES,
            jdbc.update(PURGE_EMAIL_MESSAGES, seconds(age), seconds(SENT_EMAIL_MIN_AGE), batch)));
  }

  /** Rule R11's statement exactly as it is issued (for the plan test). */
  static String emailMessagePurgeStatement() {
    return PURGE_EMAIL_MESSAGES;
  }

  /** Rule R9's statement exactly as it is issued (for the plan test). */
  static String closedInvitationPurgeStatement() {
    return PURGE_CLOSED_INVITATIONS;
  }

  /** Rule R8's statement exactly as it is issued (for the plan test). */
  static String organizationAuditPurgeStatement() {
    return PURGE_ORGANIZATION_AUDITS;
  }

  /** Rule R7's statement exactly as it is issued (for the plan test). */
  static String fanoutRejectionPurgeStatement() {
    return PURGE_FANOUT_REJECTIONS;
  }

  /** Runs {@code work} in a batch transaction of its own with the lock and statement timeouts. */
  private <T> T inBatch(Supplier<T> work) {
    return batchTransaction.execute(status -> {
      jdbc.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
      jdbc.execute("SET LOCAL statement_timeout = '" + STATEMENT_TIMEOUT + "'");
      return work.get();
    });
  }

  /** The longest prefix whose deliveries fit {@code budget}; never empty. */
  private static List<EventCandidate> withinDeliveryBudget(
      List<EventCandidate> candidates, int budget) {
    List<EventCandidate> taken = new ArrayList<>(candidates.size());
    long deliveries = 0;
    for (EventCandidate candidate : candidates) {
      if (!taken.isEmpty() && deliveries + candidate.deliveries() > budget) {
        break;
      }
      taken.add(candidate);
      deliveries += candidate.deliveries();
    }
    return taken;
  }

  /**
   * Locks every delivery of {@code events} and returns the events with a delivery that is not
   * terminal. Replay refuses an event past the 30-day retention and nothing else reopens a terminal
   * delivery, so this is expected to be empty; it is checked under the lock instead of assumed.
   */
  private Set<RowKey> lockDeliveriesAndFindActive(List<EventCandidate> events) {
    Set<RowKey> active = new HashSet<>();
    jdbc.query(
        LOCK_EVENT_DELIVERIES,
        rs -> {
          if (!TERMINAL_STATUSES.contains(rs.getString("status"))) {
            active.add(
                new RowKey(
                    rs.getObject("project_id", UUID.class), rs.getObject("event_id", UUID.class)));
          }
        },
        uuids(events.stream().map(EventCandidate::projectId)),
        uuids(events.stream().map(EventCandidate::id)));
    return active;
  }

  /**
   * The events of {@code events} with a replay-audit row younger than {@code auditAge}, read under
   * the delivery locks {@link #lockDeliveriesAndFindActive} took in this transaction.
   */
  private Set<RowKey> findEventsWithYoungReplayAudit(
      List<EventCandidate> events, Duration auditAge) {
    return new HashSet<>(
        jdbc.query(
            FIND_EVENTS_WITH_YOUNG_REPLAY_AUDIT,
            (rs, row) ->
                new RowKey(
                    rs.getObject("project_id", UUID.class), rs.getObject("event_id", UUID.class)),
            uuids(events.stream().map(EventCandidate::projectId)),
            uuids(events.stream().map(EventCandidate::id)),
            seconds(auditAge)));
  }

  private static SqlArrayValue uuids(Stream<UUID> values) {
    return new SqlArrayValue("uuid", values.toArray());
  }

  /**
   * {@code age} in whole seconds for the SQL cutoffs, rounded up: a fractional age (for example
   * {@code 1500ms}) keeps rows up to a second longer rather than deleting them, or treating an
   * audit as old, before the configured age. Whole-second ages are unchanged.
   */
  static long seconds(Duration age) {
    long whole = age.toSeconds();
    return age.toNanosPart() == 0 ? whole : whole + 1;
  }

  private static void checkBatch(int batch) {
    if (batch < 1 || batch > RetentionProperties.MAX_BATCH_SIZE) {
      throw new IllegalArgumentException(
          "Retention batch must be from 1 to " + RetentionProperties.MAX_BATCH_SIZE);
    }
  }

  /**
   * What one batch did.
   *
   * @param selected rows (for the event and endpoint rules: events and endpoints) the selection
   *     returned; a batch with fewer than its limit was the last one
   * @param deleted rows deleted per table
   * @param raceBlocked selected events kept because they had an active delivery or a young
   *     replay-audit row under the lock
   * @param budgetTruncated whether the event rule's delivery budget left some selected events to a
   *     later batch, so a short selection does not mean the rule is done
   */
  public record BatchResult(
      int selected,
      Map<RetentionTable, Integer> deleted,
      int raceBlocked,
      boolean budgetTruncated) {

    public BatchResult {
      deleted = Map.copyOf(deleted);
    }

    /** A batch whose selection was not truncated by a delivery budget. */
    public BatchResult(int selected, Map<RetentionTable, Integer> deleted, int raceBlocked) {
      this(selected, deleted, raceBlocked, false);
    }

    static BatchResult empty() {
      return new BatchResult(0, Map.of(), 0);
    }

    static BatchResult single(RetentionTable table, int deleted) {
      return new BatchResult(deleted, Map.of(table, deleted), 0);
    }
  }

  /** A tenant-scoped row identity: an event or an endpoint and its project. */
  private record RowKey(UUID projectId, UUID id) {}

  private record EventCandidate(UUID projectId, UUID id, long deliveries) {
    RowKey key() {
      return new RowKey(projectId, id);
    }
  }
}
