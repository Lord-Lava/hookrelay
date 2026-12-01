package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the scheduler-thread rule of {@link RetentionConfiguration}: one thread per
 * scheduled loop the instance runs (retention, plus the outbox publisher, plus the dispatcher's
 * three loops).
 */
@ExtendWith(MockitoExtension.class)
class RetentionConfigurationTest {

  // ==================== SCHEDULER THREAD TESTS ====================

  @ParameterizedTest(name = "{displayName} [pool={0}, outbox={1}, dispatcher={2}]")
  @CsvSource({
    "5, true, true",
    "1, false, false",
    "2, true, false",
    "4, false, true",
    "8, true, true"
  })
  void givenPoolCoversEveryLoop_whenRequireSchedulerThreads_thenAccepted(
      int poolSize, boolean outbox, boolean dispatcher) {
    // When / Then
    assertThatCode(
            () -> RetentionConfiguration.requireSchedulerThreads(poolSize, outbox, dispatcher))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest(name = "{displayName} [pool={0}, outbox={1}, dispatcher={2}, loops={3}]")
  @CsvSource({"4, true, true, 5", "0, false, false, 1", "1, true, false, 2", "3, false, true, 4"})
  void givenPoolBelowTheLoops_whenRequireSchedulerThreads_thenStartupFailsNamingTheKey(
      int poolSize, boolean outbox, boolean dispatcher, int loops) {
    // When / Then
    assertThatThrownBy(
            () -> RetentionConfiguration.requireSchedulerThreads(poolSize, outbox, dispatcher))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith(
            "spring.task.scheduling.pool.size (" + poolSize + ") is below " + loops)
        .hasMessageContaining("one thread per scheduled loop: retention");
  }
}
