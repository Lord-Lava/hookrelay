package com.hookrelay.auth.console;

import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleRateLimitProperties;
import com.hookrelay.console.ConsoleRateLimitProperties.ActionQuota;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The console's per-action quotas ({@code docs/AUTH_PLAN.md} step A.8, G; ADR-030 amendment): each
 * {@link ConsoleAction} at most {@code limit} times per subject in each fixed {@code window},
 * counted in {@code console_action_limits} (V35), one row per action and subject, shared by every
 * instance. The subject is always an authenticated ID (the console user, or the organization or
 * project the permission interceptor authorized), so one user cannot use another's quota. In {@code
 * auth.console}, so that {@code auth.apikey}, {@code auth.user}, {@code organization}, {@code
 * endpoint} and the billing steps can all call it without depending on {@code organization}
 * (Section 5.11).
 *
 * <p>The charging rule decides where a caller charges ({@link ConsoleAction#chargedOnAttempt()}),
 * and this class enforces it, so a misplaced charge fails instead of counting wrongly:
 *
 * <ul>
 *   <li>charge-on-attempt ({@code invitation-accept}, {@code account-delete}, {@code
 *       checkout-start}): called with no transaction active, so the statement commits on its own
 *       before the operation's transaction begins; a failed attempt still counts and the request
 *       holds one pool connection at a time;
 *   <li>charge-on-success (every other action): called inside the operation's transaction as its
 *       first statement, before the user and organization locks (Section 5.6, "Combined order");
 *       the row lock it takes serializes one subject's operations, and the count commits or rolls
 *       back with the operation, so a failed operation is not charged.
 * </ul>
 *
 * <p>The statement is {@code ProjectRateLimiter.acquire}'s shape: the database clock is read once.
 * A database failure propagates (a 503), never an admission. A refusal counts {@code
 * hookrelay.console.requests{outcome="rate_limited"}}.
 */
public class ConsoleActionLimiter {

  private static final String ACQUIRE =
      """
      WITH clock AS MATERIALIZED (SELECT clock_timestamp() AS now)
      INSERT INTO console_action_limits AS l (action, subject_id, window_end, count)
      SELECT ?, ?, clock.now + (? * interval '1 second'), 1 FROM clock
      ON CONFLICT (action, subject_id) DO UPDATE SET
        count = CASE WHEN l.window_end <= (SELECT now FROM clock)
                THEN 1 ELSE l.count + 1 END,
        window_end = CASE WHEN l.window_end <= (SELECT now FROM clock)
                     THEN EXCLUDED.window_end ELSE l.window_end END
      WHERE l.window_end <= (SELECT now FROM clock) OR l.count < ?
      RETURNING count
      """;

  private static final String RETRY_AFTER =
      """
      SELECT greatest(1, ceil(extract(epoch FROM window_end - clock_timestamp())))::integer
      FROM console_action_limits WHERE action = ? AND subject_id = ?
      """;

  private final JdbcTemplate jdbc;
  private final ConsoleRateLimitProperties policy;
  private final ConsoleRequestMetrics metrics;

  public ConsoleActionLimiter(
      JdbcTemplate jdbc, ConsoleProperties properties, ConsoleRequestMetrics metrics) {
    this.jdbc = jdbc;
    this.policy = properties.rateLimit();
    this.metrics = metrics;
  }

  /**
   * Charges one {@code action} of {@code subjectId} against its current window.
   *
   * @param subjectId the action's {@link ConsoleAction#subject()}: an authenticated user,
   *     organization or project ID
   * @throws ConsoleRateLimitedException when the window's quota is used; nothing was counted
   * @throws IllegalStateException when called where the charging rule does not allow: a
   *     charge-on-attempt action inside a transaction, or a charge-on-success action outside one
   */
  public void acquire(ConsoleAction action, UUID subjectId) {
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(subjectId, "subjectId");
    boolean inTransaction = TransactionSynchronizationManager.isActualTransactionActive();
    if (action.chargedOnAttempt() && inTransaction) {
      throw new IllegalStateException(
          action.key() + " is charged on attempt, before the operation's transaction");
    }
    if (!action.chargedOnAttempt() && !inTransaction) {
      throw new IllegalStateException(
          action.key() + " is charged on success, inside the operation's transaction");
    }
    ActionQuota quota = policy.quota(action);
    var admitted =
        jdbc.query(
            ACQUIRE,
            (rs, row) -> rs.getInt(1),
            action.key(),
            subjectId,
            quota.windowSeconds(),
            quota.limit());
    if (!admitted.isEmpty()) {
      return;
    }
    Integer retryAfter = jdbc.queryForObject(RETRY_AFTER, Integer.class, action.key(), subjectId);
    metrics.rateLimited();
    throw new ConsoleRateLimitedException(retryAfter == null ? 1 : retryAfter);
  }
}
