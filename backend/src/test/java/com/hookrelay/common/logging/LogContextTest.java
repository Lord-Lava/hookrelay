package com.hookrelay.common.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * Pure unit tests of {@link LogContext}: a scope puts its keys into the SLF4J MDC and restores
 * exactly those keys when it closes. No Spring context; the MDC is the thread-local of this test.
 */
class LogContextTest {

  private static final UUID PROJECT = UUID.fromString("7f0c3a4e-5f6b-4c1d-9e2f-0a1b2c3d4e5f");
  private static final UUID DELIVERY = UUID.fromString("1b2c3d4e-5f60-4718-8a9b-0c1d2e3f4a5b");

  @AfterEach
  void clearMdc() {
    MDC.clear();
  }

  // ==================== SCOPE TESTS ====================

  @Test
  void givenScope_whenClosed_thenOnlyItsKeysRemoved() {
    // Given: a key set outside the scope, and a scope with two keys
    MDC.put(LogContext.REQUEST_ID, "req-1");
    LogContext scope = LogContext.of(LogContext.PROJECT_ID, PROJECT).and(LogContext.ATTEMPT, 3);
    assertThat(MDC.get(LogContext.PROJECT_ID)).isEqualTo(PROJECT.toString());
    assertThat(MDC.get(LogContext.ATTEMPT)).isEqualTo("3");

    // When
    scope.close();

    // Then
    assertThat(MDC.get(LogContext.PROJECT_ID)).isNull();
    assertThat(MDC.get(LogContext.ATTEMPT)).isNull();
    assertThat(MDC.get(LogContext.REQUEST_ID)).isEqualTo("req-1");
  }

  @Test
  void givenNestedScopes_whenInnerClosed_thenOuterKeysRemain() {
    // Given: an outer scope and an inner scope with a key of its own
    try (LogContext _ = LogContext.of(LogContext.PROJECT_ID, PROJECT)) {
      try (LogContext _ = LogContext.of(LogContext.DELIVERY_ID, DELIVERY)) {
        assertThat(MDC.get(LogContext.DELIVERY_ID)).isEqualTo(DELIVERY.toString());
      }

      // When the inner scope has closed / Then the outer key remains
      assertThat(MDC.get(LogContext.DELIVERY_ID)).isNull();
      assertThat(MDC.get(LogContext.PROJECT_ID)).isEqualTo(PROJECT.toString());
    }
    assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
  }

  @Test
  void givenInnerScopeOverridingKey_whenClosed_thenOuterValueRestored() {
    // Given: a loop scope, and an inner scope that sets the same key
    try (LogContext _ = LogContext.of(LogContext.LOOP, "lease_recovery")) {
      LogContext inner = LogContext.of(LogContext.LOOP, "dispatch");
      assertThat(MDC.get(LogContext.LOOP)).isEqualTo("dispatch");

      // When
      inner.close();

      // Then
      assertThat(MDC.get(LogContext.LOOP)).isEqualTo("lease_recovery");
    }
  }

  // ==================== EDGE CASE TESTS ====================

  @Test
  void givenNullValue_whenScopeOpened_thenNothingPutAndCloseLeavesKeyAlone() {
    // Given: the key is already set by someone else
    MDC.put(LogContext.EVENT_ID, "outer");

    // When
    try (LogContext _ = LogContext.of(LogContext.EVENT_ID, null)) {
      assertThat(MDC.get(LogContext.EVENT_ID)).isEqualTo("outer");
    }

    // Then
    assertThat(MDC.get(LogContext.EVENT_ID)).isEqualTo("outer");
  }

  @Test
  void givenClosedScope_whenClosedAgainOrExtended_thenIdempotentAndRejected() {
    // Given
    LogContext scope = LogContext.of(LogContext.OUTBOX_ID, DELIVERY);
    scope.close();
    MDC.put(LogContext.OUTBOX_ID, "set-later");

    // When
    scope.close();

    // Then: the second close changes nothing; a closed scope cannot gain keys
    assertThat(MDC.get(LogContext.OUTBOX_ID)).isEqualTo("set-later");
    assertThatThrownBy(() -> scope.and(LogContext.CYCLE, 1))
        .isInstanceOf(IllegalStateException.class);
  }
}
