package com.hookrelay.common;

import java.sql.SQLTransientConnectionException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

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
 *       CannotAcquireLockException}; Spring's default translation leaves it uncategorized.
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
    return switch (failure) {
      case CannotGetJdbcConnectionException _ -> true;
      case TransientDataAccessException _ -> true;
      case CannotCreateTransactionException transaction -> hasConnectionTimeoutCause(transaction);
      default -> false;
    };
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
