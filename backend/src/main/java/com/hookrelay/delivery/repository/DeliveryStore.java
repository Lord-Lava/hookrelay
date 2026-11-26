package com.hookrelay.delivery.repository;

import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Scoped persistence primitives for deliveries, not a dispatcher or retry policy (ADR-017). No
 * method performs network I/O.
 *
 * <p>Claiming. {@link #claimBatch} runs three statements in one READ COMMITTED transaction: (1)
 * select the head delivery of every endpoint with due work, at most {@code perProjectBatch} per
 * project, oldest first; (2) lock those endpoints' {@code endpoint_dispatch_controls} rows {@code
 * FOR UPDATE SKIP LOCKED}, which is the fleet-wide per-endpoint exclusion; (3) claim the heads
 * whose control row this transaction locked with one fenced {@code UPDATE ... RETURNING}. Statement
 * 3 is separate from statement 2 so that it runs with a fresh snapshot and sees an {@code
 * IN_PROGRESS} row that another instance committed after statement 1.
 *
 * <p>Canonical lock order: {@code endpoint_dispatch_controls} rows (ascending {@code endpoint_id})
 * → {@code endpoints} → {@code deliveries} → {@code delivery_attempts} → {@code delivery_cycles}.
 * Claims never wait on a control row (they skip it) and never lock an {@code endpoints} row. Every
 * other mutation locks exactly one {@code deliveries} row ({@code FOR UPDATE}), checks its fences
 * in Java against the database clock and then writes that delivery's attempt and cycle rows;
 * endpoint state is read without a lock. No method reads or writes the deprecated {@code
 * project_dispatch_controls} table.
 */
@Repository
public class DeliveryStore {

  /** Most rows one claim may return; the dispatcher asks for at most its free workers. */
  static final int MAX_CLAIM_BATCH = 1000;

  /** Most endpoint control rows one {@link #ensureControlRows()} call inserts. */
  static final int CONTROL_HEAL_BATCH = 1000;

  /**
   * Statement 1: the claim candidates. Package-private for the EXPLAIN plan test.
   *
   * <p>Parameters: saturated project ids ({@code uuid[]}, never null), {@code perProjectBatch},
   * {@code limit}. For every enabled, nondeleted endpoint whose project is not saturated and that
   * has no {@code IN_PROGRESS} delivery, the lateral probe picks its head: the oldest delivery by
   * {@code (next_attempt_at, created_at, id)} that is due, inside its cycle deadline and below its
   * attempt budget. The heads are ranked per project, at most {@code perProjectBatch} per project
   * survive, and the oldest {@code limit} of those are returned.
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
   * Statement 2: the fleet-wide per-endpoint exclusion. Locks the candidates' control rows in
   * {@code endpoint_id} order and skips rows another transaction holds; the locks last until
   * commit.
   */
  private static final String LOCK_ENDPOINT_CONTROLS =
      """
      SELECT c.project_id, c.endpoint_id
      FROM endpoint_dispatch_controls c
      JOIN unnest(?::uuid[], ?::uuid[]) AS s(project_id, endpoint_id)
        ON s.project_id = c.project_id AND s.endpoint_id = c.endpoint_id
      ORDER BY c.endpoint_id
      FOR UPDATE OF c SKIP LOCKED
      """;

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

  /** The statuses a claim moves to {@code IN_PROGRESS}; checked against the domain rules. */
  private static final List<DeliveryStatus> CLAIMABLE =
      List.of(DeliveryStatus.PENDING, DeliveryStatus.RETRY_SCHEDULED);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final RetryScheduler retryScheduler;

  public DeliveryStore(
      JdbcTemplate jdbc, TransactionTemplate transactions, RetryScheduler retryScheduler) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.retryScheduler = retryScheduler;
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

  /**
   * Lists in-progress deliveries with expired leases for recovery. Callers should reclaim each with
   * {@link #recoverExpired(UUID, UUID, UUID)}.
   */
  public List<Delivery> listExpiredLeases(Instant now, int limit) {
    if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid limit");
    return jdbc.query(
        """
        SELECT * FROM deliveries
        WHERE status = 'IN_PROGRESS'
          AND lease_expires_at IS NOT NULL
          AND lease_expires_at <= ?
        ORDER BY lease_expires_at ASC, created_at ASC, id ASC
        LIMIT ?
        """,
        (rs, row) -> delivery(rs),
        Timestamp.from(now),
        limit);
  }

  /**
   * Lists expired deliveries whose cycle deadline has passed but are still pending or
   * retry-scheduled. Callers should expire them via {@link #expireHorizon(UUID, UUID)}.
   */
  public List<Delivery> listExpiredDeliveries(Instant now, int limit) {
    if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid limit");
    return jdbc.query(
        """
        SELECT * FROM deliveries
        WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
          AND cycle_deadline IS NOT NULL
          AND cycle_deadline <= ?
        ORDER BY cycle_deadline ASC, created_at ASC, id ASC
        LIMIT ?
        """,
        (rs, row) -> delivery(rs),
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
        (rs, row) ->
            DeliveryCycle.builder()
                .deliveryId(id)
                .number(rs.getInt("cycle_number"))
                .startedAt(instant(rs, "started_at"))
                .deadline(instant(rs, "deadline"))
                .policyVersion(rs.getString("policy_version"))
                .maxAttempts(rs.getInt("max_attempts"))
                .terminalStatus(
                    rs.getString("terminal_status") == null
                        ? null
                        : DeliveryStatus.valueOf(rs.getString("terminal_status")))
                .terminalAt(instant(rs, "terminal_at"))
                .build(),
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
   * are skipped for this call; the call never waits for them.
   *
   * @param owner lease owner written to the rows, {@code [A-Za-z0-9._:-]{1,80}}
   * @param lease lease length, whole seconds from 1 s to 5 min
   * @param free most rows to claim, 1 to {@value #MAX_CLAIM_BATCH}
   * @param perProjectBatch most rows of one project, 1 to {@value #MAX_CLAIM_BATCH}
   * @param saturatedProjects projects to skip; may be empty, never null
   */
  public List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects) {
    return claimBatch(owner, lease, free, perProjectBatch, saturatedProjects, () -> {});
  }

  /**
   * {@link #claimBatch(String, Duration, int, int, Collection)} with a test hook that runs inside
   * the claim transaction after statement 1 and before statement 2. Tests only; production code
   * calls the public overload.
   */
  List<Delivery> claimBatch(
      String owner,
      Duration lease,
      int free,
      int perProjectBatch,
      Collection<UUID> saturatedProjects,
      Runnable afterCandidates) {
    checkLease(owner, lease);
    if (free < 1
        || free > MAX_CLAIM_BATCH
        || perProjectBatch < 1
        || perProjectBatch > MAX_CLAIM_BATCH)
      throw new IllegalArgumentException("Invalid claim batch");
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
              free);
      afterCandidates.run();
      return lockAndClaim(candidates, owner, lease);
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
      return lockAndClaim(candidates, owner, lease).stream().findFirst();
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

  /** Statements 2 and 3 of a claim, in the caller's transaction; keeps the candidates' order. */
  private List<Delivery> lockAndClaim(List<Candidate> candidates, String owner, Duration lease) {
    if (candidates.isEmpty()) return List.of();
    CLAIMABLE.forEach(status -> status.requireTransitionTo(DeliveryStatus.IN_PROGRESS));
    List<EndpointKey> locked =
        jdbc.query(
            LOCK_ENDPOINT_CONTROLS,
            (rs, row) ->
                new EndpointKey(
                    rs.getObject("project_id", UUID.class),
                    rs.getObject("endpoint_id", UUID.class)),
            uuidArray(candidates.stream().map(Candidate::projectId).toArray(UUID[]::new)),
            uuidArray(candidates.stream().map(Candidate::endpointId).toArray(UUID[]::new)));
    Set<EndpointKey> lockedEndpoints = new HashSet<>(locked);
    List<Candidate> claimable =
        candidates.stream().filter(c -> lockedEndpoints.contains(c.endpoint())).toList();
    if (claimable.isEmpty()) return List.of();
    List<Delivery> claimed =
        jdbc.query(
            CLAIM_UPDATE,
            (rs, row) -> delivery(rs),
            owner,
            lease.toSeconds(),
            uuidArray(claimable.stream().map(Candidate::projectId).toArray(UUID[]::new)),
            uuidArray(claimable.stream().map(Candidate::id).toArray(UUID[]::new)));
    Map<UUID, Integer> order = new HashMap<>();
    for (int index = 0; index < claimable.size(); index++)
      order.put(claimable.get(index).id(), index);
    return claimed.stream().sorted(Comparator.comparing(d -> order.get(d.id()))).toList();
  }

  // ==================== WORKER MUTATIONS ====================

  public Optional<DeliveryAttempt> startAttempt(UUID projectId, UUID id, UUID token) {
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return Optional.empty();
      Delivery d = locked.get();
      Instant now = now();
      if (!owns(d, token, now)
          || !d.cycleDeadline().isAfter(now)
          || d.cycleAttemptCount() >= d.maxAttempts()
          || !endpointActive(d)) return Optional.empty();
      if (jdbc.queryForObject(
              """
              SELECT count(*) FROM delivery_attempts WHERE project_id=? AND delivery_id=? AND outcome='STARTED'
              """,
              Integer.class,
              projectId,
              id)
          != 0) return Optional.empty();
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
          .findFirst();
    });
  }

  /** Stores a caller-classified result and due time; deliberately does not calculate retries. */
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
      var target =
          outcome == AttemptOutcome.SUCCEEDED
              ? DeliveryStatus.DELIVERED
              : retryTarget(d, retryAt, now);
      int changed =
          jdbc.update(
              """
              UPDATE delivery_attempts SET outcome=?, http_status=?, duration_ms=?, error_code=?, completed_at=?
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
      transition(
          d,
          target,
          target == DeliveryStatus.RETRY_SCHEDULED ? retryAt : null,
          errorCode,
          now,
          token);
      return true;
    });
  }

  /**
   * Expires only the exact old claim. Recovery scheduling/classification is supplied by later code.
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
          UPDATE delivery_attempts SET outcome='UNKNOWN', completed_at=?, error_code='LEASE_EXPIRED'
          WHERE project_id=? AND delivery_id=? AND lease_token=? AND outcome='STARTED'
          """,
          Timestamp.from(now),
          projectId,
          id,
          token);
      Instant retryAt = retryScheduler.nextAttemptAt(d.cycleAttemptCount() + 1, null, now);
      DeliveryStatus target = retryTarget(d, retryAt, now);
      transition(
          d,
          target,
          target == DeliveryStatus.RETRY_SCHEDULED ? retryAt : null,
          "LEASE_EXPIRED",
          now,
          token);
      return true;
    });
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
   * must still release the claim instead of waiting for lease recovery.
   *
   * <p>The delivery moves to {@code RETRY_SCHEDULED} at {@code retryAt}, or to {@code
   * DEAD_LETTERED} when {@code retryAt} is null, lies after the cycle deadline, or the cycle is
   * exhausted. Either way the lease columns are cleared and {@code last_error_code} records {@code
   * errorCode}. Attempt rows and attempt counters are never touched. {@code retryAt} must not lie
   * in the past relative to the database clock.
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
      DeliveryStatus target = retryTarget(d, retryAt, now);
      transition(
          d,
          target,
          target == DeliveryStatus.RETRY_SCHEDULED ? retryAt : null,
          errorCode,
          now,
          token);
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
          UPDATE delivery_attempts SET outcome='ABORTED',completed_at=?,error_code=?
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

  /** Expires queued work without inventing a transport attempt, including disabled endpoints. */
  public boolean expireHorizon(UUID projectId, UUID id) {
    return transactions.execute(tx -> {
      var locked = lockDelivery(projectId, id);
      if (locked.isEmpty()) return false;
      Delivery d = locked.get();
      Instant now = now();
      if ((d.status() != DeliveryStatus.PENDING && d.status() != DeliveryStatus.RETRY_SCHEDULED)
          || d.cycleDeadline().isAfter(now)) return false;
      transition(d, DeliveryStatus.DEAD_LETTERED, null, "RETRY_HORIZON_EXPIRED", now, null);
      return true;
    });
  }

  // ==================== HELPERS ====================

  private DeliveryStatus retryTarget(Delivery d, Instant retryAt, Instant now) {
    if (retryAt == null
        || !d.cycleDeadline().isAfter(now)
        || d.cycleAttemptCount() >= d.maxAttempts()
        || retryAt.isAfter(d.cycleDeadline())) return DeliveryStatus.DEAD_LETTERED;
    if (retryAt.isBefore(now))
      throw new IllegalArgumentException("Retry time must not be in the past");
    return DeliveryStatus.RETRY_SCHEDULED;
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
    if (next.terminal())
      jdbc.update(
          """
          UPDATE delivery_cycles SET terminal_status=?,terminal_at=?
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

  private static boolean owns(Delivery d, UUID token, Instant now) {
    return d.status() == DeliveryStatus.IN_PROGRESS
        && token != null
        && token.equals(d.leaseToken())
        && d.leaseExpiresAt().isAfter(now);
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

  private static Timestamp timestamp(Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  private static Candidate candidate(ResultSet rs) throws SQLException {
    return new Candidate(
        rs.getObject("project_id", UUID.class),
        rs.getObject("endpoint_id", UUID.class),
        rs.getObject("id", UUID.class));
  }

  private static Delivery delivery(ResultSet rs) throws SQLException {
    return Delivery.builder()
        .id(rs.getObject("id", UUID.class))
        .projectId(rs.getObject("project_id", UUID.class))
        .eventId(rs.getObject("event_id", UUID.class))
        .endpointId(rs.getObject("endpoint_id", UUID.class))
        .destinationUrl(rs.getString("destination_url"))
        .status(DeliveryStatus.valueOf(rs.getString("status")))
        .attemptCount(rs.getInt("attempt_count"))
        .cycleNumber(rs.getInt("cycle_number"))
        .cycleAttemptCount(rs.getInt("cycle_attempt_count"))
        .nextAttemptAt(instant(rs, "next_attempt_at"))
        .leaseOwner(rs.getString("lease_owner"))
        .leaseToken(rs.getObject("lease_token", UUID.class))
        .leaseExpiresAt(instant(rs, "lease_expires_at"))
        .cycleStartedAt(instant(rs, "cycle_started_at"))
        .cycleDeadline(instant(rs, "cycle_deadline"))
        .policyVersion(rs.getString("policy_version"))
        .maxAttempts(rs.getInt("max_attempts"))
        .terminalAt(instant(rs, "terminal_at"))
        .lastErrorCode(rs.getString("last_error_code"))
        .createdAt(instant(rs, "created_at"))
        .updatedAt(instant(rs, "updated_at"))
        .build();
  }

  private static DeliveryAttempt attempt(ResultSet rs) throws SQLException {
    return DeliveryAttempt.builder()
        .id(rs.getObject("id", UUID.class))
        .projectId(rs.getObject("project_id", UUID.class))
        .deliveryId(rs.getObject("delivery_id", UUID.class))
        .attemptNumber(rs.getInt("attempt_number"))
        .cycleNumber(rs.getInt("cycle_number"))
        .leaseToken(rs.getObject("lease_token", UUID.class))
        .startedAt(instant(rs, "started_at"))
        .completedAt(instant(rs, "completed_at"))
        .outcome(AttemptOutcome.valueOf(rs.getString("outcome")))
        .httpStatus(rs.getObject("http_status", Integer.class))
        .durationMs(rs.getObject("duration_ms", Long.class))
        .errorCode(rs.getString("error_code"))
        .build();
  }

  /** One claim candidate: the head delivery of one endpoint. */
  private record Candidate(UUID projectId, UUID endpointId, UUID id) {
    EndpointKey endpoint() {
      return new EndpointKey(projectId, endpointId);
    }
  }

  /** An endpoint control row's key. */
  private record EndpointKey(UUID projectId, UUID endpointId) {}
}
