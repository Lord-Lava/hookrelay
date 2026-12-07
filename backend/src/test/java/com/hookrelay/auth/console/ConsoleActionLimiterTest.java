package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleRateLimitProperties;
import com.hookrelay.console.ConsoleRateLimitProperties.ActionQuota;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link ConsoleActionLimiter} ({@code docs/AUTH_PLAN.md} step A.8): the
 * charging rule is enforced where the limiter is called (a charge-on-attempt action only outside a
 * transaction, a charge-on-success action only inside one), the configured quota is bound to the
 * statement, and a refusal is a {@link ConsoleRateLimitedException} with the window's {@code
 * Retry-After} and a {@code rate_limited} count. The statement itself runs against PostgreSQL in
 * {@code ConsoleRateLimitHttpIntegrationTest}. Tests follow BDD naming convention:
 * givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsoleActionLimiterTest {

  private static final UUID SUBJECT = UUID.fromString("6f1e2d3c-4b5a-4968-8776-5a4b3c2d1e0f");

  @Mock private JdbcTemplate jdbc;

  private SimpleMeterRegistry registry;
  private ConsoleActionLimiter limiter;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    ConsoleRateLimitProperties limits =
        new ConsoleRateLimitProperties(
            null, null, Map.of("api-key-create", new ActionQuota(7, Duration.ofMinutes(10))));
    limiter =
        new ConsoleActionLimiter(jdbc, properties(limits), new ConsoleRequestMetrics(registry));
  }

  @AfterEach
  void endTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== CHARGING RULE ====================

  @ParameterizedTest
  @EnumSource(
      value = ConsoleAction.class,
      names = {"INVITATION_ACCEPT", "ACCOUNT_DELETE", "CHECKOUT_START"})
  void givenChargeOnAttemptActionInsideTransaction_whenAcquire_thenIllegalStateAndNothingCharged(
      ConsoleAction action) {
    // Given: an operation's transaction is already open
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When / Then: the charge must commit on its own, before the transaction
    assertThatThrownBy(() -> limiter.acquire(action, SUBJECT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(action.key());
    verifyNoInteractions(jdbc);
  }

  @ParameterizedTest
  @EnumSource(
      value = ConsoleAction.class,
      names = {"INVITATION_ACCEPT", "ACCOUNT_DELETE", "CHECKOUT_START"},
      mode = EnumSource.Mode.EXCLUDE)
  void givenChargeOnSuccessActionOutsideTransaction_whenAcquire_thenIllegalStateAndNothingCharged(
      ConsoleAction action) {
    // When / Then: outside the operation's transaction the charge could not roll back with it
    assertThatThrownBy(() -> limiter.acquire(action, SUBJECT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(action.key());
    verifyNoInteractions(jdbc);
  }

  // ==================== ADMISSION ====================

  @Test
  void givenQuotaLeft_whenAcquire_thenConfiguredWindowAndLimitBoundAndAdmitted() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    when(jdbc.query(
            anyString(), any(RowMapper.class), eq("api-key-create"), eq(SUBJECT), eq(600L), eq(7)))
        .thenReturn(List.of(3));

    // When
    limiter.acquire(ConsoleAction.API_KEY_CREATE, SUBJECT);

    // Then: no Retry-After lookup, nothing counted as rate limited
    verify(jdbc, never()).queryForObject(anyString(), eq(Integer.class), any(Object[].class));
    assertThat(rateLimited()).isZero();
  }

  @Test
  void givenQuotaUsed_whenAcquire_thenRateLimitedWithTheWindowsRetryAfter() {
    // Given: the upsert updated no row, and the window ends in 1,234 s
    when(jdbc.query(
            anyString(),
            any(RowMapper.class),
            eq("invitation-accept"),
            eq(SUBJECT),
            eq(3600L),
            eq(20)))
        .thenReturn(List.of());
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("invitation-accept"), eq(SUBJECT)))
        .thenReturn(1234);

    // When / Then
    assertThatThrownBy(() -> limiter.acquire(ConsoleAction.INVITATION_ACCEPT, SUBJECT))
        .isInstanceOfSatisfying(
            ConsoleRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isEqualTo(1234))
        .hasMessage(ConsoleRateLimitedException.DETAIL);
    assertThat(rateLimited()).isEqualTo(1.0);
  }

  // ==================== HELPERS ====================

  private double rateLimited() {
    return registry
        .get("hookrelay.console.requests")
        .tag("outcome", "rate_limited")
        .counter()
        .count();
  }

  private static ConsoleProperties properties(ConsoleRateLimitProperties limits) {
    return new ConsoleProperties(
        false, null, null, null, null, null, null, null, null, null, limits);
  }
}
