package com.hookrelay.config;

import java.sql.SQLException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.support.AbstractFallbackSQLExceptionTranslator;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.stereotype.Component;

/**
 * The application's JDBC exception translation: Spring's default ({@link
 * SQLExceptionSubclassTranslator}, which falls back to SQLState classes) plus PostgreSQL's {@code
 * lock_not_available} (SQLSTATE {@value #LOCK_NOT_AVAILABLE}, raised when {@code lock_timeout}
 * expires) as {@link CannotAcquireLockException}. The default leaves class {@code 55} untranslated,
 * so a lock timeout surfaced as an {@code UncategorizedSQLException} and answered 500, although it
 * is a temporary condition (remediation step R4.4: an endpoint deletion waits at most 5 s for its
 * locks). As a {@code TransientDataAccessException} it is answered {@code 503} with {@code
 * Retry-After} ({@code ApiExceptionHandler}, {@code DatabaseUnavailability}). Spring Boot applies
 * the single {@code SQLExceptionTranslator} bean to the auto-configured {@code JdbcTemplate}.
 */
@Component
public class LockNotAvailableExceptionTranslator extends AbstractFallbackSQLExceptionTranslator {

  /** PostgreSQL's {@code lock_not_available}. */
  static final String LOCK_NOT_AVAILABLE = "55P03";

  public LockNotAvailableExceptionTranslator() {
    setFallbackTranslator(new SQLExceptionSubclassTranslator());
  }

  @Override
  protected DataAccessException doTranslate(String task, String sql, SQLException ex) {
    return LOCK_NOT_AVAILABLE.equals(ex.getSQLState())
        ? new CannotAcquireLockException(buildMessage(task, sql, ex), ex)
        : null;
  }
}
