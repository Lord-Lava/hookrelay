package com.hookrelay.auth;

import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Atomic database-backed fixed window; one bounded row per authenticated project.
 *
 * <p>Every request of a project writes that one row, and PostgreSQL keeps a row locked until the
 * writer's commit has ended. The charge therefore commits asynchronously ({@code synchronous_commit
 * = off} for its own transaction, set by the statement itself): it releases the row without waiting
 * for the WAL flush, so a slow flush no longer queues a project's requests on the row, each with a
 * pooled connection in hand (staging game day 3, defect R9.2-GD3-GD1-POOL; ADR-011 amendment of
 * 2026-12-27).
 *
 * <p>The limit is unchanged while the server runs: row lock, visibility and count do not depend on
 * the flush. A server crash can lose the charges of about the last three {@code wal_writer_delay}
 * (600 ms by default) plus the time a flush is stalled at that moment, but never the charge of an
 * accepted event: the event's own commit is synchronous and later in the WAL, which is flushed in
 * order.
 */
@Service
@EnableConfigurationProperties(RateLimitProperties.class)
public class ProjectRateLimiter {
  private final JdbcTemplate jdbc;
  private final RateLimitProperties policy;

  public ProjectRateLimiter(JdbcTemplate jdbc, RateLimitProperties policy) {
    this.jdbc = jdbc;
    this.policy = policy;
  }

  /**
   * Zero means allowed; positive values are Retry-After seconds. The admission statement reads the
   * database clock once and takes every expiry decision from that reading, as {@code
   * ReplayAdmissionLimiter} does (CodeRabbit PR #26 B1).
   *
   * @throws IllegalStateException when called inside a transaction, whose commit the statement
   *     would make asynchronous; nothing was counted
   */
  public int acquire(UUID projectId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("A request is charged outside a transaction");
    }
    var accepted =
        jdbc.query(
            """
            WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now),
            asynchronous_commit AS MATERIALIZED (
              SELECT set_config('synchronous_commit', 'off', true))
            INSERT INTO project_request_limits AS l (project_id, window_end, requests)
            SELECT ?, clock.now + (? * interval '1 second'), 1 FROM clock, asynchronous_commit
            ON CONFLICT (project_id) DO UPDATE SET
              requests = CASE WHEN l.window_end <= (SELECT now FROM clock)
                         THEN 1 ELSE l.requests + 1 END,
              window_end = CASE WHEN l.window_end <= (SELECT now FROM clock)
                           THEN EXCLUDED.window_end ELSE l.window_end END
            WHERE l.window_end <= (SELECT now FROM clock) OR l.requests < ?
            RETURNING requests
            """,
            (rs, row) -> rs.getInt(1),
            projectId,
            policy.windowSeconds(),
            policy.requests());
    if (!accepted.isEmpty()) return 0;
    return jdbc.queryForObject(
        """
        SELECT greatest(1, ceil(extract(epoch FROM window_end - clock_timestamp())))::integer
        FROM project_request_limits WHERE project_id = ?
        """,
        Integer.class,
        projectId);
  }
}
