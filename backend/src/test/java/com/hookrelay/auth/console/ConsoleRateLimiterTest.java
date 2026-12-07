package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleRateLimitProperties;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Pure unit tests for {@link ConsoleRateLimiter} ({@code docs/AUTH_PLAN.md} step A.8, H): the
 * configured window and limit are bound to the statement, a refusal carries the window's {@code
 * Retry-After}, and a database failure propagates instead of admitting the request. The statement
 * runs against PostgreSQL in {@code ConsoleRateLimitHttpIntegrationTest}. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsoleRateLimiterTest {

  private static final UUID USER = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");

  @Mock private JdbcTemplate jdbc;

  private ConsoleRateLimiter limiter;

  @BeforeEach
  void setUp() {
    limiter =
        new ConsoleRateLimiter(
            jdbc,
            new ConsoleProperties(
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new ConsoleRateLimitProperties(3, 45, null)));
  }

  // ==================== ADMISSION ====================

  @Test
  void givenRequestsLeft_whenAcquire_thenWindowAndLimitBoundAndAdmitted() {
    // Given
    when(jdbc.query(anyString(), any(RowMapper.class), eq(USER), eq(45), eq(3)))
        .thenReturn(List.of(2));

    // When
    limiter.acquire(USER);

    // Then: admitted without a Retry-After lookup
    verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
  }

  @Test
  void givenWindowUsed_whenAcquire_thenRateLimitedWithRetryAfter() {
    // Given
    when(jdbc.query(anyString(), any(RowMapper.class), eq(USER), eq(45), eq(3)))
        .thenReturn(List.of());
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(USER))).thenReturn(17);

    // When / Then
    assertThatThrownBy(() -> limiter.acquire(USER))
        .isInstanceOfSatisfying(
            ConsoleRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isEqualTo(17));
  }

  // ==================== FAILURES ====================

  @Test
  void givenDatabaseFailure_whenAcquire_thenFailurePropagatesNeverAdmitted() {
    // Given
    when(jdbc.query(anyString(), any(RowMapper.class), eq(USER), eq(45), eq(3)))
        .thenThrow(new QueryTimeoutException("statement timeout"));

    // When / Then: the request handler maps it to the database 503 (DatabaseUnavailability)
    assertThatThrownBy(() -> limiter.acquire(USER)).isInstanceOf(QueryTimeoutException.class);
  }

  @Test
  void givenNonPositiveRetryAfter_whenExceptionCreated_thenRefused() {
    // When / Then
    assertThatThrownBy(() -> new ConsoleRateLimitedException(0))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
