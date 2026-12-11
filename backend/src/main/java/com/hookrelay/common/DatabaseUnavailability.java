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
 *   <li>a {@link TransactionSystemException} whose application exception is one of the above: the
 *       rollback after that failure failed too, because the connection is gone (HikariCP's closed
 *       connection answers {@code Connection is closed} without an SQLSTATE), and the rollback
 *       exception replaced the original one. Nothing was committed: PostgreSQL rolls back the
 *       transaction of a lost connection.
 * </ul>
 *
 * <p>A connection lost during {@code COMMIT} is not temporary: Spring's rollback after the failed
 * commit fails on the closed connection and raises a {@link TransactionSystemException} without an
 * application exception, which stays a 500, because the commit may have been applied. So a 503
 * still means that nothing of the request's transaction was committed. The one exception is a
 * statement outside a transaction (autocommit) whose reply is lost after the server applied it: it
 * is a 503 although its effect may persist. On HTTP paths those are bookkeeping writes such as the
 * rate-limit counters (machine and console API) and the sampled {@code last_used_at} write of the
 * admission filter, which a retry merely repeats.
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
   * failure (pgjdbc's I/O errors, including an expired {@code socketTimeout}), {@code 08S01}
   * communication error.
   */
  static final Set<String> CONNECTION_LOST_STATES =
      Set.of("08000", "08001", "08003", "08004", "08006", "08S01");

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
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && CONNECTION_LOST_STATES.contains(sql.getSQLState())) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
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
