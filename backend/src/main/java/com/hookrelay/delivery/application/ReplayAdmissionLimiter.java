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
   * @return 0 when admitted; otherwise the seconds until the window ends ({@code Retry-After}), at
   *     least 1
   */
  public int acquire(UUID projectId) {
    var admitted =
        jdbc.query(
            """
            INSERT INTO project_replay_limits(project_id, window_end, requests)
            VALUES (?, clock_timestamp() + (? * interval '1 second'), 1)
            ON CONFLICT (project_id) DO UPDATE SET
              requests = CASE WHEN project_replay_limits.window_end <= clock_timestamp()
                         THEN 1 ELSE project_replay_limits.requests + 1 END,
              window_end = CASE WHEN project_replay_limits.window_end <= clock_timestamp()
                           THEN clock_timestamp() + (? * interval '1 second')
                           ELSE project_replay_limits.window_end END
            WHERE project_replay_limits.window_end <= clock_timestamp()
               OR project_replay_limits.requests < ?
            RETURNING requests
            """,
            (rs, row) -> rs.getInt(1),
            projectId,
            policy.windowSeconds(),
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
