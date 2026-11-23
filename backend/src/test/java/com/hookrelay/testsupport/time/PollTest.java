package com.hookrelay.testsupport.time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Unit tests for {@link Poll}. */
@ExtendWith(MockitoExtension.class)
class PollTest {

  private static final Duration INTERVAL = Duration.ofMillis(10);

  // ==================== SUCCESS TESTS ====================

  @Test
  void givenConditionBecomingTrue_whenUntil_thenReturnsBeforeDeadline() {
    // Given
    AtomicInteger probes = new AtomicInteger();
    Duration timeout = Duration.ofSeconds(5);
    long start = System.nanoTime();

    // When
    Poll.until(timeout, INTERVAL, "third probe", () -> probes.incrementAndGet() >= 3);

    // Then
    assertThat(probes.get()).isEqualTo(3);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(timeout);
  }

  @Test
  void givenValueAppearing_whenUntilPresent_thenReturnsValue() {
    // Given
    AtomicInteger probes = new AtomicInteger();

    // When
    String value =
        Poll.untilPresent(
            Duration.ofSeconds(5),
            INTERVAL,
            "value",
            () -> probes.incrementAndGet() < 2 ? Optional.empty() : Optional.of("ready"));

    // Then
    assertThat(value).isEqualTo("ready");
  }

  // ==================== FAILURE TESTS ====================

  @Test
  void givenConditionNeverTrue_whenUntil_thenFailsWithDescriptionAndElapsedTime() {
    // Given
    Duration timeout = Duration.ofMillis(100);

    // When / Then
    assertThatThrownBy(() -> Poll.until(timeout, INTERVAL, "receiver request", () -> false))
        .isInstanceOf(AssertionError.class)
        .hasMessageStartingWith("receiver request not satisfied after PT");
  }

  @Test
  void givenValueNeverEqual_whenUntilEquals_thenFailureReportsLastObservedValue() {
    // When / Then
    assertThatThrownBy(() ->
            Poll.untilEquals(
                Duration.ofMillis(60), INTERVAL, "status", "DELIVERED", () -> "PENDING"))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("status not satisfied after")
        .hasMessageContaining("expected DELIVERED, last observed PENDING");
  }
}
