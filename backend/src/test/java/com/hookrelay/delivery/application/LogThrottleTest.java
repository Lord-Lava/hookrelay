package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link LogThrottle} on a controlled monotonic clock. */
@ExtendWith(MockitoExtension.class)
class LogThrottleTest {

  private static final Duration INTERVAL = Duration.ofMinutes(1);

  private final AtomicLong nanos =
      new AtomicLong(Long.MAX_VALUE - Duration.ofSeconds(30).toNanos());

  // ==================== THROTTLING TESTS ====================

  @Test
  void givenFreshThrottle_whenFirstEvent_thenPassesWithNothingHeldBack() {
    // Given
    LogThrottle throttle = new LogThrottle(INTERVAL, nanos::get);

    // When / Then
    assertThat(throttle.tryPass()).isZero();
  }

  @Test
  void givenEventPassed_whenMoreEventsWithinTheInterval_thenHeldBackAndReportedByTheNextPass() {
    // Given: the clock starts 30 s before the long range wraps, so the interval crosses it
    LogThrottle throttle = new LogThrottle(INTERVAL, nanos::get);
    assertThat(throttle.tryPass()).isZero();

    // When: three events inside the interval, then one at exactly its end
    nanos.addAndGet(Duration.ofSeconds(1).toNanos());
    long second = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(30).toNanos());
    long third = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(28).toNanos());
    long fourth = throttle.tryPass();
    nanos.addAndGet(Duration.ofSeconds(1).toNanos());
    long fifth = throttle.tryPass();

    // Then
    assertThat(second).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(third).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(fourth).isEqualTo(LogThrottle.HELD_BACK);
    assertThat(fifth).as("three held back since the last pass").isEqualTo(3);
    assertThat(throttle.tryPass()).isEqualTo(LogThrottle.HELD_BACK);
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void givenNonPositiveInterval_whenCreated_thenRejected(long seconds) {
    // When / Then
    assertThatThrownBy(() -> new LogThrottle(Duration.ofSeconds(seconds), nanos::get))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
