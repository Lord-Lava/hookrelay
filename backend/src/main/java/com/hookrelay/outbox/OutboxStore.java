package com.hookrelay.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox persistence for the publisher (ADR-003, ADR-021). Rows are claimed fleet-wide by design:
 * the publisher works for every tenant, so these statements carry no project predicate; the lease
 * owner ({@code locked_by}) fences every write after the claim.
 *
 * <p>Every method is one short statement; the claim always runs in a transaction of its own. None
 * of them may run inside a caller's transaction that also performs broker I/O.
 */
@Repository
public class OutboxStore {

  /** Largest batch one claim, recovery or mark statement handles. */
  public static final int MAX_BATCH = 500;

  /** Backlog counts saturate above this value (see {@link BacklogSample}). */
  public static final int BACKLOG_COUNT_CAP = 100_000;

  private static final int MAX_OWNER_LENGTH = 80;

  /**
   * Expired leases: IN_FLIGHT rows whose owner neither marked nor released them in time (a crash,
   * or a database failure after publishing). Read in lease-expiry order through {@code
   * idx_outbox_inflight_expiry}; recovered rows become claimable at once.
   */
  private static final String RECOVER_EXPIRED_LEASES_SQL =
      """
      WITH expired AS MATERIALIZED (
          SELECT id
          FROM outbox_messages
          WHERE status = 'IN_FLIGHT' AND locked_until <= now()
          ORDER BY locked_until
          LIMIT ?
          FOR UPDATE SKIP LOCKED
      )
      UPDATE outbox_messages AS o
      SET status = 'PENDING', locked_by = NULL, locked_until = NULL, last_error = 'lease_expired'
      WHERE o.id = ANY (ARRAY(SELECT e.id FROM expired e))
      """;

  /**
   * The batch claim. The MATERIALIZED CTE runs the {@code LIMIT ... FOR UPDATE SKIP LOCKED} scan of
   * {@code idx_outbox_pending_due} exactly once, in index order, before the UPDATE; the UPDATE
   * finds the locked rows through the primary key as an array, which keeps the primary-key path
   * even in a generic plan (a join with the CTE would be estimated at 10 % of the table and
   * hash-joined over a sequential scan). Placeholders, in order: batch size, owner, lease seconds.
   */
  private static final String CLAIM_BATCH_SQL =
      """
      WITH candidate AS MATERIALIZED (
          SELECT id
          FROM outbox_messages
          WHERE status = 'PENDING' AND available_at <= now()
          ORDER BY available_at, created_at
          LIMIT ?
          FOR UPDATE SKIP LOCKED
      )
      UPDATE outbox_messages AS o
      SET status = 'IN_FLIGHT',
          locked_by = ?,
          locked_until = now() + (? * interval '1 second'),
          publish_attempts = o.publish_attempts + 1
      WHERE o.id = ANY (ARRAY(SELECT c.id FROM candidate c))
      RETURNING o.id, o.payload::text AS payload_json, o.publish_attempts, o.available_at,
          o.created_at
      """;

  /** Fenced on status and owner: a row another owner took since the claim is left untouched. */
  private static final String MARK_PUBLISHED_SQL =
      """
      UPDATE outbox_messages
      SET status = 'PUBLISHED', published_at = now(), locked_by = NULL, locked_until = NULL,
          last_error = NULL
      WHERE id = ANY (?) AND status = 'IN_FLIGHT' AND locked_by = ?
      RETURNING id
      """;

  private static final String RELEASE_FOR_RETRY_SQL =
      """
      UPDATE outbox_messages
      SET status = 'PENDING', available_at = now() + (? * interval '1 second'),
          locked_by = NULL, locked_until = NULL, last_error = ?
      WHERE id = ? AND status = 'IN_FLIGHT' AND locked_by = ?
      """;

  /**
   * Three saturating counts through the partial indexes, and the age of the oldest unpublished row:
   * the minimum {@code created_at} of the PENDING and IN_FLIGHT rows is the first entry of {@code
   * idx_outbox_unpublished_created} (V23), one index probe whatever the backlog. The age is not
   * taken from {@code available_at}: every failed publish pushes that forward by its backoff, so
   * during a broker outage it reported minutes for rows that had waited much longer (finding F4).
   * The delayed count ({@code PENDING} rows with {@code available_at > now()}, R9.2-GD2-DRAIN)
   * returns at most the cap, like the others. With few delayed rows, the usual case, it is a range
   * scan of {@code idx_outbox_pending_due} that reads only those rows; when the planner expects
   * many it may scan sequentially, as the PENDING count does. Placeholders: the three caps.
   */
  private static final String BACKLOG_SAMPLE_SQL =
      """
      SELECT
          (SELECT count(*) FROM (
              SELECT 1 FROM outbox_messages WHERE status = 'PENDING' LIMIT ?) pending) AS pending,
          (SELECT count(*) FROM (
              SELECT 1 FROM outbox_messages WHERE status = 'IN_FLIGHT' LIMIT ?) in_flight)
              AS in_flight,
          (SELECT GREATEST(0, COALESCE(
                  extract(epoch FROM clock_timestamp() - min(created_at)), 0))
              FROM outbox_messages WHERE status <> 'PUBLISHED') AS oldest_unpublished_age_seconds,
          (SELECT count(*) FROM (
              SELECT 1 FROM outbox_messages WHERE status = 'PENDING' AND available_at > now()
              LIMIT ?) delayed) AS delayed
      """;

  private static final Comparator<ClaimedRow> CLAIM_ORDER =
      Comparator.comparing(ClaimedRow::availableAt).thenComparing(ClaimedRow::createdAt);

  private final JdbcTemplate jdbcTemplate;
  private final TransactionTemplate claimTransaction;

  public OutboxStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate) {
    this.jdbcTemplate = jdbcTemplate;
    // The claim always commits on its own, even if a caller had a transaction open.
    claimTransaction = new TransactionTemplate(transactionTemplate.getTransactionManager());
    claimTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** The claim statement exactly as {@link #claimBatch} issues it (for the plan test). */
  static String claimStatement() {
    return CLAIM_BATCH_SQL;
  }

  /** The recovery statement exactly as {@link #recoverExpiredLeases} issues it. */
  static String recoveryStatement() {
    return RECOVER_EXPIRED_LEASES_SQL;
  }

  /** The backlog sample exactly as {@link #backlogSample} issues it (for the plan test). */
  static String backlogSampleStatement() {
    return BACKLOG_SAMPLE_SQL;
  }

  /**
   * Leases up to {@code batch} due PENDING rows to {@code owner} for {@code leaseSeconds} and
   * increments their {@code publish_attempts}; rows locked by a concurrent claim are skipped. The
   * claim runs in a transaction of its own that commits before this method returns.
   *
   * @return the claimed rows in due order, at most {@code batch}
   */
  public List<OutboxMessage> claimBatch(String owner, int leaseSeconds, int batch) {
    checkOwner(owner);
    checkBatch(batch);
    if (leaseSeconds < 1) {
      throw new IllegalArgumentException("Outbox lease must be at least one second");
    }
    List<ClaimedRow> claimed =
        claimTransaction.execute(status ->
            jdbcTemplate.query(
                CLAIM_BATCH_SQL, OutboxStore::claimedRow, batch, owner, leaseSeconds));
    return claimed.stream().sorted(CLAIM_ORDER).map(ClaimedRow::message).toList();
  }

  /**
   * Returns up to {@code batch} IN_FLIGHT rows whose lease expired to PENDING with {@code
   * last_error = 'lease_expired'}, claimable at once.
   *
   * @return the number of rows recovered
   */
  public int recoverExpiredLeases(int batch) {
    checkBatch(batch);
    return jdbcTemplate.update(RECOVER_EXPIRED_LEASES_SQL, batch);
  }

  /**
   * Marks the rows of {@code ids} that {@code owner} still holds as PUBLISHED.
   *
   * @return the ids actually marked; an id missing from the result lost its lease (another owner
   *     took it, or lease recovery returned it to PENDING) and will be published again
   */
  public List<UUID> markPublished(List<UUID> ids, String owner) {
    checkOwner(owner);
    if (ids.isEmpty()) {
      return List.of();
    }
    if (ids.size() > MAX_BATCH) {
      throw new IllegalArgumentException("At most " + MAX_BATCH + " outbox rows per mark");
    }
    return jdbcTemplate.query(
        MARK_PUBLISHED_SQL,
        (rs, row) -> rs.getObject("id", UUID.class),
        new SqlArrayValue("uuid", ids.toArray()),
        owner);
  }

  /**
   * Returns a row {@code owner} still holds to PENDING, due in {@code delaySeconds}, recording
   * {@code reason} in {@code last_error}.
   *
   * @return {@code false} when the row was no longer held by {@code owner}
   */
  public boolean releaseForRetry(UUID id, String owner, long delaySeconds, PublishFailure reason) {
    checkOwner(owner);
    if (reason == PublishFailure.LEASE_LOST) {
      throw new IllegalArgumentException("A row whose lease was lost cannot be released");
    }
    if (delaySeconds < 0) {
      throw new IllegalArgumentException("Outbox retry delay must not be negative");
    }
    return jdbcTemplate.update(RELEASE_FOR_RETRY_SQL, delaySeconds, reason.code(), id, owner) == 1;
  }

  /**
   * Samples the backlog: saturating PENDING, IN_FLIGHT and delayed (PENDING, not due yet) counts
   * and the oldest unpublished age.
   */
  public BacklogSample backlogSample() {
    return jdbcTemplate.queryForObject(
        BACKLOG_SAMPLE_SQL,
        (rs, row) ->
            new BacklogSample(
                rs.getLong("pending"),
                rs.getLong("in_flight"),
                rs.getDouble("oldest_unpublished_age_seconds"),
                rs.getLong("delayed")),
        BACKLOG_COUNT_CAP + 1,
        BACKLOG_COUNT_CAP + 1,
        BACKLOG_COUNT_CAP + 1);
  }

  private static void checkOwner(String owner) {
    if (owner == null || owner.isBlank() || owner.length() > MAX_OWNER_LENGTH) {
      throw new IllegalArgumentException("Outbox lease owner must be 1 to 80 characters");
    }
  }

  private static void checkBatch(int batch) {
    if (batch < 1 || batch > MAX_BATCH) {
      throw new IllegalArgumentException("Outbox batch must be from 1 to " + MAX_BATCH);
    }
  }

  private static ClaimedRow claimedRow(ResultSet rs, int row) throws SQLException {
    return new ClaimedRow(
        new OutboxMessage(
            rs.getObject("id", UUID.class),
            rs.getString("payload_json"),
            rs.getInt("publish_attempts")),
        rs.getTimestamp("available_at").toInstant(),
        rs.getTimestamp("created_at").toInstant());
  }

  private record ClaimedRow(OutboxMessage message, Instant availableAt, Instant createdAt) {}
}
