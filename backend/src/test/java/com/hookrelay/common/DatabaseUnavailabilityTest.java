package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/** Pure unit tests for {@link DatabaseUnavailability#isTemporary(RuntimeException)}. */
@ExtendWith(MockitoExtension.class)
class DatabaseUnavailabilityTest {

  private static final SQLTransientConnectionException POOL_TIMEOUT =
      new SQLTransientConnectionException("Connection is not available, request timed out");

  // ==================== CLASSIFICATION TESTS ====================

  static Stream<Arguments> temporaryFailures() {
    return Stream.of(
        Arguments.of(new CannotGetJdbcConnectionException("Failed to obtain", POOL_TIMEOUT)),
        Arguments.of(new CannotGetJdbcConnectionException("Pool closed", new SQLException("x"))),
        Arguments.of(new QueryTimeoutException("statement timeout")),
        Arguments.of(new CannotAcquireLockException("lock timeout")),
        Arguments.of(new CannotCreateTransactionException("Could not open", POOL_TIMEOUT)),
        Arguments.of(
            new CannotCreateTransactionException(
                "Could not open", new IllegalStateException("wrapped", POOL_TIMEOUT))));
  }

  @ParameterizedTest
  @MethodSource("temporaryFailures")
  void givenTemporaryDatabaseFailure_whenClassified_thenTemporary(RuntimeException failure) {
    // Given: the failure

    // When
    boolean temporary = DatabaseUnavailability.isTemporary(failure);

    // Then
    assertThat(temporary).isTrue();
  }

  static Stream<Arguments> otherFailures() {
    return Stream.of(
        Arguments.of(new DataIntegrityViolationException("constraint")),
        Arguments.of(new DuplicateKeyException("duplicate")),
        Arguments.of(new DataAccessResourceFailureException("resource")),
        Arguments.of(new RecoverableDataAccessException("recoverable")),
        Arguments.of(new CannotCreateTransactionException("Could not open", new SQLException("x"))),
        Arguments.of(new CannotCreateTransactionException("Could not open")),
        Arguments.of(new TransactionSystemException("commit failed")),
        Arguments.of(new IllegalStateException("not a database failure", POOL_TIMEOUT)));
  }

  @ParameterizedTest
  @MethodSource("otherFailures")
  void givenNonTemporaryFailure_whenClassified_thenNotTemporary(RuntimeException failure) {
    // Given: the failure

    // When
    boolean temporary = DatabaseUnavailability.isTemporary(failure);

    // Then
    assertThat(temporary).isFalse();
  }

  @Test
  void givenCyclicCauseChain_whenClassified_thenTerminatesAsNotTemporary() {
    // Given
    IllegalStateException first = new IllegalStateException("first");
    IllegalStateException second = new IllegalStateException("second", first);
    first.initCause(second);
    CannotCreateTransactionException failure =
        new CannotCreateTransactionException("Could not open", first);

    // When
    boolean temporary = DatabaseUnavailability.isTemporary(failure);

    // Then
    assertThat(temporary).isFalse();
  }
}
