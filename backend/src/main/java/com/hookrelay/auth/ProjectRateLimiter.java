package com.hookrelay.auth;

import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Atomic database-backed fixed window; one bounded row per authenticated project. */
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
   */
  public int acquire(UUID projectId) {
    var accepted =
        jdbc.query(
            """
            WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now)
            INSERT INTO project_request_limits AS l (project_id, window_end, requests)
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
