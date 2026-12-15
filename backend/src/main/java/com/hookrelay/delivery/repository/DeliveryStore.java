package com.hookrelay.delivery.repository;

import static com.hookrelay.delivery.repository.DeliveryRowMappers.attempt;
import static com.hookrelay.delivery.repository.DeliveryRowMappers.cycle;
import static com.hookrelay.delivery.repository.DeliveryRowMappers.delivery;
import static com.hookrelay.delivery.repository.DeliveryRowMappers.instant;

import com.hookrelay.auth.Actor;
import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.UserActor;
import com.hookrelay.delivery.application.DeliveryMutationListener;
import com.hookrelay.delivery.application.DeliveryNotFoundException;
import com.hookrelay.delivery.application.EndpointDisabledException;
import com.hookrelay.delivery.application.InvalidDeliveryStateException;
import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.delivery.application.ReplayKeyConflictException;
import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.AttemptStart;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.ReplayResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scoped persistence primitives for deliveries, not a dispatcher or retry policy (ADR-017). No
 * method performs network I/O.
 *
 * <p>Claiming. {@link #claimBatch} runs three statements in one READ COMMITTED transaction: (1)
 * select the head delivery of every endpoint with due work, at most {@code perProjectBatch} per
 * project, oldest first, {@value #CANDIDATE_OVERSELECTION} times as many as the widest claim of the
 * fleet takes; (2) lock, in that order, the {@code endpoint_dispatch_controls} rows of the first
 * {@code free} candidates whose row no other transaction holds and whose endpoint has nothing in
 * flight ({@code FOR UPDATE SKIP LOCKED} with a {@code LIMIT}), which is the fleet-wide
 * per-endpoint exclusion; (3) claim the heads whose control row this transaction locked with one
 * fenced {@code UPDATE ... RETURNING}. Statement 3 is separate from statement 2 so that it runs
 * with a fresh snapshot and sees an {@code IN_PROGRESS} row that another instance committed after
 * statement 2 started; when it drops such rows from a statement 2 that was not short, statements 2
 * and 3 run again for the workers still free over the remaining candidates. The over-selection lets
 * a claim that runs at the same moment as other instances' claims take the next oldest candidates
 * instead of skipping the same ones and coming back empty, however few workers it has free
 * (remediation step R5.4b, finding F3). A claim with candidates commits without waiting for its WAL
 * flush ({@link #CLAIM_ASYNCHRONOUS_COMMIT}, which also states why that is safe).
 *
 * <p>Housekeeping. {@link #recoverExpiredLeases(int)} and {@link #expireHorizons(int)} process at
 * most one batch of rows per call, selected with {@code FOR UPDATE SKIP LOCKED}, so they never wait
 * for a worker and never take admission (they make no network call). The dispatcher calls them
 * until a batch is short.
 *
 * <p>Database clock (audit L-10). Every state-changing comparison of {@code lease_expires_at},
 * {@code cycle_deadline} or {@code next_attempt_at} uses PostgreSQL's clock, never the JVM's:
 * selections use {@code now()} or {@code statement_timestamp()}, fenced updates {@code
 * clock_timestamp()}, and Java fences compare against {@code clock_timestamp()} read in the same
 * transaction. The only exception is the read-only diagnostic {@link #listDue}, which compares
 * against the instant its caller passes. A retry time computed by the JVM that lies in the past is
 * clamped to the database clock and logged at WARN when it is more than five seconds behind. An
 * attempt's {@code completed_at} and a cycle's {@code terminal_at} are never written before their
 * {@code started_at} ({@code GREATEST(now, started_at)}): {@code clock_timestamp()} follows the
 * server's wall clock, which can step back while an attempt runs, and the tables' checks ({@code
 * ck_attempt_completion}, {@code terminal_at >= started_at} of {@code delivery_cycles}) would
 * otherwise reject the attempt's result.
 *
 * <p>Canonical lock order: {@code endpoint_dispatch_controls} rows (ascending {@code endpoint_id})
 * → {@code endpoints} → {@code deliveries} → {@code delivery_attempts} → {@code delivery_cycles}.
 * Claims never wait on a control row (they skip it) and never lock an {@code endpoints} row; they
 * take their control rows in candidate order rather than by {@code endpoint_id}, which is safe
 * because a {@code SKIP LOCKED} acquisition never waits and so cannot close a wait cycle (ADR-017,
 * R5.4b amendment). Every other single-row mutation locks exactly one {@code deliveries} row
 * ({@code FOR UPDATE}), checks its fences in Java against the database clock and then writes that
 * delivery's attempt and cycle rows; endpoint state is read without a lock. Housekeeping batches
 * lock their delivery rows with {@code SKIP LOCKED} and then write those rows' attempts and cycles;
 * endpoint reconciliation also share-locks each selected row's {@code endpoints} row with {@code
 * SKIP LOCKED} in the same statement, so it never waits and never writes a URL that a concurrent
 * edit superseded. An endpoint URL change or deletion waits for its endpoint's control row, then
 * for the {@code endpoints} row (its caller's lock), and then locks delivery rows with {@code SKIP
 * LOCKED}, so it never waits for a worker. A replay locks the delivery's {@code endpoints} row
 * {@code FOR SHARE}, then the delivery row {@code FOR UPDATE}, and then inserts the new cycle and
 * the audit row; it never takes a control row. The project-wide {@code project_dispatch_controls}
 * table is gone (V20).
 *
 * <p>Endpoint lifecycle (ADR-019). {@code destination_url} is the URL the delivery's current cycle
 * is sent to. An endpoint URL change locks the endpoint's control row ({@link
 * #lockEndpointDispatchControl}) and its {@code endpoints} row, then retargets the endpoint's
 * non-terminal deliveries in bounded {@code SKIP LOCKED} batches inside the same transaction
 * ({@link #retargetNonTerminalDeliveries}); {@link #reconcileStaleDestinations(int)} later fixes
 * rows that a concurrent fan-out or a held row lock left at an earlier URL. Neither touches status,
 * lease, budget or attempt columns. An endpoint deletion takes the same two locks, soft-deletes the
 * endpoint and cancels its queued deliveries in bounded {@code SKIP LOCKED} batches ({@link
 * #cancelQueuedDeliveriesForEndpoint}). It leaves {@code IN_PROGRESS} rows alone: {@link
 * #finishAttempt} records the attempt's real result and then cancels the delivery unless the
 * attempt succeeded. {@link #cancelQueuedDeliveriesOfDeletedEndpoints(int)} later cancels the
 * queued rows of recently deleted endpoints that the deletion did not reach.
 *
 * <p>Replay (ADR-020). {@link #replay} opens cycle {@code n + 1} of a {@code DEAD_LETTERED}
 * delivery: the idempotency decision, the new cycle, the delivery's transition and the single audit
 * row all happen under the delivery row lock in one transaction. Earlier cycles and attempts are
 * never rewritten.
 */
@Slf4j
@Repository
public class DeliveryStore {

  /** Most rows one claim may return; the dispatcher asks for at most its free workers. */
  static final int MAX_CLAIM_BATCH = 1000;

  /**
   * Statement 1 selects this many times the widest claim of the fleet as candidates (finding F3):
   * {@code widestClaim}, the most rows one claim of any instance takes, which the dispatcher passes
   * as its {@code max-concurrent-claims}. Statement 2 then locks only the first {@code free} of
   * them that it can. A claim racing up to three ({@code CANDIDATE_OVERSELECTION - 1}) other
   * instances' claims, which hold at most {@code widestClaim} control rows each, therefore still
   * fills its {@code free} workers while due work remains, also when it has one worker free and
   * they have all of theirs. The over-selection costs only the ranking of a few more heads: the
   * statement probes every active endpoint's head whatever its limit.
   */
  static final int CANDIDATE_OVERSELECTION = 4;

  /** Most endpoint control rows one {@link #ensureControlRows()} call inserts. */
  static final int CONTROL_HEAL_BATCH = 1000;

  /** Most rows one housekeeping batch processes. */
  public static final int MAX_HOUSEKEEPING_BATCH = 1000;

  /** A retry time further than this behind the database clock is logged as clock skew. */
  static final Duration CLOCK_SKEW_WARNING = Duration.ofSeconds(5);

  /** Reason code of a delivery whose lease expired before its attempt reported a result. */
  static final String LEASE_EXPIRED = DeliveryErrorCodes.LEASE_EXPIRED;

  /** Most rows one retarget statement of an endpoint URL change updates (ADR-019). */
  static final int RETARGET_BATCH = 500;

  /**
   * Most retarget statements one endpoint URL change runs, so one request updates at most {@code
   * RETARGET_BATCH x MAX_RETARGET_BATCHES} (10,000) deliveries; reconciliation retargets the rest.
   */
  static final int MAX_RETARGET_BATCHES = 20;

  /**
   * How far back {@link #reconcileStaleDestinations(int)} looks for endpoints whose URL changed, by
   * {@code endpoints.url_changed_at} (V16). A URL change retargets its endpoint's deliveries in its
   * own transaction; the rows it skipped, could not reach or that a concurrent fan-out wrote with
   * the earlier URL are fixed by the next lease-recovery ticks, every 5 s. Twenty-four hours is far
   * beyond that and keeps the sweep's cost proportional to recent URL changes rather than to the
   * queue or to other endpoint writes (secret rotation and re-encryption leave the column alone).
   */
  static final Duration RECONCILE_LOOKBACK = Duration.ofHours(24);

  /**
   * How long a claim handed back with {@code LEASE_BUDGET_EXHAUSTED} waits before it is due again
   * (capped at the cycle deadline). A hand-back means the worker's preparation took longer than the
   * preparation margin of {@code DeliveryTimingInvariants}, which in practice means the database or
   * its connection pool is slow. Due at once, the next poll (every 250 ms) would claim and prepare
   * the delivery again and add load exactly when the database is short of it; five seconds is 20
   * poll intervals, no longer than the shortest first retry the default schedule draws (a 10 s step
   * jittered to 5 to 15 s), and no attempt is spent while it waits.
   */
  public static final Duration LEASE_BUDGET_HAND_BACK_DELAY = Duration.ofSeconds(5);

  /** Most rows one cancellation statement of an endpoint deletion cancels (ADR-019). */
  public static final int CANCEL_BATCH = 500;

  /**
   * Most cancellation statements one endpoint deletion runs, so one request cancels at most {@code
   * CANCEL_BATCH x MAX_CANCEL_BATCHES} (10,000) deliveries; the deleted-endpoint sweep cancels the
   * rest.
   */
  public static final int MAX_CANCEL_BATCHES = 20;

  /**
   * How far back {@link #cancelQueuedDeliveriesOfDeletedEndpoints(int)} looks for deleted
   * endpoints, by {@code endpoints.deleted_at}. A deletion cancels its endpoint's queued deliveries
   * in its own transaction; the rows it skipped or could not reach, and the rows of a fan-out whose
   * snapshot predates the deletion (audit L-21), are cancelled by the next lease-recovery ticks,
   * every 5 s. Seven days is far beyond that and keeps the sweep's cost proportional to recent
   * deletions rather than to the queue. A queued row of an endpoint deleted longer ago, which needs
   * the sweep to have been stopped for that long, is dead-lettered by horizon expiry at its cycle
   * deadline with the same reason ({@code DEAD_LETTERED}, {@code ENDPOINT_DELETED}).
   */
  static final Duration DELETED_ENDPOINT_SWEEP_WINDOW = Duration.ofDays(7);

  /**
   * How long after its event was accepted a delivery may still run: no cycle deadline, of cycle 0
   * at fan-out ({@link FanoutStore}) or of a replayed cycle, lies later than {@code
   * events.created_at} plus this. The retention job never deletes an event younger than this
   * ({@code RetentionProperties}).
   */
  public static final Duration EVENT_RETENTION = Duration.ofDays(30);

  /** Replay of a delivery that is not {@code DEAD_LETTERED}. */
  static final String REPLAY_NOT_DEAD_LETTERED = "Only a dead-lettered delivery can be replayed";

  /** Replay once {@link #EVENT_RETENTION} has passed; no new cycle could have a future deadline. */
  static final String REPLAY_RETENTION_EXPIRED =
      "The delivery's event is older than the "
          + EVENT_RETENTION.toDays()
          + "-day retention window and cannot be replayed";

  /**
   * The dead-letter reason of queued work whose cycle deadline passed, from the endpoint row
   * aliased {@code e}: {@code ENDPOINT_DELETED} for a deleted endpoint, {@code
   * ENDPOINT_DISABLED_HORIZON_EXPIRED} for a disabled one, otherwise {@code RETRY_HORIZON_EXPIRED}
   * (ruling X-04). Shared by the batch and the single-row expiry.
   */
  private static final String HORIZON_REASON =
      """
      CASE WHEN e.deleted_at IS NOT NULL THEN 'ENDPOINT_DELETED' \
      WHEN NOT e.enabled THEN 'ENDPOINT_DISABLED_HORIZON_EXPIRED' \
      ELSE 'RETRY_HORIZON_EXPIRED' END\
      """;

  /**
   * Statement 1: the claim candidates. Package-private for the EXPLAIN plan test.
   *
   * <p>Parameters: saturated project ids ({@code uuid[]}, never null), {@code perProjectBatch},
   * {@code limit} ({@value #CANDIDATE_OVERSELECTION} x {@code widestClaim}). For every enabled,
   * nondeleted endpoint whose project is not saturated and that has no {@code IN_PROGRESS}
   * delivery, the lateral probe picks its head: the oldest delivery by {@code (next_attempt_at,
   * created_at, id)} that is due, inside its cycle deadline and below its attempt budget. The heads
   * are ranked per project, at most {@code perProjectBatch} per project survive, and the oldest
   * {@code limit} of those are returned, oldest first.
   *
   * <p>This is the specified {@code DISTINCT ON (endpoint_id)} selection written as a loose index
   * scan: every endpoint-level predicate (endpoint active, project not saturated, nothing in
   * flight) holds for all rows of one endpoint or for none, so applying it before the head probe
   * selects the same rows. The probe reads one {@code idx_deliveries_endpoint_due} entry per
   * endpoint instead of the whole due set (see {@code DeliveryClaimPlanIntegrationTest}). The
   * tenant predicate {@code h.project_id = e.project_id} sits outside the probe so that it cannot
   * steer the planner to a project-leading index.
   */
  static final String CLAIM_CANDIDATES =
      """
      WITH heads AS (
        SELECT h.project_id, h.endpoint_id, h.id, h.next_attempt_at, h.created_at
        FROM endpoints e
        CROSS JOIN LATERAL (
          SELECT d.project_id, d.endpoint_id, d.id, d.next_attempt_at, d.created_at
          FROM deliveries d
          WHERE d.endpoint_id = e.id
            AND d.status IN ('PENDING','RETRY_SCHEDULED')
            AND d.next_attempt_at <= now()
            AND d.cycle_deadline > now()
            AND d.cycle_attempt_count < d.max_attempts
          ORDER BY d.next_attempt_at, d.created_at, d.id
          LIMIT 1
        ) h
        WHERE e.enabled AND e.deleted_at IS NULL
          AND h.project_id = e.project_id
          AND NOT (e.project_id = ANY(?::uuid[]))
          AND NOT EXISTS (
            SELECT 1 FROM deliveries x
            WHERE x.project_id = e.project_id AND x.endpoint_id = e.id
              AND x.status = 'IN_PROGRESS')
      ), ranked AS (
        SELECT h.project_id, h.endpoint_id, h.id, h.next_attempt_at, h.created_at,
               row_number() OVER (PARTITION BY h.project_id
                                  ORDER BY h.next_attempt_at, h.created_at, h.id) AS project_rank
        FROM heads h
      )
      SELECT project_id, endpoint_id, id
      FROM ranked
      WHERE project_rank <= ?
      ORDER BY next_attempt_at, created_at, id
      LIMIT ?
      """;

  /** Statement 1 of the single-row claim: one {@code (project_id, id)}, same predicates. */
  private static final String CLAIM_CANDIDATE_ROW =
      """
      SELECT d.project_id, d.endpoint_id, d.id
      FROM deliveries d
      WHERE d.project_id = ? AND d.id = ?
        AND d.status IN ('PENDING','RETRY_SCHEDULED')
        AND d.next_attempt_at <= now()
        AND d.cycle_deadline > now()
        AND d.cycle_attempt_count < d.max_attempts
        AND NOT EXISTS (
          SELECT 1 FROM deliveries x
          WHERE x.project_id = d.project_id AND x.endpoint_id = d.endpoint_id
            AND x.status = 'IN_PROGRESS')
        AND EXISTS (
          SELECT 1 FROM endpoints e
          WHERE e.project_id = d.project_id AND e.id = d.endpoint_id
            AND e.enabled AND e.deleted_at IS NULL)
      """;

  /**
   * Statement 2: the fleet-wide per-endpoint exclusion. Package-private for the EXPLAIN plan test.
   *
   * <p>Parameters: the candidates' project ids, endpoint ids and delivery ids ({@code uuid[]}, in
   * candidate order) and {@code free}. Walks the candidates oldest first and locks the control rows
   * of the first {@code free} whose row no other transaction holds ({@code SKIP LOCKED} under a
   * {@code LIMIT}: a skipped row does not count towards it) and whose endpoint has nothing in
   * flight and candidate is still queued on this statement's fresh snapshot: an instance whose
   * claim committed since statement 1 has made those endpoints busy, and locking them would only
   * waste slots that statement 3 then drops. The locks last until commit. Candidate order instead
   * of {@code endpoint_id} order is safe because the statement never waits for a lock.
   */
  static final String LOCK_ENDPOINT_CONTROLS =
      """
      SELECT c.project_id, c.endpoint_id
      FROM unnest(?::uuid[], ?::uuid[], ?::uuid[])
        WITH ORDINALITY AS s(project_id, endpoint_id, delivery_id, candidate_rank)
      JOIN endpoint_dispatch_controls c
        ON c.project_id = s.project_id AND c.endpoint_id = s.endpoint_id
      WHERE NOT EXISTS (
          SELECT 1 FROM deliveries x
          WHERE x.project_id = s.project_id AND x.endpoint_id = s.endpoint_id
            AND x.status = 'IN_PROGRESS')
        AND EXISTS (
          SELECT 1 FROM deliveries d
          WHERE d.project_id = s.project_id AND d.id = s.delivery_id
            AND d.status IN ('PENDING','RETRY_SCHEDULED'))
      ORDER BY s.candidate_rank
      LIMIT ?
      FOR UPDATE OF c SKIP LOCKED
      """;

  /**
   * Run before statement 2 of a claim that has candidates and a transaction of its own: the claim
   * transaction's commit does not wait for its WAL to reach disk (remediation analysis of staging
   * game day 2, defect R9.2-GD2-ISOLATION, PR-4; ADR-017 amendment of 2026-12-15). One flush less
   * on the dispatch thread for every claim, which an endpoint's serial lane (one attempt in flight,
   * D-02) waits for between two attempts. {@code SET LOCAL} ends with the transaction, committed or
   * rolled back, so the pooled connection and every other transaction keep {@code
   * synchronous_commit = on}; a claim that joined a caller's transaction does not run it, so the
   * caller's commit stays synchronous.
   *
   * <p>Durability. A server crash within about three {@code wal_writer_delay} (600 ms by default)
   * of the commit can lose the claim; it never corrupts anything. A lost claim only loses a lease:
   * recovery leaves the row queued as before the claim, without the lease token, and the worker
   * that received the claim is fenced at {@link #startAttempt}, which requires that token. No
   * attempt can follow a claim that is not durable: {@code startAttempt} commits synchronously
   * before the worker sends the request, and PostgreSQL flushes its WAL in order, so that flush
   * also makes the earlier claim durable. Every other transaction that depends on a claim (start,
   * release, hand-back, finish) commits synchronously too.
   */
  static final String CLAIM_ASYNCHRONOUS_COMMIT = "SET LOCAL synchronous_commit = off";

  /**
   * Statement 3: the fenced claim. A fresh READ COMMITTED snapshot re-checks every predicate of
   * statement 1, including "nothing in flight for this endpoint", for exactly the {@code
   * (project_id, id)} pairs whose endpoint control row this transaction locked.
   */
  private static final String CLAIM_UPDATE =
      """
      UPDATE deliveries d
      SET status = 'IN_PROGRESS', next_attempt_at = NULL, lease_owner = ?,
          lease_token = gen_random_uuid(),
          lease_expires_at = clock_timestamp() + (?::bigint * interval '1 second'),
          updated_at = clock_timestamp()
      FROM unnest(?::uuid[], ?::uuid[]) AS s(project_id, id)
      WHERE d.project_id = s.project_id AND d.id = s.id
        AND d.status IN ('PENDING','RETRY_SCHEDULED')
        AND d.next_attempt_at <= now()
        AND d.cycle_deadline > now()
        AND d.cycle_attempt_count < d.max_attempts
        AND NOT EXISTS (
          SELECT 1 FROM deliveries x
          WHERE x.project_id = d.project_id AND x.endpoint_id = d.endpoint_id
            AND x.status = 'IN_PROGRESS')
        AND EXISTS (
          SELECT 1 FROM endpoints e
          WHERE e.project_id = d.project_id AND e.id = d.endpoint_id
            AND e.enabled AND e.deleted_at IS NULL)
      RETURNING d.*
      """;

  /**
   * Lease recovery, statement A: locks up to {@code ?} {@code IN_PROGRESS} rows whose lease has
   * expired, oldest lease first, skipping rows another transaction holds (a worker finishing or
   * releasing its claim). The selection compares against {@code statement_timestamp()}, a stable
   * database timestamp that the lease-expiry index can use as a scan bound; a lease that expires
   * while the statement runs is recovered by the next batch.
   */
  private static final String RECOVERY_CANDIDATES =
      """
      SELECT project_id, id, lease_token, cycle_attempt_count, max_attempts, cycle_deadline
      FROM deliveries
      WHERE status = 'IN_PROGRESS' AND lease_expires_at <= statement_timestamp()
      ORDER BY lease_expires_at, id
      LIMIT ?
      FOR UPDATE SKIP LOCKED
      """;

  /**
   * Lease recovery, statement B: the {@code STARTED} attempt of each recovered claim becomes {@code
   * UNKNOWN}/{@code LEASE_EXPIRED}. Fenced on the claim's own lease token, so an attempt of an
   * earlier claim, or one that already reported a result, is never overwritten.
   */
  private static final String RECOVERY_ATTEMPTS =
      """
      UPDATE delivery_attempts a
      SET outcome = 'UNKNOWN', error_code = 'LEASE_EXPIRED',
          completed_at = GREATEST(clock_timestamp(), a.started_at)
      FROM unnest(?::uuid[], ?::uuid[], ?::uuid[]) AS u(project_id, delivery_id, lease_token)
      WHERE a.project_id = u.project_id AND a.delivery_id = u.delivery_id
        AND a.lease_token = u.lease_token AND a.outcome = 'STARTED'
      """;

  /**
   * Lease recovery, statement C: the fenced transition. Each row moves to its target, with its
   * reason ({@code LEASE_EXPIRED} for a retry, {@code RETRY_EXHAUSTED} or {@code
   * RETRY_HORIZON_EXPIRED} for a dead letter), only while it is still {@code IN_PROGRESS} under the
   * same lease token and its lease has expired by {@code clock_timestamp()}. A retry is due no
   * earlier than the database clock and no later than the cycle deadline ({@code ck_delivery_due}).
   */
  private static final String RECOVERY_TRANSITION =
      """
      UPDATE deliveries d
      SET status = u.target,
          next_attempt_at = CASE WHEN u.target = 'RETRY_SCHEDULED'
                                 THEN LEAST(GREATEST(u.retry_at, clock_timestamp()), d.cycle_deadline)
                            END,
          terminal_at = CASE WHEN u.target = 'DEAD_LETTERED' THEN clock_timestamp() END,
          last_error_code = u.reason,
          lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL,
          updated_at = clock_timestamp()
      FROM unnest(?::uuid[], ?::uuid[], ?::uuid[], ?::text[], ?::timestamptz[], ?::text[])
             AS u(project_id, id, lease_token, target, retry_at, reason)
      WHERE d.project_id = u.project_id AND d.id = u.id
        AND d.status = 'IN_PROGRESS' AND d.lease_token = u.lease_token
        AND d.lease_expires_at <= clock_timestamp()
      RETURNING d.project_id, d.id, d.cycle_number, d.status, d.terminal_at
      """;

  /**
   * Lease recovery, statement D: closes the current cycle of each dead-lettered row with the
   * delivery's own terminal time.
   */
  private static final String RECOVERY_CLOSE_CYCLES =
      """
      UPDATE delivery_cycles c
      SET terminal_status = 'DEAD_LETTERED', terminal_at = GREATEST(u.terminal_at, c.started_at)
      FROM unnest(?::uuid[], ?::uuid[], ?::integer[], ?::timestamptz[])
             AS u(project_id, delivery_id, cycle_number, terminal_at)
      WHERE c.project_id = u.project_id AND c.delivery_id = u.delivery_id
        AND c.cycle_number = u.cycle_number AND c.terminal_status IS NULL
      """;

  /**
   * Horizon expiry as one data-modifying statement. {@code due} locks up to {@code ?} queued rows
   * whose cycle deadline has passed, earliest deadline first, skipping locked rows, and derives
   * each row's reason from its endpoint (read, not locked); {@code expired} dead-letters them,
   * re-checking status and deadline against {@code clock_timestamp()}; {@code closed} closes their
   * current cycle with the delivery's terminal time. Returns the number of rows expired and, of
   * those, the number per reason (the three outcomes of the endpoint-derived reason). As in
   * statement A, the selection uses {@code statement_timestamp()} so that the cycle-deadline index
   * bounds the scan: with {@code clock_timestamp()}, a volatile function, PostgreSQL 18.7 read
   * every queued row on each tick that found nothing to expire.
   */
  static final String EXPIRE_HORIZONS =
      """
      WITH due AS (
        SELECT d.project_id, d.id, d.cycle_number, %s AS reason
        FROM deliveries d
        JOIN endpoints e ON e.project_id = d.project_id AND e.id = d.endpoint_id
        WHERE d.status IN ('PENDING','RETRY_SCHEDULED') AND d.cycle_deadline <= statement_timestamp()
        ORDER BY d.cycle_deadline, d.id
        LIMIT ?
        FOR UPDATE OF d SKIP LOCKED
      ), expired AS (
        UPDATE deliveries d
        SET status = 'DEAD_LETTERED', next_attempt_at = NULL, terminal_at = clock_timestamp(),
            last_error_code = due.reason, updated_at = clock_timestamp()
        FROM due
        WHERE d.project_id = due.project_id AND d.id = due.id
          AND d.status IN ('PENDING','RETRY_SCHEDULED') AND d.cycle_deadline <= clock_timestamp()
        RETURNING d.project_id, d.id, d.cycle_number, d.terminal_at, d.last_error_code
      ), closed AS (
        UPDATE delivery_cycles c
        SET terminal_status = 'DEAD_LETTERED', terminal_at = GREATEST(expired.terminal_at, c.started_at)
        FROM expired
        WHERE c.project_id = expired.project_id AND c.delivery_id = expired.id
          AND c.cycle_number = expired.cycle_number AND c.terminal_status IS NULL
      )
      SELECT count(*) AS expired,
        count(*) FILTER (WHERE last_error_code = 'ENDPOINT_DELETED') AS endpoint_deleted,
        count(*) FILTER (WHERE last_error_code = 'ENDPOINT_DISABLED_HORIZON_EXPIRED')
          AS endpoint_disabled,
        count(*) FILTER (WHERE last_error_code = 'RETRY_HORIZON_EXPIRED') AS retry_horizon
      FROM expired
      """
          .formatted(HORIZON_REASON);

  /** The queue statistics' counts saturate above this value ({@link #queueStatistics()}). */
  public static final int QUEUE_COUNT_CAP = 100_000;

  /**
   * The delivery queue statistics as one read-only statement of scalar sub-selects ({@link
   * #queueStatistics()}, remediation step R6.1). Package-private for the EXPLAIN plan test. It has
   * no parameter: the cap is a server constant. Every count saturates at {@value #QUEUE_COUNT_CAP}
   * + 1, so a sample costs at most that many index entries per count, and every sub-select reads a
   * partial index, never the table's history:
   *
   * <ul>
   *   <li>{@code queued}: {@code PENDING} and {@code RETRY_SCHEDULED} rows, through one of their
   *       partial indexes;
   *   <li>{@code due} and {@code oldest_due_age_seconds}: the queued rows of active endpoints whose
   *       next attempt is due, through one {@code idx_deliveries_endpoint_due} probe per active
   *       endpoint, the claim's own access path (a disabled endpoint's rows wait for horizon expiry
   *       by design and are not dispatch lag); the {@code LIMIT} inside the {@code LATERAL} keeps
   *       PostgreSQL from flattening it into a join over the queue;
   *   <li>{@code in_progress}: through an {@code IN_PROGRESS} partial index;
   *   <li>{@code dead_lettered} and {@code oldest_dead_lettered_age_seconds}: through {@code
   *       idx_deliveries_dead_lettered} (V24), whose first entry is the oldest {@code terminal_at}.
   * </ul>
   *
   * <p>The due predicate and the ages use {@code statement_timestamp()}: a stable database time
   * (decision D-03), usable as an index bound, which {@code clock_timestamp()} is not (R3.3). An
   * age is 0 when nothing qualifies.
   */
  static final String QUEUE_STATISTICS =
      """
      SELECT
        (SELECT count(*) FROM (
            SELECT 1 FROM deliveries WHERE status IN ('PENDING','RETRY_SCHEDULED') LIMIT %1$d) q)
            AS queued,
        (SELECT count(*) FROM (
            SELECT 1 FROM endpoints e
            CROSS JOIN LATERAL (
              SELECT d.project_id FROM deliveries d
              WHERE d.endpoint_id = e.id AND d.status IN ('PENDING','RETRY_SCHEDULED')
                AND d.next_attempt_at <= statement_timestamp()
              LIMIT %1$d) h
            WHERE e.enabled AND e.deleted_at IS NULL AND h.project_id = e.project_id
            LIMIT %1$d) due) AS due,
        (SELECT GREATEST(0, COALESCE(
                extract(epoch FROM statement_timestamp() - min(h.next_attempt_at)), 0))
            FROM endpoints e
            CROSS JOIN LATERAL (
              SELECT d.project_id, d.next_attempt_at FROM deliveries d
              WHERE d.endpoint_id = e.id AND d.status IN ('PENDING','RETRY_SCHEDULED')
              ORDER BY d.next_attempt_at
              LIMIT 1) h
            WHERE e.enabled AND e.deleted_at IS NULL AND h.project_id = e.project_id)
            AS oldest_due_age_seconds,
        (SELECT count(*) FROM (
            SELECT 1 FROM deliveries WHERE status = 'IN_PROGRESS' LIMIT %1$d) i) AS in_progress,
        (SELECT count(*) FROM (
            SELECT 1 FROM deliveries WHERE status = 'DEAD_LETTERED' LIMIT %1$d) x)
            AS dead_lettered,
        (SELECT GREATEST(0, COALESCE(
                extract(epoch FROM statement_timestamp() - min(terminal_at)), 0))
            FROM deliveries WHERE status = 'DEAD_LETTERED') AS oldest_dead_lettered_age_seconds,
        extract(epoch FROM statement_timestamp()) AS sampled_at_epoch_seconds
      """
          .formatted(QUEUE_COUNT_CAP + 1);

  /** The single-row expiry's reason: a non-locking read of the delivery's endpoint. */
  private static final String HORIZON_REASON_ROW =
      "SELECT %s FROM endpoints e WHERE e.project_id = ? AND e.id = ?".formatted(HORIZON_REASON);

  /**
   * Creates the control row of one endpoint of the project when it is missing (an endpoint that has
   * had no fan-out yet). {@code ON CONFLICT DO NOTHING} locks no existing row.
   */
  private static final String INSERT_ENDPOINT_CONTROL =
      """
      INSERT INTO endpoint_dispatch_controls(project_id, endpoint_id)
      SELECT project_id, id FROM endpoints WHERE project_id = ? AND id = ?
      ON CONFLICT DO NOTHING
      """;

  /**
   * Locks one endpoint's control row, waiting for a claim or another endpoint mutation that holds
   * it. Unlike a claim, an endpoint mutation waits: it is the first lock of its transaction.
   */
  private static final String LOCK_ENDPOINT_CONTROL =
      """
      SELECT endpoint_id FROM endpoint_dispatch_controls
      WHERE project_id = ? AND endpoint_id = ?
      FOR UPDATE
      """;

  /**
   * One retarget batch of an endpoint URL change. Parameters: project id, endpoint id, new URL,
   * batch size, new URL, project id. Locks up to the batch size of the endpoint's non-terminal
   * deliveries that do not point at the new URL yet, in id order on {@code
   * idx_deliveries_endpoint_active}, skipping rows another transaction holds (a worker recording a
   * result), and sets only {@code destination_url} and {@code updated_at}. {@code IN_PROGRESS} rows
   * are included: the running attempt already holds its URL in memory and its result never reads
   * the column, and a row that then becomes {@code RETRY_SCHEDULED} must carry the new URL.
   */
  static final String RETARGET =
      """
      WITH batch AS (
        SELECT id FROM deliveries
        WHERE project_id = ? AND endpoint_id = ?
          AND status IN ('PENDING','RETRY_SCHEDULED','IN_PROGRESS') AND destination_url <> ?
        ORDER BY id
        LIMIT ?
        FOR UPDATE SKIP LOCKED
      )
      UPDATE deliveries d SET destination_url = ?, updated_at = clock_timestamp()
      FROM batch
      WHERE d.project_id = ? AND d.id = batch.id
      """;

  /**
   * Reconciliation of stale destinations, one batch; its one parameter is the batch size. Driven
   * from the endpoints whose URL changed within {@link #RECONCILE_LOOKBACK} ({@code
   * url_changed_at}, compared with the stable {@code statement_timestamp()}), it locks up to the
   * batch size of their non-terminal deliveries whose {@code destination_url} differs from the
   * endpoint's current URL and copies the endpoint's URL. Deleted endpoints and terminal rows are
   * never touched.
   *
   * <p>Never a superseded URL (ADR-019, CodeRabbit PR #26 M1). Each selected row also locks its
   * endpoint row {@code FOR SHARE}; both locks are {@code SKIP LOCKED}. An endpoint mutation holds
   * its {@code endpoints} row {@code FOR NO KEY UPDATE} until it commits, so while a URL change is
   * in flight its endpoint's rows are skipped (the change retargets them, or the next tick does). A
   * URL change that commits after this statement's snapshot is seen through PostgreSQL's re-check
   * of the locked row's newest version, so the newer URL is written. A URL change that arrives
   * while the statement holds the share lock waits for it (milliseconds), then retargets the row
   * this statement wrote. The statement itself never waits, so it cannot take part in a deadlock
   * even though it locks {@code deliveries} and {@code endpoints} rows in one step; replay's {@code
   * FOR SHARE} and fan-out's foreign-key {@code FOR KEY SHARE} on the endpoint row do not conflict.
   *
   * <p>The lookback is a server constant written into the SQL text, so that a generic plan can
   * still estimate how few endpoint URLs changed recently and read them through {@code
   * idx_endpoints_url_changed_at} (V16). Package-private for the EXPLAIN plan test.
   */
  static final String RECONCILE_STALE_DESTINATIONS =
      """
      WITH batch AS (
        SELECT d.project_id, d.id, e.url
        FROM endpoints e
        JOIN deliveries d ON d.project_id = e.project_id AND d.endpoint_id = e.id
        WHERE e.url_changed_at >= statement_timestamp() - interval '%d seconds'
          AND e.deleted_at IS NULL
          AND d.status IN ('PENDING','RETRY_SCHEDULED','IN_PROGRESS')
          AND d.destination_url <> e.url
        ORDER BY d.id
        LIMIT ?
        FOR UPDATE OF d SKIP LOCKED
        FOR SHARE OF e SKIP LOCKED
      )
      UPDATE deliveries d SET destination_url = batch.url, updated_at = clock_timestamp()
      FROM batch
      WHERE d.project_id = batch.project_id AND d.id = batch.id
      """
          .formatted(RECONCILE_LOOKBACK.toSeconds());

  /**
   * Cancels the rows that a preceding CTE {@code batch(project_id, id)} locked; its one format
   * argument is the reason, a JDBC placeholder or a SQL literal. {@code cancelled} moves each row
   * that is still queued to {@code CANCELLED}, clearing its due time (and the lease columns, which
   * a queued row never holds); {@code closed} closes its current cycle with the delivery's terminal
   * time. That time is the statement's database timestamp, or the cycle's start if a cycle
   * committed by a racing fan-out started after this statement did (the cycle CHECK requires {@code
   * terminal_at >= started_at}); no JVM time is written. Returns the number of rows cancelled.
   */
  private static final String CANCEL_LOCKED_BATCH =
      """
      cancelled AS (
        UPDATE deliveries d
        SET status = 'CANCELLED', next_attempt_at = NULL,
            terminal_at = GREATEST(statement_timestamp(), d.cycle_started_at),
            last_error_code = %s, lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL,
            updated_at = statement_timestamp()
        FROM batch
        WHERE d.project_id = batch.project_id AND d.id = batch.id
          AND d.status IN ('PENDING','RETRY_SCHEDULED')
        RETURNING d.project_id, d.id, d.cycle_number, d.terminal_at
      ), closed AS (
        UPDATE delivery_cycles c
        SET terminal_status = 'CANCELLED', terminal_at = cancelled.terminal_at
        FROM cancelled
        WHERE c.project_id = cancelled.project_id AND c.delivery_id = cancelled.id
          AND c.cycle_number = cancelled.cycle_number AND c.terminal_status IS NULL
      )
      SELECT count(*) FROM cancelled
      """;

  /**
   * One cancellation batch of an endpoint deletion. Parameters: project id, endpoint id, batch
   * size, reason. Locks up to the batch size of the endpoint's queued deliveries in id order on
   * {@code idx_deliveries_endpoint_active}, skipping rows another transaction holds (a housekeeping
   * or reconciliation batch), and cancels them ({@link #CANCEL_LOCKED_BATCH}). {@code IN_PROGRESS}
   * rows are never selected, so a running attempt and its {@code STARTED} row are not touched.
   */
  private static final String CANCEL_ENDPOINT_QUEUED =
      """
      WITH batch AS (
        SELECT project_id, id FROM deliveries
        WHERE project_id = ? AND endpoint_id = ? AND status IN ('PENDING','RETRY_SCHEDULED')
        ORDER BY id
        LIMIT ?
        FOR UPDATE SKIP LOCKED
      ), \
      """
          + CANCEL_LOCKED_BATCH.formatted("?");

  /**
   * The deleted-endpoint sweep, one batch; both parameters are the batch size. Driven from the
   * endpoints deleted within {@link #DELETED_ENDPOINT_SWEEP_WINDOW} ({@code deleted_at}, compared
   * with the stable {@code statement_timestamp()}), it locks up to the batch size of their queued
   * deliveries, skipping rows another transaction holds, and cancels them with {@code
   * ENDPOINT_DELETED} ({@link #CANCEL_LOCKED_BATCH}). The endpoint row is read, not locked, so the
   * lock footprint is delivery rows only (ADR-017). The window is a server constant written into
   * the SQL text, so that a generic plan can still estimate how few endpoints were deleted
   * recently. Package-private for the EXPLAIN plan test.
   *
   * <p>The deliveries are probed per deleted endpoint in a {@code LATERAL} subquery (id order on
   * {@code idx_deliveries_endpoint_active}, its own limit and row locks), which the planner cannot
   * flatten. A plain join ordered by {@code d.id} lets the planner walk {@code deliveries_pkey}
   * instead whenever it expects many queued rows of deleted endpoints: with 30% of 2,000 endpoints
   * deleted in the window and nothing left to cancel, PostgreSQL 18.7 read all 500,000 deliveries
   * on every tick (230 ms), while this form probed the 610 deleted endpoints (7 to 11 ms).
   */
  static final String CANCEL_DELETED_ENDPOINTS_QUEUED =
      """
      WITH batch AS (
        SELECT q.project_id, q.id
        FROM endpoints e
        CROSS JOIN LATERAL (
          SELECT d.project_id, d.id
          FROM deliveries d
          WHERE d.project_id = e.project_id AND d.endpoint_id = e.id
            AND d.status IN ('PENDING','RETRY_SCHEDULED')
          ORDER BY d.id
          LIMIT ?
          FOR UPDATE OF d SKIP LOCKED
        ) q
        WHERE e.deleted_at IS NOT NULL
          AND e.deleted_at >= statement_timestamp() - interval '%d seconds'
        LIMIT ?
      ), \
      """
              .formatted(DELETED_ENDPOINT_SWEEP_WINDOW.toSeconds())
          + CANCEL_LOCKED_BATCH.formatted("'" + DeliveryErrorCodes.ENDPOINT_DELETED + "'");

  /**
   * Moves one locked delivery to its next state and clears the lease. Package-private for the
   * fencing test. Parameters: next status, due time, terminal time, error code, update time,
   * project id, delivery id, expected current status, then the fencing lease token twice. Worker
   * paths pass their lease token, so a stale token matches no row; housekeeping and cancellation
   * pass {@code null}, which disables only the token predicate.
   */
  static final String TRANSITION =
      """
      UPDATE deliveries SET status=?, next_attempt_at=?, terminal_at=?, last_error_code=?,
        lease_owner=NULL,lease_token=NULL,lease_expires_at=NULL,updated_at=?
      WHERE project_id=? AND id=? AND status=?
        AND (lease_token = ?::uuid OR ?::uuid IS NULL)
      """;

  /**
   * The first lock of a replay: the delivery's {@code endpoints} row {@code FOR SHARE}, which
   * endpoint mutations ({@code FOR NO KEY UPDATE}) wait for and which concurrent replays share. The
   * delivery is found through its {@code endpoint_id}, which never changes, and is not locked by
   * this statement. Parameters: project id, project id, delivery id.
   */
  private static final String LOCK_REPLAY_ENDPOINT =
      """
      SELECT e.url, e.enabled, e.deleted_at IS NOT NULL AS deleted
      FROM endpoints e
      WHERE e.project_id = ?
        AND e.id = (SELECT d.endpoint_id FROM deliveries d WHERE d.project_id = ? AND d.id = ?)
      FOR SHARE OF e
      """;

  /** The cycle a replay key of one delivery opened (per-delivery key scope, V14). */
  private static final String FIND_REPLAY_CYCLE =
      """
      SELECT cycle_number, replay_fingerprint, started_at FROM delivery_cycles
      WHERE project_id = ? AND delivery_id = ? AND replay_key = ?
      """;

  /**
   * The new cycle of a replay. Exactly one of {@code actor_api_key_id} and {@code actor_user_id} is
   * bound ({@link ActorColumns}), as {@code ck_cycle_replay_fields} requires (V32, step A.5).
   */
  private static final String INSERT_REPLAY_CYCLE =
      """
      INSERT INTO delivery_cycles(project_id, delivery_id, cycle_number, started_at, deadline,
          policy_version, max_attempts, replay_key, replay_fingerprint, actor_api_key_id,
          actor_user_id, reason)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
      """;

  /**
   * Moves the locked dead-lettered delivery into its new cycle. Fenced on the status and the cycle
   * number read under the row lock; a dead-lettered row holds no lease, so the lease columns are
   * already null.
   */
  private static final String REPLAY_TRANSITION =
      """
      UPDATE deliveries SET status = 'PENDING', cycle_number = ?, cycle_attempt_count = 0,
        next_attempt_at = ?, cycle_started_at = ?, cycle_deadline = ?, policy_version = ?,
        max_attempts = ?, destination_url = ?, terminal_at = NULL, last_error_code = NULL,
        updated_at = clock_timestamp()
      WHERE project_id = ? AND id = ? AND status = 'DEAD_LETTERED' AND cycle_number = ?
      """;

  /** The replay's audit row; one actor column, as {@code ck_replay_audit_one_actor} requires. */
  private static final String INSERT_REPLAY_AUDIT =
      """
      INSERT INTO delivery_replay_audit_events(id, project_id, delivery_id, previous_cycle_number,
          new_cycle_number, actor_api_key_id, actor_user_id, replay_fingerprint, action, created_at)
      VALUES (?,?,?,?,?,?,?,?,'REPLAYED',?)
      """;

  /** The statuses a claim moves to {@code IN_PROGRESS}; checked against the domain rules. */
  private static final List<DeliveryStatus> CLAIMABLE =
      List.of(DeliveryStatus.PENDING, DeliveryStatus.RETRY_SCHEDULED);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final RetryScheduler retryScheduler;
  private final DeliveryMutationListener mutationListener;

  /**
   * The store with its mutation listener: {@code organization}'s console audit when the console is
   * enabled, otherwise {@link NoOpDeliveryMutationListener} (step A.6 of {@code
   * docs/AUTH_PLAN.md}). Only {@link #replay} calls it. The only constructor, so no caller can drop
   * the listener by accident; tests and harnesses pass the no-op listener explicitly.
   */
  public DeliveryStore(
      JdbcTemplate jdbc,
      TransactionTemplate transactions,
      RetryScheduler retryScheduler,
      DeliveryMutationListener mutationListener) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.retryScheduler = retryScheduler;
    this.mutationListener = mutationListener;
  }

  public Optional<Delivery> find(UUID projectId, UUID id) {
    return jdbc
        .query(
            "SELECT * FROM deliveries WHERE project_id = ? AND id = ?",
            (rs, row) -> delivery(rs),
            projectId,
            id)
        .stream()
        .findFirst();
  }

  public List<Delivery> list(UUID projectId, int limit, long offset) {
    checkPage(limit, offset);
    return jdbc.query(
        """
        SELECT * FROM deliveries WHERE project_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?
        """,
        (rs, row) -> delivery(rs),
        projectId,
        limit,
        offset);
  }

  /**
   * Read-only diagnostic: deliveries that are PENDING or RETRY_SCHEDULED, due at {@code now},
   * inside their cycle deadline, below their attempt budget and on an active endpoint, oldest
   * first. This is not a claim path and is not fair across tenants; the dispatcher claims with
   * {@link #claimBatch}.
   */
  public List<Delivery> listDue(Instant now, int limit) {
    if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid limit");
    return jdbc.query(
        """
        SELECT * FROM deliveries
        WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
          AND next_attempt_at IS NOT NULL
          AND next_attempt_at <= ?
          AND cycle_deadline > ?
          AND cycle_attempt_count < max_attempts
          AND lease_owner IS NULL
          AND EXISTS (
            SELECT 1 FROM endpoints e
            WHERE e.id = deliveries.endpoint_id
              AND e.project_id = deliveries.project_id
              AND e.enabled AND e.deleted_at IS NULL
          )
        ORDER BY next_attempt_at ASC, created_at ASC, id ASC
        LIMIT ?
        """,
        (rs, row) -> delivery(rs),
        Timestamp.from(now),
        Timestamp.from(now),
        limit);
  }

  public List<DeliveryAttempt> attempts(UUID projectId, UUID id, int limit, long offset) {
    checkPage(limit, offset);
    return jdbc.query(
        """
        SELECT * FROM delivery_attempts WHERE project_id = ? AND delivery_id = ?
        ORDER BY attempt_number LIMIT ? OFFSET ?
        """,
        (rs, row) -> attempt(rs),
        projectId,
        id,
        limit,
        offset);
  }

  public List<DeliveryCycle> cycles(UUID projectId, UUID id, int limit, long offset) {
    checkPage(limit, offset);
    return jdbc.query(
        """
        SELECT * FROM delivery_cycles WHERE project_id = ? AND delivery_id = ?
        ORDER BY cycle_number LIMIT ? OFFSET ?
        """,
        (rs, row) -> cycle(rs),
        projectId,
        id,
        limit,
        offset);
  }

  // ==================== CLAIMING ====================

  /**
   * Claims up to {@code free} due deliveries fairly across tenants and returns them {@code
   * IN_PROGRESS} under fresh lease tokens, oldest first.
   *
   * <p>At most one delivery per endpoint is in flight fleet-wide, and an endpoint's deliveries are
   * claimed in due order (its head first). At most {@code perProjectBatch} deliveries of one
   * project are returned. Projects in {@code saturatedProjects} (the caller's approximate,
   * per-instance admission view) are skipped. Endpoints whose control row another transaction holds
   * are skipped for this call; the call never waits for them. Statement 1 over-selects {@value
   * #CANDIDATE_OVERSELECTION} x {@code widestClaim} candidates, so that claims of other instances
   * running at the same moment do not leave this one empty (finding F3).
   *
   * @param owner lease owner written to the rows, {@code [A-Za-z0-9._:-]{1,80}}
   * @param lease lease length, whole seconds from 1 s to 5 min
   * @param free most rows to claim, 1 to {@value #MAX_CLAIM_BATCH}
   * @param perProjectBatch most rows of one project, 1 to {@value #MAX_CLAIM_BATCH}
   * @param saturatedProjects projects to skip; may be empty, never null
   * @param widestClaim the most rows one claim of any instance takes ({@code
   *     max-concurrent-claims}, configured alike across the fleet), {@code free} to {@value
   *     #MAX_CLAIM_BATCH}
   */
  public List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects,
      int widestClaim) {
    return claim(
        owner, lease, free, perProjectBatch, saturatedProjects, widestClaim, () -> {}, () -> {});
  }

  /**
   * {@link #claimBatch(String, Duration, int, int, Collection, int)} for a fleet whose widest claim
   * takes {@code free} rows.
   */
  public List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects) {
    return claimBatch(owner, lease, free, perProjectBatch, saturatedProjects, free);
  }

  /**
   * {@link #claimBatch(String, Duration, int, int, Collection)} with a test hook that runs inside
   * the claim transaction after statement 1 and before statement 2. Tests only; production code
   * calls the public overloads.
   */
  List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects,
      Runnable afterCandidates) {
    return claim(
        owner, lease, free, perProjectBatch, saturatedProjects, free, afterCandidates, () -> {});
  }

  /**
   * {@link #claimBatch(String, Duration, int, int, Collection, Runnable)} with a second test hook
   * that runs inside the claim transaction after the first statement 2 (the control rows are
   * locked) and before statement 3. Tests only.
   */
  List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects,
      Runnable afterCandidates,
      Runnable afterLocks) {
    return claim(
        owner, lease, free, perProjectBatch, saturatedProjects, free, afterCandidates, afterLocks);
  }

  private List<Delivery> claim(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects,
      int widestClaim,
      Runnable afterCandidates,
      Runnable afterLocks) {
    checkLease(owner, lease);
    if (free < 1
        || free > MAX_CLAIM_BATCH
        || perProjectBatch < 1
        || perProjectBatch > MAX_CLAIM_BATCH
        || widestClaim < free
        || widestClaim > MAX_CLAIM_BATCH) throw new IllegalArgumentException("Invalid claim batch");
    Objects.requireNonNull(saturatedProjects, "saturatedProjects");
    UUID[] saturated = saturatedProjects.toArray(UUID[]::new);
    for (UUID projectId : saturated) Objects.requireNonNull(projectId, "saturated project id");
    return transactions.execute(tx -> {
      List<Candidate> candidates =
          jdbc.query(
              CLAIM_CANDIDATES,
              (rs, row) -> candidate(rs),
              uuidArray(saturated),
              perProjectBatch,
              widestClaim * CANDIDATE_OVERSELECTION);
      afterCandidates.run();
      return lockAndClaim(candidates, free, owner, lease, afterLocks, tx.isNewTransaction());
    });
  }

  /**
   * Claims one delivery through the same exclusion as {@link #claimBatch}: empty when the row is
   * not claimable, its endpoint has a delivery in flight, or another transaction holds its endpoint
   * control row. Unlike {@code claimBatch} it does not require the row to be its endpoint's head.
   */
  public Optional<Delivery> claim(UUID projectId, UUID id, String owner, Duration lease) {
    checkLease(owner, lease);
    return transactions.execute(tx -> {
      List<Candidate> candidates =
          jdbc.query(CLAIM_CANDIDATE_ROW, (rs, row) -> candidate(rs), projectId, id);
      return lockAndClaim(candidates, 1, owner, lease, () -> {}, tx.isNewTransaction()).stream()
          .findFirst();
    });
  }

  /**
   * Inserts the missing {@code endpoint_dispatch_controls} rows, at most {@value
   * #CONTROL_HEAL_BATCH} per call, in {@code endpoint_id} order (the canonical control-row order).
   * Fan-out and migration V12 create the rows; this self-heal, run by the recovery tick, makes an
   * endpoint without one claimable again. {@code ON CONFLICT DO NOTHING} locks no existing row.
   *
   * @return the number of rows inserted
   */
  public int ensureControlRows() {
    return jdbc.update(
        """
        INSERT INTO endpoint_dispatch_controls(project_id, endpoint_id)
        SELECT e.project_id, e.id FROM endpoints e
        WHERE NOT EXISTS (
          SELECT 1 FROM endpoint_dispatch_controls c
          WHERE c.project_id = e.project_id AND c.endpoint_id = e.id)
        ORDER BY e.id
        LIMIT ?
        ON CONFLICT DO NOTHING
        """,
        CONTROL_HEAL_BATCH);
  }

  /**
   * Statements 2 and 3 of a claim, in the caller's transaction: locks the control rows of at most
   * {@code free} candidates and claims those; keeps the candidates' order.
   *
   * <p>Statement 2 evaluates "nothing in flight" on its snapshot, so it can lock the control row of
   * an endpoint whose claim by another instance committed after that snapshot was taken and just
   * before this statement reached the row; statement 3, on a fresh snapshot, then drops the
   * candidate, and the slot it took is lost although further candidates may be lockable (finding
   * F3: with the other instance's claim taking the same oldest candidates, a claim could come back
   * empty). So when statement 3 drops rows of a statement 2 that locked every row it was asked for,
   * both run again for the workers still free, over the candidates not locked yet. Each round locks
   * at least one more candidate, and another round needs a row that another instance committed in
   * between, so the rounds end. {@code afterLocks} runs once, after the first statement 2. When the
   * claim has a transaction of its own ({@code ownTransaction}), that transaction commits
   * asynchronously ({@link #CLAIM_ASYNCHRONOUS_COMMIT}); a claim that joined a caller's transaction
   * leaves the caller's commit as it is.
   */
  private List<Delivery> lockAndClaim(
      List<Candidate> candidates,
      int free,
      String owner,
      Duration lease,
      Runnable afterLocks,
      boolean ownTransaction) {
    if (candidates.isEmpty()) return List.of();
    CLAIMABLE.forEach(status -> status.requireTransitionTo(DeliveryStatus.IN_PROGRESS));
    if (ownTransaction) jdbc.execute(CLAIM_ASYNCHRONOUS_COMMIT);
    List<Delivery> claimed = new ArrayList<>();
    List<Candidate> remaining = candidates;
    Runnable hook = afterLocks;
    while (claimed.size() < free && !remaining.isEmpty()) {
      int wanted = free - claimed.size();
      Set<EndpointKey> locked = lockControlRows(remaining, wanted);
      hook.run();
      hook = () -> {};
      List<Candidate> lockedCandidates =
          remaining.stream().filter(c -> locked.contains(c.endpoint())).toList();
      if (lockedCandidates.isEmpty()) break;
      List<Delivery> round = claimLocked(lockedCandidates, owner, lease);
      claimed.addAll(round);
      boolean statementThreeDropped = round.size() < lockedCandidates.size();
      if (!statementThreeDropped || locked.size() < wanted) break;
      remaining = remaining.stream().filter(c -> !locked.contains(c.endpoint())).toList();
    }
    Map<UUID, Integer> order = new HashMap<>();
    for (int index = 0; index < candidates.size(); index++)
      order.put(candidates.get(index).id(), index);
    return claimed.stream().sorted(Comparator.comparing(d -> order.get(d.id()))).toList();
  }

  /** Statement 2: locks the control rows of the first {@code wanted} lockable candidates. */
  private Set<EndpointKey> lockControlRows(List<Candidate> candidates, int wanted) {
    return new HashSet<>(
        jdbc.query(
            LOCK_ENDPOINT_CONTROLS,
            (rs, row) ->
                new EndpointKey(
                    rs.getObject("project_id", UUID.class),
                    rs.getObject("endpoint_id", UUID.class)),
            uuidArray(candidates.stream().map(Candidate::projectId).toArray(UUID[]::new)),
            uuidArray(candidates.stream().map(Candidate::endpointId).toArray(UUID[]::new)),
            uuidArray(candidates.stream().map(Candidate::id).toArray(UUID[]::new)),
            wanted));
  }

  /** Statement 3: claims the heads whose control row this transaction locked, fenced. */
  private List<Delivery> claimLocked(List<Candidate> locked, String owner, Duration lease) {
    return jdbc.query(
        CLAIM_UPDATE,
        (rs, row) -> delivery(rs),
        owner,
        lease.toSeconds(),
        uuidArray(locked.stream().map(Candidate::projectId).toArray(UUID[]::new)),
        uuidArray(locked.stream().map(Candidate::id).toArray(UUID[]::new)));
  }

  // ==================== WORKER MUTATIONS ====================

  /**
   * Starts the next attempt of a claimed delivery: inserts its {@code STARTED} row and counts it
   * ({@link AttemptStart.Started}). {@link AttemptStart#NOT_STARTED}, changing nothing, when the
   * claim is not owned under a live lease, the cycle deadline has passed, the cycle's attempt
   * budget is used, the endpoint is disabled or deleted, or an attempt is already started.
   *
   * <p>Lease budget (CodeRabbit PR #26 B8). When less than {@code leaseBudget} of the lease remains
   * by the database clock, the attempt could outlive the lease, lease recovery would reschedule the
   * delivery while the request still runs and the webhook would be sent twice. The claim is then
   * handed back instead, in this transaction: {@code RETRY_SCHEDULED} due {@link
   * #LEASE_BUDGET_HAND_BACK_DELAY} after the database clock (capped at the cycle deadline) with
   * {@code LEASE_BUDGET_EXHAUSTED}, lease cleared, no attempt row and no counter written ({@link
   * AttemptStart.LeaseBudgetExhausted}). The caller counts and logs the hand-back.
   *
   * <p>There is deliberately no overload without a budget: every caller states the lease its
   * attempt needs. The worker passes {@code DeliveryTimingInvariants.attemptBudget}; {@link
   * Duration#ZERO} (the lease only has to be live) is for tests that drive the store directly.
   *
   * @param leaseBudget lease that must remain for the attempt, at least zero
   */
  public AttemptStart startAttempt(UUID projectId, UUID id, UUID token, Duration leaseBudget) {
    Objects.requireNonNull(leaseBudget, "leaseBudget");
    if (leaseBudget.isNegative()) throw new IllegalArgumentException("Invalid lease budget");
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return AttemptStart.NOT_STARTED;
      Delivery d = locked.get();
      if (!tokenMatches(d, token) || d.cycleAttemptCount() >= d.maxAttempts() || !endpointActive(d))
        return AttemptStart.NOT_STARTED;
      if (jdbc.queryForObject(
              """
              SELECT count(*) FROM delivery_attempts WHERE project_id=? AND delivery_id=? AND outcome='STARTED'
              """,
              Integer.class,
              projectId,
              id)
          != 0) return AttemptStart.NOT_STARTED;
      // Read the DB clock after the endpoint and attempt-row queries so their latency cannot make
      // the budget check stale; caller leaseBudget already includes LEASE_SAFETY_MARGIN for the
      // subsequent INSERT/UPDATE/commit before dispatch.
      Instant now = now();
      if (!d.leaseExpiresAt().isAfter(now) || !d.cycleDeadline().isAfter(now))
        return AttemptStart.NOT_STARTED;
      if (d.leaseExpiresAt().isBefore(now.plus(leaseBudget))) {
        Instant dueAt = now.plus(LEASE_BUDGET_HAND_BACK_DELAY);
        if (dueAt.isAfter(d.cycleDeadline())) dueAt = d.cycleDeadline();
        transition(
            d,
            DeliveryStatus.RETRY_SCHEDULED,
            dueAt,
            DeliveryErrorCodes.LEASE_BUDGET_EXHAUSTED,
            now,
            token);
        return new AttemptStart.LeaseBudgetExhausted(
            Duration.between(now, d.leaseExpiresAt()), leaseBudget, dueAt);
      }
      UUID attemptId = UUID.randomUUID();
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
              lease_token,started_at,attempted_at,outcome)
          VALUES (?,?,?,?,?,?,?,?,'STARTED')
          """,
          attemptId,
          projectId,
          id,
          d.attemptCount() + 1,
          d.cycleNumber(),
          token,
          Timestamp.from(now),
          Timestamp.from(now));
      jdbc.update(
          """
          UPDATE deliveries SET attempt_count=attempt_count+1,cycle_attempt_count=cycle_attempt_count+1,
            updated_at=clock_timestamp() WHERE project_id=? AND id=? AND status='IN_PROGRESS' AND lease_token=?
          """,
          projectId,
          id,
          token);
      return jdbc
          .query(
              "SELECT * FROM delivery_attempts WHERE project_id=? AND delivery_id=? AND id=?",
              (rs, row) -> attempt(rs),
              projectId,
              id,
              attemptId)
          .stream()
          .findFirst()
          .<AttemptStart>map(AttemptStart.Started::new)
          .orElseThrow(() -> new IllegalStateException("Started attempt row not found"));
    });
  }

  /**
   * Stores a caller-classified result and due time; deliberately does not calculate retries.
   *
   * <p>A success delivers, even when the endpoint was deleted while the attempt ran. Any other
   * result of an attempt whose endpoint is deleted by then cancels the delivery with {@code
   * ENDPOINT_DELETED} (ADR-019): the deletion left the in-flight delivery and its {@code STARTED}
   * attempt alone so that this call records the real outcome. Otherwise a permanent failure
   * dead-letters with the attempt's own {@code errorCode} as the delivery's reason (the receiver or
   * the destination caused it). A retryable or unknown result is dead-lettered with {@code
   * RETRY_EXHAUSTED} when the cycle's attempt budget is used, else with {@code
   * RETRY_HORIZON_EXPIRED} when {@code retryAt} is null or after the cycle deadline or the deadline
   * has passed, else rescheduled at {@code retryAt} with {@code errorCode} as the reason (ADR-018).
   * The attempt row always keeps its outcome, HTTP status and {@code errorCode}. {@code retryAt} is
   * computed from the worker's JVM clock: when it lies before the database clock it is clamped to
   * the database clock (due at once) instead of being refused, and a skew of more than five seconds
   * is logged at WARN ({@code delivery.clock_skew}, audit L-10).
   */
  public boolean finishAttempt(
      UUID projectId,
      UUID id,
      UUID token,
      UUID attemptId,
      AttemptOutcome outcome,
      Integer httpStatus,
      long durationMs,
      String errorCode,
      Instant retryAt) {
    outcome.validateResult(httpStatus, durationMs);
    if (outcome == AttemptOutcome.ABORTED)
      throw new IllegalArgumentException("Use cancellation for aborted attempts");
    checkError(errorCode);
    if (retryAt != null
        && outcome != AttemptOutcome.RETRYABLE_FAILURE
        && outcome != AttemptOutcome.UNKNOWN)
      throw new IllegalArgumentException("Only retryable or unknown results can be rescheduled");
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return false;
      Delivery d = locked.get();
      Instant now = now();
      if (!owns(d, token, now)) return false;
      int changed =
          jdbc.update(
              """
              UPDATE delivery_attempts SET outcome=?, http_status=?, duration_ms=?, error_code=?,
                completed_at=GREATEST(?, started_at)
              WHERE project_id=? AND delivery_id=? AND id=? AND lease_token=? AND outcome='STARTED'
              """,
              outcome.name(),
              httpStatus,
              durationMs,
              errorCode,
              Timestamp.from(now),
              projectId,
              id,
              attemptId,
              token);
      if (changed == 0) return false;
      Schedule next = afterResult(d, outcome, errorCode, retryAt, now);
      transition(d, next.status(), next.dueAt(), next.reasonCode(), now, token);
      return true;
    });
  }

  /**
   * Where {@code d} goes after its attempt recorded {@code outcome}: a success delivers, whatever
   * the endpoint's state; otherwise a deleted endpoint cancels the delivery with {@code
   * ENDPOINT_DELETED}, read without a lock so that a worker still locks only its delivery row
   * (ADR-017); otherwise a permanent failure dead-letters with the attempt's code and a retryable
   * or unknown one is scheduled by {@link #schedule}. A deletion that commits after this read
   * leaves a queued row, which the deleted-endpoint sweep cancels.
   */
  private Schedule afterResult(
      Delivery d, AttemptOutcome outcome, String errorCode, Instant retryAt, Instant now) {
    if (outcome == AttemptOutcome.SUCCEEDED)
      return new Schedule(DeliveryStatus.DELIVERED, null, errorCode);
    if (endpointDeleted(d))
      return new Schedule(DeliveryStatus.CANCELLED, null, DeliveryErrorCodes.ENDPOINT_DELETED);
    if (outcome == AttemptOutcome.PERMANENT_FAILURE)
      return new Schedule(DeliveryStatus.DEAD_LETTERED, null, errorCode);
    return schedule(d, retryAt, now, errorCode);
  }

  /**
   * Recovers one expired claim, fenced on its exact lease token: its {@code STARTED} attempt
   * becomes {@code UNKNOWN}/{@code LEASE_EXPIRED} and the delivery is rescheduled relative to its
   * cycle with the retry index of {@link #recoveryRetryIndex} ({@code LEASE_EXPIRED}), or
   * dead-lettered with {@code RETRY_EXHAUSTED} or {@code RETRY_HORIZON_EXPIRED} when the cycle
   * cannot take another attempt. The single-row form of {@link #recoverExpiredLeases(int)},
   * compared against the database clock; the dispatcher uses the batch.
   */
  public boolean recoverExpired(UUID projectId, UUID id, UUID token) {
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return false;
      Delivery d = locked.get();
      Instant now = now();
      if (d.status() != DeliveryStatus.IN_PROGRESS
          || token == null
          || !token.equals(d.leaseToken())
          || d.leaseExpiresAt().isAfter(now)) return false;
      jdbc.update(
          """
          UPDATE delivery_attempts SET outcome='UNKNOWN', completed_at=GREATEST(?, started_at),
            error_code='LEASE_EXPIRED'
          WHERE project_id=? AND delivery_id=? AND lease_token=? AND outcome='STARTED'
          """,
          Timestamp.from(now),
          projectId,
          id,
          token);
      Instant retryAt =
          retryScheduler.nextAttemptAt(
              recoveryRetryIndex(d.cycleAttemptCount()), null, now, d.cycleDeadline());
      Schedule next = schedule(d, retryAt, now, LEASE_EXPIRED);
      transition(d, next.status(), next.dueAt(), next.reasonCode(), now, token);
      return true;
    });
  }

  /**
   * The retry index lease recovery passes to {@link RetryScheduler#nextAttemptAt}: the number,
   * within the cycle, of the last attempt the cycle made, at least 1 (ADR-018). {@code
   * cycle_attempt_count} already counts an attempt this lease started, so after a started attempt
   * the index is that attempt's number, exactly what the worker passes after a retryable result,
   * and the first started attempt of a cycle is retried after the first schedule step. A claim that
   * expired before its attempt started consumed no attempt; it repeats the step of the cycle's last
   * attempt, or the first step when the cycle has made none.
   */
  static int recoveryRetryIndex(int cycleAttemptCount) {
    return Math.max(cycleAttemptCount, 1);
  }

  /**
   * Releases a claim whose attempt could not be prepared (preflight failure), without consuming an
   * attempt.
   *
   * <p>Fencing: the caller must still own the live lease (status {@code IN_PROGRESS}, matching
   * {@code lease_token}, lease not expired) and no {@code STARTED} attempt may exist for the
   * delivery. Preflight runs before {@link #startAttempt(UUID, UUID, UUID)}, so a started attempt
   * means misuse; such calls, stale tokens and expired leases are refused without changing the row.
   * Endpoint state is not checked: a preflight failure caused by a disabled or deleted endpoint
   * must still release the claim instead of waiting for lease recovery. A released row of a deleted
   * endpoint is then cancelled with {@code ENDPOINT_DELETED} by the deleted-endpoint sweep ({@link
   * #cancelQueuedDeliveriesOfDeletedEndpoints(int)}) on the next lease-recovery tick.
   *
   * <p>The delivery moves to {@code RETRY_SCHEDULED} at {@code retryAt}, or to {@code
   * DEAD_LETTERED} when {@code retryAt} is null, lies after the cycle deadline, or the cycle is
   * exhausted. Either way the lease columns are cleared and {@code last_error_code} records {@code
   * errorCode}: no attempt was made, so the preflight failure stays the reason even when the
   * horizon ends the cycle. Attempt rows and attempt counters are never touched. A {@code retryAt}
   * in the past relative to the database clock is clamped to it (see {@link #finishAttempt}).
   *
   * @return {@code true} when this call released the claim; {@code false} when it was fenced
   */
  public boolean releasePreflightFailure(
      UUID projectId, UUID id, UUID token, String errorCode, Instant retryAt) {
    if (errorCode == null)
      throw new IllegalArgumentException("A preflight release needs a classification code");
    checkError(errorCode);
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return false;
      Delivery d = locked.get();
      Instant now = now();
      if (!owns(d, token, now)) return false;
      if (jdbc.queryForObject(
              """
              SELECT count(*) FROM delivery_attempts WHERE project_id=? AND delivery_id=? AND outcome='STARTED'
              """,
              Integer.class,
              projectId,
              id)
          != 0) return false;
      Schedule next = schedule(d, retryAt, now, errorCode);
      transition(d, next.status(), next.dueAt(), errorCode, now, token);
      return true;
    });
  }

  /**
   * Hands a claim back without consuming an attempt, because no worker could run it (the
   * dispatcher's {@code WORKER_SATURATED} path).
   *
   * <p>One fenced statement: it changes the row only while it is {@code IN_PROGRESS} under exactly
   * {@code token} in {@code projectId}, and only if no {@code STARTED} attempt exists (a claim
   * whose attempt started is never handed back this way). The delivery becomes {@code
   * RETRY_SCHEDULED} and due at the database clock, the lease columns are cleared and {@code
   * last_error_code} records {@code reasonCode}. No attempt row and no attempt counter is touched.
   * The due time is capped at the cycle deadline (a schema invariant); a delivery whose cycle has
   * ended is then dead-lettered by horizon expiry. The statement locks only the delivery's row, as
   * every worker mutation does (canonical lock order, ADR-017).
   *
   * @return {@code true} when this call released the claim; {@code false} when it was fenced
   */
  public boolean releaseClaim(UUID projectId, UUID id, UUID token, String reasonCode) {
    if (reasonCode == null)
      throw new IllegalArgumentException("A claim release needs a classification code");
    checkError(reasonCode);
    if (token == null) return false;
    DeliveryStatus.IN_PROGRESS.requireTransitionTo(DeliveryStatus.RETRY_SCHEDULED);
    return jdbc.update(
            """
            UPDATE deliveries SET status='RETRY_SCHEDULED',
              next_attempt_at=LEAST(clock_timestamp(), cycle_deadline),
              lease_owner=NULL, lease_token=NULL, lease_expires_at=NULL,
              last_error_code=?, updated_at=clock_timestamp()
            WHERE project_id=? AND id=? AND status='IN_PROGRESS' AND lease_token=?
              AND NOT EXISTS (
                SELECT 1 FROM delivery_attempts a
                WHERE a.project_id=deliveries.project_id AND a.delivery_id=deliveries.id
                  AND a.outcome='STARTED')
            """,
            reasonCode,
            projectId,
            id,
            token)
        == 1;
  }

  // ==================== HOUSEKEEPING AND CANCELLATION ====================

  public boolean cancel(UUID projectId, UUID id, String reasonCode) {
    checkError(reasonCode);
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty() || locked.get().status().terminal()) return false;
      Delivery d = locked.get();
      Instant now = now();
      jdbc.update(
          """
          UPDATE delivery_attempts SET outcome='ABORTED',completed_at=GREATEST(?, started_at),
            error_code=?
          WHERE project_id=? AND delivery_id=? AND outcome='STARTED'
          """,
          Timestamp.from(now),
          reasonCode,
          projectId,
          id);
      transition(d, DeliveryStatus.CANCELLED, null, reasonCode, now, null);
      return true;
    });
  }

  /**
   * Expires one queued delivery whose cycle deadline has passed by the database clock, without
   * inventing a transport attempt. The reason distinguishes a genuinely expired retry horizon from
   * a disabled or deleted endpoint, exactly as {@link #expireHorizons(int)} does; the dispatcher
   * uses the batch.
   */
  public boolean expireHorizon(UUID projectId, UUID id) {
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return false;
      Delivery d = locked.get();
      Instant now = now();
      if ((d.status() != DeliveryStatus.PENDING && d.status() != DeliveryStatus.RETRY_SCHEDULED)
          || d.cycleDeadline().isAfter(now)) return false;
      String reason =
          jdbc.queryForObject(HORIZON_REASON_ROW, String.class, d.projectId(), d.endpointId());
      transition(d, DeliveryStatus.DEAD_LETTERED, null, reason, now, null);
      return true;
    });
  }

  /**
   * Recovers one batch of expired leases (audit M-31) in one transaction, without admission: at
   * most {@code batch} {@code IN_PROGRESS} deliveries whose lease has expired by the database
   * clock, oldest lease first. Rows another transaction holds, typically a worker finishing its
   * attempt, are skipped without waiting; a later batch recovers them if their lease is then still
   * expired.
   *
   * <p>For each row, the {@code STARTED} attempt of that lease becomes {@code UNKNOWN} with {@code
   * LEASE_EXPIRED}, and the delivery is rescheduled at {@code RetryScheduler.nextAttemptAt(
   * max(cycle_attempt_count, 1), null, dbNow, cycle_deadline)} ({@link #recoveryRetryIndex},
   * relative to its cycle, from the database clock), capped at the cycle deadline, with {@code
   * last_error_code = LEASE_EXPIRED}. It is dead-lettered, with its cycle closed, when the cycle's
   * attempt budget is used ({@code RETRY_EXHAUSTED}) or when the scheduler returns no time or the
   * retry time lies after the deadline ({@code RETRY_HORIZON_EXPIRED}). The transition is fenced
   * per row on status, lease token and lease expiry; if any selected row is not transitioned, the
   * whole batch rolls back.
   *
   * @param batch most rows to recover, 1 to {@value #MAX_HOUSEKEEPING_BATCH}
   * @return the number of deliveries recovered, fewer than {@code batch} meaning that no further
   *     unlocked expired lease was found, and the dead letters among them by reason
   */
  public HousekeepingBatch recoverExpiredLeases(int batch) {
    checkHousekeepingBatch(batch);
    DeliveryStatus.IN_PROGRESS.requireTransitionTo(DeliveryStatus.RETRY_SCHEDULED);
    DeliveryStatus.IN_PROGRESS.requireTransitionTo(DeliveryStatus.DEAD_LETTERED);
    return transactions.execute(tx -> {
      List<ExpiredLease> expired =
          jdbc.query(RECOVERY_CANDIDATES, (rs, row) -> expiredLease(rs), batch);
      if (expired.isEmpty()) return HousekeepingBatch.EMPTY;
      Instant now = now();
      int size = expired.size();
      UUID[] projectIds = new UUID[size];
      UUID[] ids = new UUID[size];
      UUID[] tokens = new UUID[size];
      String[] targets = new String[size];
      OffsetDateTime[] retryAts = new OffsetDateTime[size];
      String[] reasons = new String[size];
      for (int index = 0; index < size; index++) {
        ExpiredLease lease = expired.get(index);
        Instant retryAt =
            retryScheduler.nextAttemptAt(
                recoveryRetryIndex(lease.cycleAttemptCount()), null, now, lease.cycleDeadline());
        TerminalDecision decision =
            decide(
                lease.cycleDeadline(),
                lease.cycleAttemptCount(),
                lease.maxAttempts(),
                retryAt,
                now,
                LEASE_EXPIRED);
        projectIds[index] = lease.projectId();
        ids[index] = lease.id();
        tokens[index] = lease.leaseToken();
        targets[index] = decision.status().name();
        retryAts[index] =
            decision.status() == DeliveryStatus.RETRY_SCHEDULED
                ? retryAt.atOffset(ZoneOffset.UTC)
                : null;
        reasons[index] = decision.reasonCode();
      }
      jdbc.update(RECOVERY_ATTEMPTS, uuidArray(projectIds), uuidArray(ids), uuidArray(tokens));
      List<Recovered> recovered =
          jdbc.query(
              RECOVERY_TRANSITION,
              (rs, row) -> recovered(rs),
              uuidArray(projectIds),
              uuidArray(ids),
              uuidArray(tokens),
              new SqlArrayValue("text", (Object[]) targets),
              timestampArray(retryAts),
              new SqlArrayValue("text", (Object[]) reasons));
      if (recovered.size() != size) throw new IllegalStateException("Lease recovery was fenced");
      List<Recovered> deadLettered =
          recovered.stream().filter(r -> r.status() == DeliveryStatus.DEAD_LETTERED).toList();
      if (!deadLettered.isEmpty())
        jdbc.update(
            RECOVERY_CLOSE_CYCLES,
            uuidArray(deadLettered.stream().map(Recovered::projectId).toArray(UUID[]::new)),
            uuidArray(deadLettered.stream().map(Recovered::id).toArray(UUID[]::new)),
            new SqlArrayValue("int4", deadLettered.stream().map(Recovered::cycleNumber).toArray()),
            timestampArray(
                deadLettered.stream().map(Recovered::terminalAt).toArray(OffsetDateTime[]::new)));
      Map<UUID, String> reasonById = new HashMap<>();
      for (int index = 0; index < size; index++) reasonById.put(ids[index], reasons[index]);
      Map<String, Integer> deadLetteredByReason = new HashMap<>();
      for (Recovered row : deadLettered)
        deadLetteredByReason.merge(reasonById.get(row.id()), 1, Integer::sum);
      return new HousekeepingBatch(size, deadLetteredByReason);
    });
  }

  /**
   * Expires one batch of queued work whose cycle deadline has passed (audit M-31, M-10) in one
   * statement, without admission and without inventing an attempt: at most {@code batch} {@code
   * PENDING} or {@code RETRY_SCHEDULED} deliveries, earliest deadline first, skipping rows another
   * transaction holds. Each becomes {@code DEAD_LETTERED} with its current cycle closed and {@code
   * last_error_code} set from its endpoint: {@code ENDPOINT_DELETED}, {@code
   * ENDPOINT_DISABLED_HORIZON_EXPIRED} or {@code RETRY_HORIZON_EXPIRED}. {@code IN_PROGRESS} rows
   * are left to lease recovery.
   *
   * @param batch most rows to expire, 1 to {@value #MAX_HOUSEKEEPING_BATCH}
   * @return the number of deliveries expired, fewer than {@code batch} meaning that no further
   *     unlocked expired row was found, and those dead letters by reason
   */
  public HousekeepingBatch expireHorizons(int batch) {
    checkHousekeepingBatch(batch);
    DeliveryStatus.PENDING.requireTransitionTo(DeliveryStatus.DEAD_LETTERED);
    DeliveryStatus.RETRY_SCHEDULED.requireTransitionTo(DeliveryStatus.DEAD_LETTERED);
    return jdbc.queryForObject(
        EXPIRE_HORIZONS,
        (rs, row) -> {
          Map<String, Integer> byReason = new HashMap<>();
          putPositive(byReason, DeliveryErrorCodes.ENDPOINT_DELETED, rs.getInt("endpoint_deleted"));
          putPositive(
              byReason,
              DeliveryErrorCodes.ENDPOINT_DISABLED_HORIZON_EXPIRED,
              rs.getInt("endpoint_disabled"));
          putPositive(
              byReason, DeliveryErrorCodes.RETRY_HORIZON_EXPIRED, rs.getInt("retry_horizon"));
          return new HousekeepingBatch(rs.getInt("expired"), byReason);
        },
        batch);
  }

  /**
   * What one housekeeping batch did: the rows it processed and, of those, the deliveries it
   * dead-lettered, counted by their {@code last_error_code}. Lease recovery and horizon expiry
   * return it so that their callers can count terminal transitions after the batch committed.
   *
   * @param rows rows processed (recovered or expired)
   * @param deadLetteredByReason dead-lettered rows by reason code; only positive counts
   */
  public record HousekeepingBatch(int rows, Map<String, Integer> deadLetteredByReason) {

    /** A batch that found nothing. */
    public static final HousekeepingBatch EMPTY = new HousekeepingBatch(0, Map.of());

    public HousekeepingBatch {
      if (rows < 0) throw new IllegalArgumentException("Negative row count");
      deadLetteredByReason = Map.copyOf(deadLetteredByReason);
    }
  }

  private static void putPositive(Map<String, Integer> counts, String reason, int count) {
    if (count > 0) counts.put(reason, count);
  }

  // ==================== QUEUE STATISTICS ====================

  /**
   * Samples the delivery queue for the metrics sampler ({@link #QUEUE_STATISTICS}) in one short
   * read-only transaction whose statement may run for at most two seconds ({@code SET LOCAL
   * statement_timeout}), so that a slow or locked database fails the sample instead of holding a
   * pooled connection. Tenant-wide by design: the result carries counts and ages only, never an
   * identifier.
   *
   * @throws IllegalStateException when called inside a caller's transaction, whose statement
   *     timeout the {@code SET LOCAL} would change
   */
  public QueueStatistics queueStatistics() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "The queue sample must not run inside a caller's transaction");
    }
    return transactions.execute(tx -> {
      jdbc.execute("SET LOCAL statement_timeout = '2s'");
      return jdbc.queryForObject(
          QUEUE_STATISTICS,
          (rs, row) ->
              new QueueStatistics(
                  rs.getLong("queued"),
                  rs.getLong("due"),
                  rs.getLong("in_progress"),
                  rs.getLong("dead_lettered"),
                  rs.getDouble("oldest_due_age_seconds"),
                  rs.getDouble("oldest_dead_lettered_age_seconds"),
                  rs.getDouble("sampled_at_epoch_seconds")));
    });
  }

  /**
   * One sample of the delivery queue ({@link #queueStatistics()}). Counts saturate: {@value
   * #QUEUE_COUNT_CAP} + 1 means "more than the cap".
   *
   * @param queued {@code PENDING} and {@code RETRY_SCHEDULED} deliveries
   * @param due queued deliveries of active endpoints whose next attempt is due
   * @param inProgress {@code IN_PROGRESS} deliveries
   * @param deadLettered {@code DEAD_LETTERED} deliveries
   * @param oldestDueAgeSeconds how long the oldest due delivery of an active endpoint has been due,
   *     0 when none is
   * @param oldestDeadLetteredAgeSeconds how long ago the oldest dead letter became terminal, 0 when
   *     there is none
   * @param sampledAtEpochSeconds the database time of the sample
   */
  public record QueueStatistics(
      long queued,
      long due,
      long inProgress,
      long deadLettered,
      double oldestDueAgeSeconds,
      double oldestDeadLetteredAgeSeconds,
      double sampledAtEpochSeconds) {}

  // ==================== ENDPOINT LIFECYCLE ====================

  /**
   * Locks the endpoint's {@code endpoint_dispatch_controls} row {@code FOR UPDATE} for the rest of
   * the caller's transaction, after creating it when the endpoint has none yet. This is the first
   * lock of an endpoint mutation that touches deliveries (canonical order: control row, then the
   * {@code endpoints} row, then delivery rows). While it is held, claims skip the endpoint.
   *
   * @return {@code true} when the row is now locked; {@code false} when the endpoint does not exist
   *     in {@code projectId} (no lock is taken)
   * @throws IllegalStateException when no transaction is active (audit L-23)
   */
  public boolean lockEndpointDispatchControl(UUID projectId, UUID endpointId) {
    requireActiveTransaction("lockEndpointDispatchControl");
    jdbc.update(INSERT_ENDPOINT_CONTROL, projectId, endpointId);
    return !jdbc.query(
            LOCK_ENDPOINT_CONTROL,
            (rs, row) -> rs.getObject("endpoint_id", UUID.class),
            projectId,
            endpointId)
        .isEmpty();
  }

  /**
   * Points the endpoint's non-terminal deliveries at {@code url}, in the caller's transaction: at
   * most {@value #RETARGET_BATCH} rows per statement, repeated while a statement is full, at most
   * {@value #MAX_RETARGET_BATCHES} statements. Rows another transaction holds are skipped without
   * waiting; they and any rows beyond the bound are retargeted by {@link
   * #reconcileStaleDestinations(int)}. Only {@code destination_url} and {@code updated_at} change.
   * The caller holds the endpoint's control row and {@code endpoints} row (ADR-019). Every
   * canonical endpoint URL fits {@code destination_url}: {@code ck_delivery_destination} (V15)
   * admits the endpoint limit of 2,048 UTF-8 bytes.
   *
   * @param url the endpoint's new canonical URL
   * @return the rows retargeted and the statements run
   * @throws IllegalStateException when no transaction is active (audit L-23)
   */
  public Retargeted retargetNonTerminalDeliveries(UUID projectId, UUID endpointId, String url) {
    requireActiveTransaction("retargetNonTerminalDeliveries");
    Objects.requireNonNull(url, "url");
    int rows = 0;
    int batches = 0;
    int changed = RETARGET_BATCH;
    while (changed == RETARGET_BATCH && batches < MAX_RETARGET_BATCHES) {
      changed = jdbc.update(RETARGET, projectId, endpointId, url, RETARGET_BATCH, url, projectId);
      batches++;
      rows += changed;
    }
    if (changed == RETARGET_BATCH) {
      log.info(
          "Endpoint URL change retargeted {} deliveries in {} statements; reconciliation"
              + " retargets the rest. projectId={} endpointId={}",
          rows,
          batches,
          projectId,
          endpointId);
    }
    return new Retargeted(rows, batches);
  }

  /**
   * Reconciles one batch of stale destinations (ADR-019), fleet-wide, in one statement: at most
   * {@code batch} {@code PENDING}, {@code RETRY_SCHEDULED} or {@code IN_PROGRESS} deliveries of
   * nondeleted endpoints whose URL changed within the last {@link #RECONCILE_LOOKBACK} ({@code
   * url_changed_at}) whose {@code destination_url} differs from the endpoint's URL get that URL.
   * Delivery rows another transaction holds, and every row of an endpoint whose {@code endpoints}
   * row an endpoint mutation holds, are skipped without waiting, so a URL is never written after a
   * newer one committed. Covers a fan-out whose snapshot predates a committed URL change, rows a
   * URL change skipped under {@code SKIP LOCKED}, and rows beyond its per-request bound.
   *
   * @param batch most rows to retarget, 1 to {@value #MAX_HOUSEKEEPING_BATCH}
   * @return the number of deliveries retargeted; fewer than {@code batch} means no further unlocked
   *     stale row was found
   */
  public int reconcileStaleDestinations(int batch) {
    checkHousekeepingBatch(batch);
    return jdbc.update(RECONCILE_STALE_DESTINATIONS, batch);
  }

  /** The outcome of one {@link #retargetNonTerminalDeliveries} call. */
  public record Retargeted(int rows, int batches) {}

  /**
   * Cancels the queued deliveries ({@code PENDING}, {@code RETRY_SCHEDULED}) of an endpoint that
   * the caller's transaction has soft-deleted, in that transaction (ADR-019): at most {@value
   * #CANCEL_BATCH} rows per statement, repeated while a statement is full, at most {@code
   * maxBatches} statements. Each row becomes {@code CANCELLED} with {@code reasonCode} and its
   * current cycle is closed. Rows another transaction holds are skipped without waiting; they and
   * the rows beyond the bound are cancelled by {@link #cancelQueuedDeliveriesOfDeletedEndpoints}.
   * {@code IN_PROGRESS} deliveries and their {@code STARTED} attempts are never touched: {@link
   * #finishAttempt} records the attempt's real result and then cancels the delivery unless it
   * succeeded. The caller holds the endpoint's control row and {@code endpoints} row, in that order
   * (ADR-017).
   *
   * @param maxBatches most statements to run, 1 to {@value #MAX_CANCEL_BATCHES}
   * @return the rows cancelled and the statements run
   * @throws IllegalStateException when no transaction is active (audit L-23)
   */
  public Cancelled cancelQueuedDeliveriesForEndpoint(
      UUID projectId, UUID endpointId, String reasonCode, int maxBatches) {
    requireActiveTransaction("cancelQueuedDeliveriesForEndpoint");
    Objects.requireNonNull(reasonCode, "reasonCode");
    checkError(reasonCode);
    if (maxBatches < 1 || maxBatches > MAX_CANCEL_BATCHES)
      throw new IllegalArgumentException("Invalid cancellation bound");
    requireQueuedRowsCancellable();
    int rows = 0;
    int batches = 0;
    int cancelled = CANCEL_BATCH;
    while (cancelled == CANCEL_BATCH && batches < maxBatches) {
      cancelled = rowCount(CANCEL_ENDPOINT_QUEUED, projectId, endpointId, CANCEL_BATCH, reasonCode);
      batches++;
      rows += cancelled;
    }
    if (cancelled == CANCEL_BATCH) {
      log.info(
          "Endpoint deletion cancelled {} deliveries in {} statements; the deleted-endpoint sweep"
              + " cancels the rest. projectId={} endpointId={}",
          rows,
          batches,
          projectId,
          endpointId);
    }
    return new Cancelled(rows, batches);
  }

  /**
   * The deleted-endpoint sweep (ADR-019), one batch, fleet-wide, in one statement: at most {@code
   * batch} queued deliveries ({@code PENDING}, {@code RETRY_SCHEDULED}) of endpoints deleted within
   * the last {@link #DELETED_ENDPOINT_SWEEP_WINDOW} become {@code CANCELLED} with {@code
   * ENDPOINT_DELETED}, with their current cycles closed. Rows another transaction holds are skipped
   * without waiting. Covers the rows a deletion skipped or left beyond its bound, a fan-out whose
   * snapshot predates the deletion (audit L-21), a retry that an attempt in flight scheduled after
   * reading the endpoint as not deleted, and claims released by preflight or lease recovery after
   * the deletion. Older deletions are left to horizon expiry, which dead-letters their queued rows
   * at the cycle deadline with the same reason.
   *
   * @param batch most rows to cancel, 1 to {@value #MAX_HOUSEKEEPING_BATCH}
   * @return the number of deliveries cancelled; fewer than {@code batch} means no further unlocked
   *     queued row of a recently deleted endpoint was found
   */
  public int cancelQueuedDeliveriesOfDeletedEndpoints(int batch) {
    checkHousekeepingBatch(batch);
    requireQueuedRowsCancellable();
    return rowCount(CANCEL_DELETED_ENDPOINTS_QUEUED, batch, batch);
  }

  /** The outcome of one {@link #cancelQueuedDeliveriesForEndpoint} call. */
  public record Cancelled(int rows, int batches) {}

  /**
   * The two actor columns of a replay's cycle and audit row: exactly one is set.
   *
   * @param apiKeyId {@code actor_api_key_id}, set for an {@link ApiKeyActor}
   * @param userId {@code actor_user_id}, set for a {@link UserActor}
   */
  private record ActorColumns(UUID apiKeyId, UUID userId) {

    static ActorColumns of(Actor actor) {
      return switch (actor) {
        case ApiKeyActor key -> new ActorColumns(key.apiKeyId(), null);
        case UserActor user -> new ActorColumns(null, user.userId());
      };
    }
  }

  // ==================== REPLAY ====================

  /**
   * Opens cycle {@code n + 1} of a {@code DEAD_LETTERED} delivery (ADR-020) in one transaction,
   * which joins the caller's when one is active. In order:
   *
   * <ol>
   *   <li>the mutation listener's {@link DeliveryMutationListener#beforeReplay}, the first
   *       statement: for a console request it locks the project's organization while it is active
   *       and re-checks the caller (step A.6 of {@code docs/AUTH_PLAN.md}); a machine replay takes
   *       no lock here;
   *   <li>lock the delivery's {@code endpoints} row {@code FOR SHARE}: a deleted endpoint is {@link
   *       DeliveryNotFoundException}, a disabled one {@link EndpointDisabledException}; the
   *       endpoint's current URL becomes the new cycle's destination;
   *   <li>lock the delivery row {@code FOR UPDATE}; concurrent replays of one delivery serialize
   *       here;
   *   <li>under that lock, look the key up for this delivery: the same fingerprint returns the
   *       cycle it opened with {@code replayed = false} and writes nothing; a different fingerprint
   *       throws {@link ReplayKeyConflictException} before any write;
   *   <li>refuse with {@link InvalidDeliveryStateException} a delivery that is not dead-lettered,
   *       or a deadline that would not lie in the future: the deadline is the database clock plus
   *       {@code policy.horizon()}, capped at the event's {@code created_at} plus {@link
   *       #EVENT_RETENTION};
   *   <li>insert the cycle (policy version, attempt budget, key, fingerprint, actor, reason), move
   *       the delivery to {@code PENDING} due at once with a zero cycle attempt count, insert
   *       exactly one audit row, and tell the listener ({@link
   *       DeliveryMutationListener#onReplayed}), which records a console replay in the
   *       organization's audit log. An idempotent repeat returns before both.
   * </ol>
   *
   * <p>The actor is bound to exactly one column of the cycle and of the audit row: an {@link
   * ApiKeyActor} to {@code actor_api_key_id}, a {@link UserActor} to {@code actor_user_id} (step
   * A.5 of {@code docs/AUTH_PLAN.md}, ADR-031 amendment). Replay keys stay scoped to the project
   * and delivery whoever replays (ADR-020): an idempotent repeat returns the cycle the first
   * request opened, whose actor is whoever opened it.
   *
   * <p>Earlier cycles and attempts are not touched. Every statement carries the project id. A
   * unique violation on the key cannot happen after the locked lookup; if one does, the transaction
   * rolls back and the caller re-reads with {@link #findReplay} outside it.
   *
   * @param replayKey the validated {@code Idempotency-Key}, {@code [A-Za-z0-9._:-]{1,128}}
   * @param replayFingerprint the request fingerprint, 64 lowercase hex characters
   * @param reason the effective reason, 1 to 160 characters
   * @param policy the limits of the new cycle, from {@code DeliveryPolicyProvider}
   * @return the new cycle with {@code replayed = true}, or the earlier one for an idempotent repeat
   */
  public ReplayResult replay(
      UUID projectId,
      UUID id,
      Actor actor,
      String replayKey,
      String replayFingerprint,
      String reason,
      DeliveryPolicy policy) {
    Objects.requireNonNull(projectId, "projectId");
    Objects.requireNonNull(id, "id");
    ActorColumns actorColumns = ActorColumns.of(Objects.requireNonNull(actor, "actor"));
    Objects.requireNonNull(replayKey, "replayKey");
    Objects.requireNonNull(replayFingerprint, "replayFingerprint");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(policy, "policy");
    return transactions.execute(tx -> {
      mutationListener.beforeReplay(projectId);
      ReplayTarget target =
          jdbc
              .query(LOCK_REPLAY_ENDPOINT, (rs, row) -> replayTarget(rs), projectId, projectId, id)
              .stream()
              .findFirst()
              .orElseThrow(DeliveryNotFoundException::new);
      if (target.deleted()) throw new DeliveryNotFoundException();
      if (!target.enabled()) throw new EndpointDisabledException();
      Delivery d = lockDelivery(projectId, id).orElseThrow(DeliveryNotFoundException::new);
      Optional<ReplayResult> repeat = findReplay(projectId, id, replayKey, replayFingerprint);
      if (repeat.isPresent()) return repeat.get();
      if (d.status() != DeliveryStatus.DEAD_LETTERED)
        throw new InvalidDeliveryStateException(REPLAY_NOT_DEAD_LETTERED);
      Instant now = now();
      Instant deadline = replayDeadline(projectId, d.eventId(), now, policy.horizon());
      if (!deadline.isAfter(now)) throw new InvalidDeliveryStateException(REPLAY_RETENTION_EXPIRED);
      d.status().requireTransitionTo(DeliveryStatus.PENDING);
      int cycle = d.cycleNumber() + 1;
      jdbc.update(
          INSERT_REPLAY_CYCLE,
          projectId,
          id,
          cycle,
          Timestamp.from(now),
          Timestamp.from(deadline),
          policy.version(),
          policy.maxAttempts(),
          replayKey,
          replayFingerprint,
          actorColumns.apiKeyId(),
          actorColumns.userId(),
          reason);
      int changed =
          jdbc.update(
              REPLAY_TRANSITION,
              cycle,
              Timestamp.from(now),
              Timestamp.from(now),
              Timestamp.from(deadline),
              policy.version(),
              policy.maxAttempts(),
              target.url(),
              projectId,
              id,
              d.cycleNumber());
      if (changed != 1) throw new IllegalStateException("Replay transition was fenced");
      jdbc.update(
          INSERT_REPLAY_AUDIT,
          UUID.randomUUID(),
          projectId,
          id,
          d.cycleNumber(),
          cycle,
          actorColumns.apiKeyId(),
          actorColumns.userId(),
          replayFingerprint,
          Timestamp.from(now));
      mutationListener.onReplayed(projectId, id, cycle);
      return new ReplayResult(id, cycle, true, now);
    });
  }

  /**
   * The earlier replay of delivery {@code id} with {@code replayKey}, read without a lock: empty
   * when the key has not been used for this delivery; the cycle it opened, with {@code replayed =
   * false} and {@code replayedAt} its persisted start, when it was used with {@code
   * replayFingerprint}.
   *
   * @throws ReplayKeyConflictException when the key was used with a different fingerprint
   */
  public Optional<ReplayResult> findReplay(
      UUID projectId, UUID id, String replayKey, String replayFingerprint) {
    return jdbc
        .query(
            FIND_REPLAY_CYCLE,
            (rs, row) -> {
              String fingerprint = rs.getString("replay_fingerprint");
              if (!MessageDigest.isEqual(
                  fingerprint.getBytes(StandardCharsets.US_ASCII),
                  replayFingerprint.getBytes(StandardCharsets.US_ASCII)))
                throw new ReplayKeyConflictException();
              return new ReplayResult(
                  id, rs.getInt("cycle_number"), false, instant(rs, "started_at"));
            },
            projectId,
            id,
            replayKey)
        .stream()
        .findFirst();
  }

  /**
   * The deadline of a cycle starting at {@code now}: {@code now + horizon}, capped at the event's
   * {@code created_at} plus {@link #EVENT_RETENTION}, as fan-out caps cycle 0.
   */
  private Instant replayDeadline(UUID projectId, UUID eventId, Instant now, Duration horizon) {
    Instant acceptedAt =
        jdbc
            .query(
                "SELECT created_at FROM events WHERE project_id = ? AND id = ?",
                (rs, row) -> instant(rs, "created_at"),
                projectId,
                eventId)
            .stream()
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Delivery event row is missing"));
    Instant deadline = now.plus(horizon);
    Instant retentionEnd = acceptedAt.plus(EVENT_RETENTION);
    return deadline.isAfter(retentionEnd) ? retentionEnd : deadline;
  }

  // ==================== HELPERS ====================

  /**
   * Where a delivery goes after a result, when it is due again and the reason it records: {@code
   * dueAt} is null unless {@code status} is {@code RETRY_SCHEDULED}.
   */
  private record Schedule(DeliveryStatus status, Instant dueAt, String reasonCode) {}

  /**
   * Whether a retryable or unknown result ends the cycle, and the delivery's reason: {@code
   * DEAD_LETTERED} with {@code RETRY_EXHAUSTED} or {@code RETRY_HORIZON_EXPIRED}, or {@code
   * RETRY_SCHEDULED} with the result's own code.
   */
  private record TerminalDecision(DeliveryStatus status, String reasonCode) {}

  /**
   * The schedule for a retryable or unknown result of {@code d} with the caller's {@code retryAt}
   * and {@code retryCode} (the reason a rescheduled delivery records), judged against the database
   * clock {@code now}. A retry time in the past is clamped to {@code now} (never refused) and then
   * to the cycle deadline; a skew of more than {@link #CLOCK_SKEW_WARNING} is logged at WARN with
   * the delivery's ids and the skew only.
   */
  private static Schedule schedule(Delivery d, Instant retryAt, Instant now, String retryCode) {
    TerminalDecision decision =
        decide(d.cycleDeadline(), d.cycleAttemptCount(), d.maxAttempts(), retryAt, now, retryCode);
    if (decision.status() == DeliveryStatus.DEAD_LETTERED)
      return new Schedule(decision.status(), null, decision.reasonCode());
    Instant dueAt = retryAt;
    if (retryAt.isBefore(now)) {
      Duration skew = Duration.between(retryAt, now);
      if (skew.compareTo(CLOCK_SKEW_WARNING) > 0)
        log.warn(
            "delivery.clock_skew skewMs={} projectId={} deliveryId={}: the retry time lies behind"
                + " the database clock and is clamped to it",
            skew.toMillis(),
            d.projectId(),
            d.id());
      dueAt = now;
    }
    if (dueAt.isAfter(d.cycleDeadline())) dueAt = d.cycleDeadline();
    return new Schedule(decision.status(), dueAt, decision.reasonCode());
  }

  /**
   * The cycle's end after a retryable or unknown result (ADR-018), checked in this order: the
   * attempt budget is used ({@code cycleAttemptCount >= maxAttempts}): {@code RETRY_EXHAUSTED};
   * there is no retry time, the deadline has passed at {@code now}, or the retry time lies after
   * the deadline: {@code RETRY_HORIZON_EXPIRED}; otherwise {@code RETRY_SCHEDULED} with {@code
   * retryCode}.
   */
  private static TerminalDecision decide(
      Instant cycleDeadline,
      int cycleAttemptCount,
      int maxAttempts,
      Instant retryAt,
      Instant now,
      String retryCode) {
    if (cycleAttemptCount >= maxAttempts)
      return new TerminalDecision(DeliveryStatus.DEAD_LETTERED, DeliveryErrorCodes.RETRY_EXHAUSTED);
    if (retryAt == null || !cycleDeadline.isAfter(now) || retryAt.isAfter(cycleDeadline))
      return new TerminalDecision(
          DeliveryStatus.DEAD_LETTERED, DeliveryErrorCodes.RETRY_HORIZON_EXPIRED);
    return new TerminalDecision(DeliveryStatus.RETRY_SCHEDULED, retryCode);
  }

  /**
   * Applies a legal transition to the locked delivery {@code d}. {@code fence} is the caller's
   * lease token on worker paths and {@code null} on housekeeping and cancellation. Under the row
   * lock the statement always matches; if it ever does not, the transaction is rolled back rather
   * than committing an attempt result without its delivery state.
   */
  private void transition(
      Delivery d, DeliveryStatus next, Instant dueAt, String error, Instant now, UUID fence) {
    d.status().requireTransitionTo(next);
    int changed =
        jdbc.update(
            TRANSITION,
            next.name(),
            timestamp(dueAt),
            next.terminal() ? Timestamp.from(now) : null,
            error,
            Timestamp.from(now),
            d.projectId(),
            d.id(),
            d.status().name(),
            fence,
            fence);
    if (changed != 1) throw new IllegalStateException("Delivery transition was fenced");
    // The cycle's end is never before its start (its check); the delivery's own terminal_at has no
    // such check and stays the database clock, so after a clock step it can lie a moment earlier.
    if (next.terminal())
      jdbc.update(
          """
          UPDATE delivery_cycles SET terminal_status=?,terminal_at=GREATEST(?, started_at)
          WHERE project_id=? AND delivery_id=? AND cycle_number=? AND terminal_status IS NULL
          """,
          next.name(),
          Timestamp.from(now),
          d.projectId(),
          d.id(),
          d.cycleNumber());
  }

  /** Locks exactly one delivery row; the only row lock a worker mutation takes first. */
  private Optional<Delivery> lockDelivery(UUID projectId, UUID id) {
    return jdbc
        .query(
            "SELECT * FROM deliveries WHERE project_id=? AND id=? FOR UPDATE",
            (rs, row) -> delivery(rs),
            projectId,
            id)
        .stream()
        .findFirst();
  }

  /** Non-locking read: whether the delivery's endpoint is soft-deleted. */
  private boolean endpointDeleted(Delivery d) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT deleted_at IS NOT NULL FROM endpoints WHERE project_id=? AND id=?",
            Boolean.class,
            d.projectId(),
            d.endpointId()));
  }

  /** Non-locking read of the delivery's endpoint state (no {@code FOR UPDATE} on endpoints). */
  private boolean endpointActive(Delivery d) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM endpoints
              WHERE project_id=? AND id=? AND enabled AND deleted_at IS NULL)
            """,
            Boolean.class,
            d.projectId(),
            d.endpointId()));
  }

  private Instant now() {
    return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
  }

  private static boolean tokenMatches(Delivery d, UUID token) {
    return d.status() == DeliveryStatus.IN_PROGRESS
        && token != null
        && token.equals(d.leaseToken());
  }

  private static boolean owns(Delivery d, UUID token, Instant now) {
    return tokenMatches(d, token) && d.leaseExpiresAt().isAfter(now);
  }

  private static void checkLease(String owner, Duration lease) {
    if (owner == null
        || !owner.matches("[A-Za-z0-9._:-]{1,80}")
        || lease == null
        || lease.compareTo(Duration.ofSeconds(1)) < 0
        || lease.compareTo(Duration.ofMinutes(5)) > 0
        || lease.getNano() != 0) throw new IllegalArgumentException("Invalid delivery lease");
  }

  private static void checkPage(int limit, long offset) {
    if (limit < 1 || limit > 100 || offset < 0)
      throw new IllegalArgumentException("Invalid pagination");
  }

  /**
   * Fails unless a real transaction is active: a lock or a multi-statement change that must commit
   * or roll back with its caller's other writes cannot be left to auto-commit (audit L-23).
   */
  private static void requireActiveTransaction(String operation) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException(operation + " must run inside the caller's transaction");
  }

  /** Runs a data-modifying statement that ends in {@code SELECT count(*)}; returns the count. */
  private int rowCount(String sql, Object... parameters) {
    Integer rows = jdbc.queryForObject(sql, Integer.class, parameters);
    return rows == null ? 0 : rows;
  }

  private static void requireQueuedRowsCancellable() {
    DeliveryStatus.PENDING.requireTransitionTo(DeliveryStatus.CANCELLED);
    DeliveryStatus.RETRY_SCHEDULED.requireTransitionTo(DeliveryStatus.CANCELLED);
  }

  private static void checkHousekeepingBatch(int batch) {
    if (batch < 1 || batch > MAX_HOUSEKEEPING_BATCH)
      throw new IllegalArgumentException("Invalid housekeeping batch");
  }

  private static void checkError(String code) {
    if (code != null && !code.matches("[A-Z0-9_]{1,80}"))
      throw new IllegalArgumentException("Error must be a safe classification code");
  }

  /**
   * A {@code uuid[]} parameter: {@link SqlArrayValue} binds it with {@code
   * Connection.createArrayOf("uuid", values)} and frees the array after the statement.
   */
  private static SqlArrayValue uuidArray(UUID[] values) {
    return new SqlArrayValue("uuid", (Object[]) values);
  }

  /**
   * A {@code timestamptz[]} parameter. Elements are {@link OffsetDateTime}s at UTC: the driver
   * renders array elements as text, and a {@link Timestamp} element would lose its offset and be
   * read in the session time zone.
   */
  private static SqlArrayValue timestampArray(OffsetDateTime[] values) {
    return new SqlArrayValue("timestamptz", (Object[]) values);
  }

  private static Timestamp timestamp(Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  private static Candidate candidate(ResultSet rs) throws SQLException {
    return new Candidate(
        rs.getObject("project_id", UUID.class),
        rs.getObject("endpoint_id", UUID.class),
        rs.getObject("id", UUID.class));
  }

  private static ExpiredLease expiredLease(ResultSet rs) throws SQLException {
    return new ExpiredLease(
        rs.getObject("project_id", UUID.class),
        rs.getObject("id", UUID.class),
        rs.getObject("lease_token", UUID.class),
        rs.getInt("cycle_attempt_count"),
        rs.getInt("max_attempts"),
        instant(rs, "cycle_deadline"));
  }

  private static ReplayTarget replayTarget(ResultSet rs) throws SQLException {
    return new ReplayTarget(
        rs.getString("url"), rs.getBoolean("enabled"), rs.getBoolean("deleted"));
  }

  private static Recovered recovered(ResultSet rs) throws SQLException {
    return new Recovered(
        rs.getObject("project_id", UUID.class),
        rs.getObject("id", UUID.class),
        rs.getInt("cycle_number"),
        DeliveryStatus.valueOf(rs.getString("status")),
        rs.getObject("terminal_at", OffsetDateTime.class));
  }

  /** A locked delivery whose lease expired: what lease recovery needs to choose its target. */
  private record ExpiredLease(
      UUID projectId,
      UUID id,
      UUID leaseToken,
      int cycleAttemptCount,
      int maxAttempts,
      Instant cycleDeadline) {}

  /** A delivery that lease recovery transitioned, as statement C returned it. */
  private record Recovered(
      UUID projectId, UUID id, int cycleNumber, DeliveryStatus status, OffsetDateTime terminalAt) {}

  /** One claim candidate: the head delivery of one endpoint. */
  private record Candidate(UUID projectId, UUID endpointId, UUID id) {
    EndpointKey endpoint() {
      return new EndpointKey(projectId, endpointId);
    }
  }

  /** An endpoint control row's key. */
  private record EndpointKey(UUID projectId, UUID endpointId) {}

  /** The delivery's endpoint as a replay read it under its {@code FOR SHARE} lock. */
  private record ReplayTarget(String url, boolean enabled, boolean deleted) {}
}
