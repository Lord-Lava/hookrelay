package com.hookrelay.testsupport.console;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hookrelay.testsupport.oidc.TestOidcProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Pure unit tests for {@link ConsoleFixtures#truncate()}: a TRUNCATE chosen as a deadlock victim by
 * PostgreSQL (the dispatcher's polling locks the same tables in the opposite order) is retried a
 * bounded number of times.
 */
@ExtendWith(MockitoExtension.class)
class ConsoleFixturesTest {

  private static final String TRUNCATE =
      "TRUNCATE users, organizations, console_action_limits CASCADE";

  @Mock private JdbcTemplate jdbc;
  @Mock private TestOidcProvider oidc;

  @InjectMocks private ConsoleFixtures fixtures;

  // ======================== TRUNCATE TESTS ========================

  @Test
  void givenDeadlockOnFirstAttempt_whenTruncate_thenRetriedAndSucceeds() {
    // Given
    doThrow(new PessimisticLockingFailureException("deadlock detected"))
        .doNothing()
        .when(jdbc)
        .execute(TRUNCATE);

    // When
    fixtures.truncate();

    // Then
    verify(jdbc, times(2)).execute(TRUNCATE);
  }

  @Test
  void givenDeadlockOnEveryAttempt_whenTruncate_thenFailsAfterFiveAttempts() {
    // Given
    doThrow(new PessimisticLockingFailureException("deadlock detected"))
        .when(jdbc)
        .execute(TRUNCATE);

    // When & Then
    assertThatThrownBy(fixtures::truncate)
        .isInstanceOf(PessimisticLockingFailureException.class)
        .hasMessage("deadlock detected");
    verify(jdbc, times(5)).execute(TRUNCATE);
  }

  @Test
  void givenNoContention_whenTruncate_thenExecutedOnce() {
    // Given
    doNothing().when(jdbc).execute(TRUNCATE);

    // When
    fixtures.truncate();

    // Then
    verify(jdbc).execute(TRUNCATE);
  }
}
