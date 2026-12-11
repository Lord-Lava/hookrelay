package com.hookrelay.common;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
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
 *       caused by an {@link SQLException} of SQLSTATE class {@value #CONNECTION_EXCEPTION_CLASS}
 *       (connection exception): the connection was lost while in use, for example pgjdbc's {@code
 *       socketTimeout} expired because the database stopped answering ({@code 08006}), or a later
 *       call met the connection pgjdbc had closed ({@code 08003}); defect R9.1-D1. The fan-out
 *       consumer classifies the same class as an infrastructure failure. A connection lost during
 *       {@code COMMIT} leaves the outcome unknown, as any 5xx does; an ingestion client that
 *       retries with its {@code Idempotency-Key} gets the original event if it was committed;
 *   <li>a {@link TransactionSystemException} whose application exception is one of the above: the
 *       rollback after that failure failed too, because the connection is gone (HikariCP's closed
 *       connection answers {@code Connection is closed} without an SQLSTATE), and the rollback
 *       exception replaced the original one. Nothing was committed: PostgreSQL rolls back the
 *       transaction of a lost connection.
 * </ul>
 *
 * <p>Integrity violations, bad SQL and every other non-transient failure are server or client
 * faults and are not classified here.
 */
public final class DatabaseUnavailability {

  /** Client-facing detail; never carries the exception message, SQL or host names. */
  public static final String DETAIL = "Database is temporarily unavailable";

  /** {@code Retry-After} seconds: about one Hikari {@code connection-timeout} (2 s default). */
  public static final int RETRY_AFTER_SECONDS = 2;

  /** SQLSTATE class of connection exceptions (SQL standard, PostgreSQL appendix A). */
  static final String CONNECTION_EXCEPTION_CLASS = "08";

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
      case DataAccessResourceFailureException resource -> hasConnectionExceptionCause(resource);
      case CannotCreateTransactionException transaction ->
          hasConnectionTimeoutCause(transaction) || hasConnectionExceptionCause(transaction);
      default -> false;
    };
  }

  private static boolean hasConnectionExceptionCause(RuntimeException failure) {
    Throwable cause = failure.getCause();
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLException sql
          && sql.getSQLState() != null
          && sql.getSQLState().startsWith(CONNECTION_EXCEPTION_CLASS)) {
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
