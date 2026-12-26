package com.hookrelay.common;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/**
 * Decides which database failures a client should see as a temporary {@code 503} rather than a
 * {@code 500} (audit M-32), for the admission filter and {@code ApiExceptionHandler} alike.
 *
 * <p>Temporary means the same request can succeed later without change:
 *
 * <ul>
 *   <li>{@link CannotGetJdbcConnectionException}: a {@code JdbcTemplate} statement outside a
 *       transaction could not obtain a connection (for example Hikari's {@code connection-timeout}
 *       expired because the pool is exhausted, or the database is unreachable);
 *   <li>{@link CannotCreateTransactionException} caused by a {@link
 *       SQLTransientConnectionException}: the same failure when a {@code @Transactional} method
 *       opens its transaction ({@code DataSourceTransactionManager} does not translate it into a
 *       {@code DataAccessException});
 *   <li>{@link TransientDataAccessException}: query timeouts, lock-acquisition failures and
 *       deadlocks. A PostgreSQL {@code lock_timeout} (SQLSTATE {@code 55P03}) is one only because
 *       {@code config.LockNotAvailableExceptionTranslator} translates it into a {@code
 *       CannotAcquireLockException}; Spring's default translation leaves it uncategorized;
 *   <li>a {@link DataAccessResourceFailureException} or {@link CannotCreateTransactionException}
 *       caused by an {@link SQLException} whose SQLSTATE is a lost connection ({@link
 *       #CONNECTION_LOST_STATES}): for example pgjdbc's {@code socketTimeout} expired because the
 *       database stopped answering ({@code 08006}), or a later call met the connection pgjdbc had
 *       closed ({@code 08003}); defect R9.1-D1. Two class {@code 08} states are excluded: {@code
 *       08P01} (protocol violation), a driver or server fault that a retry repeats, and {@code
 *       08007} (transaction resolution unknown), whose outcome a client cannot assume. The fan-out
 *       consumer pauses on the whole class {@code 08}, which is safe there because a redelivered
 *       notification is deduplicated by its fan-out row;
 *   <li>the same two exceptions caused by an {@link SQLException} whose SQLSTATE is a server
 *       shutdown ({@link #SERVER_SHUTDOWN_STATES}): the server ended the session or refused it
 *       because it is stopping, restarting after a crash or starting up. A fast shutdown ({@code
 *       docker compose stop postgres}) ends every session with {@code 57P01} at once, so each
 *       pooled connection's next statement fails with it (defect R9.2-GD2-DB-TRANSITION); HikariCP
 *       evicts the connection on all three states. Spring translates them into a {@link
 *       DataAccessResourceFailureException} by their class {@code 57}, as it does other class
 *       {@code 57} states, so the three are matched exactly: {@code 57P04} (database dropped), for
 *       example, is not temporary. The fan-out consumer pauses on the same set;
 *   <li>a {@link TransactionSystemException} whose application exception is one of the above: the
 *       rollback after that failure failed too, because the connection is gone (HikariCP's closed
 *       connection answers {@code Connection is closed} without an SQLSTATE), and the rollback
 *       exception replaced the original one. Nothing was committed: PostgreSQL rolls back the
 *       transaction of a lost connection.
 * </ul>
 *
 * <p>A connection lost or a session ended during {@code COMMIT} is not temporary: Spring's rollback
 * after the failed commit fails on the closed connection and raises a {@link
 * TransactionSystemException} without an application exception, which stays a 500, because the
 * commit may have been applied. That 500 rests on the rollback failing: had it succeeded, Spring
 * would rethrow the commit's own failure, which {@link #CONNECTION_LOST_STATES} or {@link
 * #SERVER_SHUTDOWN_STATES} would classify as temporary. So every state in those sets must be one on
 * which HikariCP 7.0.2 evicts the connection (class {@code 08} and {@code 57P01} to {@code 57P03}),
 * and a pool {@code exception-override-class-name} or another pool would need this reviewed again;
 * {@code DatabaseShutdownIntegrationTest} and {@code DatabaseSocketTimeoutIntegrationTest} pin the
 * 500. So a 503 means that nothing of the failed transaction was committed. It does not mean that
 * nothing of the request was: a request that runs several transactions can be answered 503 after an
 * earlier one committed (account deletion's first transaction, as with R3.4's pool-timeout 503).
 * And a statement outside a transaction (autocommit) whose reply is lost after the server applied
 * it is a 503 although its effect persists. On HTTP paths those are bookkeeping writes that a retry
 * repeats: the machine API's rate-limit counter ({@code ProjectRateLimiter}), the console's
 * charge-on-attempt quota charges ({@code ConsoleActionLimiter}), the replay quota charge ({@code
 * ReplayAdmissionLimiter}) and the console user upsert ({@code UserProvisioningService.resolve},
 * {@code UserRepository.upsertFromToken}). The sampled {@code api_keys.last_used_at} write never
 * produces a 503: {@code ApiKeyAuthService} logs and swallows its failure.
 *
 * <p>Integrity violations, bad SQL and every other non-transient failure are server or client
 * faults and are not classified here.
 */
public final class DatabaseUnavailability {

  /** Client-facing detail; never carries the exception message, SQL or host names. */
  public static final String DETAIL = "Database is temporarily unavailable";

  /** {@code Retry-After} seconds: about one Hikari {@code connection-timeout} (2 s default). */
  public static final int RETRY_AFTER_SECONDS = 2;

  /**
   * Connection-exception SQLSTATEs (class {@code 08}) that mean the connection was lost or could
   * not be opened: {@code 08000} connection exception, {@code 08001} unable to connect, {@code
   * 08003} connection does not exist, {@code 08004} connection rejected, {@code 08006} connection
   * failure (pgjdbc's I/O errors, including an expired {@code socketTimeout}). pgjdbc 42.7.15's
   * {@code 08S01} is not one: it reports a result larger than {@code maxResultBuffer}, an
   * unexpected end-of-stream message or a failed network-timeout change, which a retry repeats.
   */
  static final Set<String> CONNECTION_LOST_STATES =
      Set.of("08000", "08001", "08003", "08004", "08006");

  /**
   * Server-shutdown SQLSTATEs (class {@code 57}, operator intervention): {@code 57P01}
   * admin_shutdown (a fast or immediate shutdown, or {@code pg_terminate_backend}), {@code 57P02}
   * crash_shutdown (the server is resetting after another process crashed) and {@code 57P03}
   * cannot_connect_now (the server is starting up, shutting down or in recovery). Each ends or
   * refuses the session, so the failed transaction committed nothing unless the failure was the
   * {@code COMMIT}'s own (see the class comment). Shared with the fan-out consumer's
   * classification.
   */
  public static final Set<String> SERVER_SHUTDOWN_STATES = Set.of("57P01", "57P02", "57P03");

  /** Bounds the cause walk, so a cyclic cause chain cannot loop forever. */
  private static final int MAX_CAUSE_DEPTH = 16;

  private DatabaseUnavailability() {}

  /**
   * Returns whether {@code failure} is a temporary database unavailability.
   *
   * @param failure an exception raised by a database call
   * @return {@code true} if the request may be retried unchanged later
   */
  public static boolean isTemporary(RuntimeException failure) {
    if (failure instanceof TransactionSystemException rollback
        && rollback.getApplicationException() instanceof RuntimeException application
        && !(application instanceof TransactionSystemException)) {
      return isTemporary(application);
    }
    return switch (failure) {
      case CannotGetJdbcConnectionException _ -> true;
      case TransientDataAccessException _ -> true;
      case DataAccessResourceFailureException resource -> hasConnectionLostCause(resource);
      case CannotCreateTransactionException transaction ->
          hasConnectionTimeoutCause(transaction) || hasConnectionLostCause(transaction);
      default -> false;
    };
  }

  private static boolean hasConnectionLostCause(RuntimeException failure) {
    Throwable cause = failure.getCause();
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLException sql && isSessionLost(sql.getSQLState())) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  private static boolean isSessionLost(String sqlState) {
    return sqlState != null
        && (CONNECTION_LOST_STATES.contains(sqlState) || SERVER_SHUTDOWN_STATES.contains(sqlState));
  }

  private static boolean hasConnectionTimeoutCause(CannotCreateTransactionException failure) {
    Throwable cause = failure.getCause();
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLTransientConnectionException) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }
}
