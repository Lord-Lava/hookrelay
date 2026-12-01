package com.hookrelay.delivery.application;

import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The replay quota (ADR-020): an atomic fixed window in {@code project_replay_limits}, one bounded
 * row per authenticated project, shared by every instance. Each call is its own statement outside
 * any replay transaction, so a request counts even when the replay then fails or is an idempotent
 * repeat.
 *
 * <p>The statement is the one {@code ProjectRateLimiter} runs against {@code
 * project_request_limits} (V7); the two are kept separate on purpose (remediation step R5.3 owns
 * the request limiter; sharing one fixed-window helper is a follow-up).
 */
@Service
@EnableConfigurationProperties(ReplayAdmissionProperties.class)
public class ReplayAdmissionLimiter {

  private final JdbcTemplate jdbc;
  private final ReplayAdmissionProperties policy;

  public ReplayAdmissionLimiter(JdbcTemplate jdbc, ReplayAdmissionProperties policy) {
    this.jdbc = jdbc;
    this.policy = policy;
  }

  /**
   * Counts one replay request of {@code projectId} against the current window.
   *
   * <p>The statement reads the database clock once ({@code clock}, materialized) and takes every
   * expiry decision and the new window's end from that one reading. {@code clock_timestamp()} is
   * volatile, so several calls could disagree when the window ends between them: the count could be
   * reset without opening a new window, or a new window opened with the old count (CodeRabbit PR
   * #26 B1).
   *
   * @return 0 when admitted; otherwise the seconds until the window ends ({@code Retry-After}), at
   *     least 1
   */
  public int acquire(UUID projectId) {
    var admitted =
        jdbc.query(
            """
            WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now)
            INSERT INTO project_replay_limits AS l (project_id, window_end, requests)
            SELECT ?, clock.now + (? * interval '1 second'), 1 FROM clock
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
    if (!admitted.isEmpty()) return 0;
    return jdbc.queryForObject(
        """
        SELECT greatest(1, ceil(extract(epoch FROM window_end - clock_timestamp())))::integer
        FROM project_replay_limits WHERE project_id = ?
        """,
        Integer.class,
        projectId);
  }
}
