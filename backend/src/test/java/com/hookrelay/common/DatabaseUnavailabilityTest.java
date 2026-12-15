package com.hookrelay.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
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

  /** pgjdbc's failure when {@code socketTimeout} expires during a read (defect R9.1-D1). */
  private static final SQLException SOCKET_TIMEOUT =
      new SQLException(
          "An I/O error occurred while sending to the backend.",
          "08006",
          new SocketTimeoutException("Read timed out"));

  /** pgjdbc's failure on a connection it has already closed. */
  private static final SQLException CONNECTION_CLOSED =
      new SQLException("This connection has been closed.", "08003");

  /**
   * pgjdbc's failure when the server ends the session in a fast shutdown or {@code
   * pg_terminate_backend} (defect R9.2-GD2-DB-TRANSITION).
   */
  private static final SQLException ADMIN_SHUTDOWN =
      new SQLException("FATAL: terminating connection due to administrator command", "57P01");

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
                "Could not open", new IllegalStateException("wrapped", POOL_TIMEOUT))),
        Arguments.of(new DataAccessResourceFailureException("I/O error", SOCKET_TIMEOUT)),
        Arguments.of(new DataAccessResourceFailureException("closed", CONNECTION_CLOSED)),
        Arguments.of(
            new DataAccessResourceFailureException(
                "JDBC rollback", new IllegalStateException("wrapped", CONNECTION_CLOSED))),
        Arguments.of(new CannotCreateTransactionException("Could not open", SOCKET_TIMEOUT)),
        Arguments.of(
            rollbackFailure(new DataAccessResourceFailureException("I/O error", SOCKET_TIMEOUT))),
        Arguments.of(rollbackFailure(new CannotAcquireLockException("lock timeout"))),
        Arguments.of(new DataAccessResourceFailureException("terminated", ADMIN_SHUTDOWN)),
        Arguments.of(
            rollbackFailure(new DataAccessResourceFailureException("terminated", ADMIN_SHUTDOWN))),
        Arguments.of(new CannotCreateTransactionException("Could not open", ADMIN_SHUTDOWN)),
        Arguments.of(
            new DataAccessResourceFailureException(
                "wrapped", new IllegalStateException("wrapped", ADMIN_SHUTDOWN))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"57P01", "57P02", "57P03"})
  void givenServerShutdownState_whenClassified_thenTemporary(String sqlState) {
    // Given: a statement failure and its rollback failure, as HikariCP's evicted connection gives
    SQLException shutdown = new SQLException("server shutdown", sqlState);
    RuntimeException statement = new DataAccessResourceFailureException("shutdown", shutdown);

    // When
    boolean statementTemporary = DatabaseUnavailability.isTemporary(statement);
    boolean rollbackTemporary = DatabaseUnavailability.isTemporary(rollbackFailure(statement));
    boolean beginTemporary =
        DatabaseUnavailability.isTemporary(
            new CannotCreateTransactionException("Could not open", shutdown));

    // Then
    assertThat(statementTemporary).isTrue();
    assertThat(rollbackTemporary).isTrue();
    assertThat(beginTemporary).isTrue();
    assertThat(DatabaseUnavailability.SERVER_SHUTDOWN_STATES).contains(sqlState);
  }

  /**
   * The exception a transaction raises when its rollback fails after {@code application} on a
   * connection HikariCP has closed: the rollback failure carries no SQLSTATE.
   */
  private static TransactionSystemException rollbackFailure(RuntimeException application) {
    TransactionSystemException rollback =
        new TransactionSystemException(
            "JDBC rollback failed", new SQLException("Connection is closed"));
    rollback.initApplicationException(application);
    return rollback;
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
        Arguments.of(
            new DataAccessResourceFailureException(
                "too many connections", new SQLException("x", "53300"))),
        Arguments.of(
            new DataAccessResourceFailureException(
                "no state", new SQLException("x", (String) null))),
        Arguments.of(
            new DataAccessResourceFailureException(
                "protocol violation", new SQLException("x", "08P01"))),
        Arguments.of(
            new DataAccessResourceFailureException(
                "result exceeded maxResultBuffer", new SQLException("x", "08S01"))),
        Arguments.of(
            new DataAccessResourceFailureException(
                "transaction resolution unknown", new SQLException("x", "08007"))),
        Arguments.of(
            new TransactionSystemException(
                "JDBC rollback failed after a lost commit",
                new SQLException("Connection is closed"))),
        Arguments.of(new TransactionSystemException("JDBC commit failed", ADMIN_SHUTDOWN)),
        Arguments.of(
            new DataAccessResourceFailureException(
                "database dropped", new SQLException("x", "57P04"))),
        Arguments.of(
            rollbackFailure(
                new DataAccessResourceFailureException(
                    "database dropped", new SQLException("x", "57P04")))),
        Arguments.of(
            rollbackFailure(new DataIntegrityViolationException("constraint, then rollback"))),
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
