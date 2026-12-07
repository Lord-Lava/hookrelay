package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link SchedulerLoops}: one scheduler thread per scheduled loop the instance
 * runs (retention, the outbox publisher, the dispatcher's three loops and, with the console
 * enabled, the offboarding loop of {@code docs/AUTH_PLAN.md} step A.7).
 */
@ExtendWith(MockitoExtension.class)
class SchedulerLoopsTest {

  // ==================== ACCEPTED TESTS ====================

  @ParameterizedTest(
      name = "{displayName} [pool={0}, retention={1}, outbox={2}, dispatcher={3}, offboarding={4}]")
  @CsvSource({
    "6, true, true, true, true",
    "5, true, true, true, false",
    "5, false, true, true, true",
    "1, false, false, false, true",
    "0, false, false, false, false",
    "2, true, false, false, true",
    "8, true, true, true, true",
    // a console-disabled instance (moved from RetentionConfigurationTest, PR #48 review, comment
    // 27)
    "1, true, false, false, false",
    "2, true, true, false, false",
    "4, true, false, true, false",
    "8, true, true, true, false"
  })
  void givenPoolCoversEveryLoop_whenRequire_thenAccepted(
      int poolSize, boolean retention, boolean outbox, boolean dispatcher, boolean offboarding) {
    // When / Then
    assertThatCode(
            () -> SchedulerLoops.require(poolSize, retention, outbox, dispatcher, offboarding))
        .doesNotThrowAnyException();
  }

  // ==================== REFUSED TESTS ====================

  @ParameterizedTest(name = "{displayName} [pool={0}, loops={5}]")
  @CsvSource(
      delimiter = '|',
      value = {
        "5 | true  | true  | true  | true  | 6 | retention, outbox, dispatch, lease recovery, horizon"
            + " expiry, offboarding",
        "4 | false | true  | true  | true  | 5 | outbox, dispatch, lease recovery, horizon expiry,"
            + " offboarding",
        "0 | false | false | false | true  | 1 | offboarding",
        "1 | true  | false | false | true  | 2 | retention, offboarding",
        "4 | true  | true  | true  | false | 5 | retention, outbox, dispatch, lease recovery, horizon"
            + " expiry",
        "0 | true  | false | false | false | 1 | retention",
        "1 | true  | true  | false | false | 2 | retention, outbox",
        "3 | true  | false | true  | false | 4 | retention, dispatch, lease recovery, horizon expiry"
      })
  void givenPoolBelowTheLoops_whenRequire_thenStartupFailsNamingKeyAndLoops(
      int poolSize,
      boolean retention,
      boolean outbox,
      boolean dispatcher,
      boolean offboarding,
      int loops,
      String names) {
    // When / Then
    assertThatThrownBy(
            () -> SchedulerLoops.require(poolSize, retention, outbox, dispatcher, offboarding))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "spring.task.scheduling.pool.size ("
                + poolSize
                + ") is below "
                + loops
                + ", one thread per scheduled loop: "
                + names);
  }
}
