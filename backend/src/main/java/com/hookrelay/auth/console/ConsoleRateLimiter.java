package com.hookrelay.auth.console;

import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleRateLimitProperties;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The console's per-user request window ({@code docs/AUTH_PLAN.md} step A.8, H; ADR-030 amendment):
 * at most {@code hookrelay.console.rate-limit.requests} console requests per user in each fixed
 * window of {@code window-seconds}, counted in {@code console_request_limits} (V35), one row per
 * user, shared by every instance. {@code ConsoleUserInterceptor} charges every console request
 * once, after the user is resolved and before the permission check or any context is set.
 * Unauthenticated floods never reach it: the edge (ruling X-19) and Keycloak handle them, and the
 * subject is always an authenticated user ID. Console requests are never charged by the machine
 * API's project allowance ({@code ProjectRateLimiter}), and machine requests never by this one.
 *
 * <p>The charge is one autocommitted statement in the shape of {@code ProjectRateLimiter.acquire}:
 * it reads the database clock once ({@code clock}, materialized) and takes every expiry decision
 * and the new window's end from that reading. A database failure propagates (a 503 through {@code
 * DatabaseUnavailability}), never an admission.
 */
public class ConsoleRateLimiter {

  private static final String ACQUIRE =
      """
      WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now)
      INSERT INTO console_request_limits AS l (user_id, window_end, requests)
      SELECT ?, clock.now + (? * interval '1 second'), 1 FROM clock
      ON CONFLICT (user_id) DO UPDATE SET
        requests = CASE WHEN l.window_end <= (SELECT now FROM clock)
                   THEN 1 ELSE l.requests + 1 END,
        window_end = CASE WHEN l.window_end <= (SELECT now FROM clock)
                     THEN EXCLUDED.window_end ELSE l.window_end END
      WHERE l.window_end <= (SELECT now FROM clock) OR l.requests < ?
      RETURNING requests
      """;

  private static final String RETRY_AFTER =
      """
      SELECT greatest(1, ceil(extract(epoch FROM window_end - clock_timestamp())))::integer
      FROM console_request_limits WHERE user_id = ?
      """;

  private final JdbcTemplate jdbc;
  private final ConsoleRateLimitProperties policy;

  public ConsoleRateLimiter(JdbcTemplate jdbc, ConsoleProperties properties) {
    this.jdbc = jdbc;
    this.policy = properties.rateLimit();
  }

  /**
   * Counts one console request of {@code userId} against its current window.
   *
   * @throws ConsoleRateLimitedException when the window's requests are used; nothing was counted
   */
  public void acquire(UUID userId) {
    Objects.requireNonNull(userId, "userId");
    var admitted =
        jdbc.query(
            ACQUIRE, (rs, row) -> rs.getInt(1), userId, policy.windowSeconds(), policy.requests());
    if (!admitted.isEmpty()) {
      return;
    }
    Integer retryAfter = jdbc.queryForObject(RETRY_AFTER, Integer.class, userId);
    throw new ConsoleRateLimitedException(retryAfter == null ? 1 : retryAfter);
  }
}
