package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;

/**
 * Pure unit tests for {@link LockNotAvailableExceptionTranslator}: PostgreSQL's {@code
 * lock_not_available} becomes {@link CannotAcquireLockException}; every other SQLSTATE is
 * translated exactly as Spring Framework 7's default ({@link SQLExceptionSubclassTranslator}).
 */
@ExtendWith(MockitoExtension.class)
class LockNotAvailableExceptionTranslatorTest {

  private static final String SQL = "SELECT endpoint_id FROM endpoint_dispatch_controls FOR UPDATE";

  private final LockNotAvailableExceptionTranslator translator =
      new LockNotAvailableExceptionTranslator();

  // ==================== LOCK TIMEOUT TESTS ====================

  @Test
  void givenLockNotAvailableSqlState_whenTranslated_thenCannotAcquireLockWithCause() {
    // Given: what PostgreSQL raises when lock_timeout expires
    SQLException lockTimeout =
        new SQLException("ERROR: canceling statement due to lock timeout", "55P03");

    // When
    DataAccessException translated = translator.translate("deleteEndpoint", SQL, lockTimeout);

    // Then: a transient failure (503 + Retry-After), keeping the driver's exception as the cause
    assertThat(translated)
        .isInstanceOf(CannotAcquireLockException.class)
        .isInstanceOf(TransientDataAccessException.class)
        .hasCause(lockTimeout);
  }

  // ==================== DEFAULT TRANSLATION TESTS ====================

  @ParameterizedTest(name = "SQLSTATE {0}")
  @ValueSource(
      strings = {"23505", "23503", "40001", "40P01", "57014", "42P01", "08006", "55000", "XX000"})
  void givenOtherSqlState_whenTranslated_thenSameExceptionTypeAsSpringDefault(String sqlState) {
    // Given: any other failure, including the rest of class 55 and states Spring leaves
    // uncategorized (no translation, so JdbcTemplate raises UncategorizedSQLException)
    SQLException failure = new SQLException("driver failure", sqlState);
    DataAccessException expected =
        new SQLExceptionSubclassTranslator().translate("task", SQL, failure);

    // When
    DataAccessException translated = translator.translate("task", SQL, failure);

    // Then
    assertThat(Optional.ofNullable(translated).map(Object::getClass))
        .isEqualTo(Optional.ofNullable(expected).map(Object::getClass));
    assertThat(Optional.ofNullable(translated).map(Throwable::getCause))
        .isEqualTo(Optional.ofNullable(expected).map(Throwable::getCause));
  }
}
