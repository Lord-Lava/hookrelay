package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the fail-fast rules of {@link RetryPolicyProperties} ({@code
 * hookrelay.delivery.retry.*}, ADR-018). Binding and startup failure through Spring Boot are
 * covered by {@code RetryPolicyBindingTest}.
 */
@ExtendWith(MockitoExtension.class)
class RetryPolicyPropertiesTest {

  // ==================== DEFAULT TESTS ====================

  @Test
  void givenNoValues_whenCreated_thenPolicyV2Defaults() {
    // When
    RetryPolicyProperties properties = RetryPolicyProperties.defaults();

    // Then
    assertThat(properties.schedule())
        .containsExactly(
            Duration.ofSeconds(10),
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(5),
            Duration.ofHours(10));
    assertThat(properties.cycleHorizon()).isEqualTo(Duration.ofHours(24));
    assertThat(properties.maxRetryAfter()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.deadlineMargin()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.policyVersion()).isEqualTo("v2");
    assertThat(properties.maxAttempts()).isEqualTo(8);
  }

  @Test
  void givenBoundaryValues_whenCreated_thenAccepted() {
    // Given: 99 two-second steps (the shortest step), horizon 24 h, Retry-After 0 and 24 h,
    // margin 0
    List<Duration> steps = Collections.nCopies(99, Duration.ofSeconds(2));

    // When
    RetryPolicyProperties zeroRetryAfter =
        new RetryPolicyProperties(
            steps, Duration.ofHours(24), Duration.ZERO, Duration.ZERO, "v_2-x");
    RetryPolicyProperties dayRetryAfter =
        new RetryPolicyProperties(
            List.of(Duration.ofHours(24)), Duration.ofHours(24), Duration.ofHours(24), null, null);

    // Then
    assertThat(zeroRetryAfter.maxAttempts()).isEqualTo(100);
    assertThat(dayRetryAfter.maxAttempts()).isEqualTo(2);
  }

  @Test
  void givenMutableSchedule_whenSourceChangesAfterCreation_thenPolicyUnchanged() {
    // Given
    List<Duration> steps = new ArrayList<>(List.of(Duration.ofSeconds(5)));
    RetryPolicyProperties properties = new RetryPolicyProperties(steps, null, null, null, null);

    // When
    steps.add(Duration.ofSeconds(10));

    // Then
    assertThat(properties.schedule()).containsExactly(Duration.ofSeconds(5));
    assertThatThrownBy(() -> properties.schedule().add(Duration.ofSeconds(1)))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // ==================== VALIDATION TESTS ====================

  static Stream<Arguments> invalidSchedules() {
    return Stream.of(
        Arguments.of("empty", List.of(), "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "100 steps",
            Collections.nCopies(100, Duration.ofSeconds(2)),
            "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "sub-second step",
            List.of(Duration.ofMillis(500)),
            "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "fractional step",
            List.of(Duration.ofMillis(1500)),
            "hookrelay.delivery.retry.schedule"),
        Arguments.of("zero step", List.of(Duration.ZERO), "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "one-second step (no start-to-start margin)",
            List.of(Duration.ofSeconds(10), Duration.ofSeconds(1)),
            "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "negative step", List.of(Duration.ofSeconds(-10)), "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "step above 24 h",
            List.of(Duration.ofHours(24).plusSeconds(1)),
            "hookrelay.delivery.retry.schedule"),
        Arguments.of(
            "sum above horizon",
            List.of(Duration.ofHours(10), Duration.ofHours(10), Duration.ofHours(5)),
            "hookrelay.delivery.retry.cycle-horizon"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidSchedules")
  void givenInvalidSchedule_whenCreated_thenThrowsNamingTheKey(
      String label, List<Duration> schedule, String key) {
    // When / Then
    assertThatThrownBy(() -> new RetryPolicyProperties(schedule, null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(key);
  }

  @Test
  void givenScheduleWithNullStep_whenCreated_thenThrows() {
    // Given
    List<Duration> steps = new ArrayList<>();
    steps.add(Duration.ofSeconds(10));
    steps.add(null);

    // When / Then
    assertThatThrownBy(() -> new RetryPolicyProperties(steps, null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.retry.schedule");
  }

  @Test
  void givenScheduleSumEqualToHorizon_whenCreated_thenAccepted() {
    // When
    RetryPolicyProperties properties =
        new RetryPolicyProperties(
            List.of(Duration.ofMinutes(30), Duration.ofMinutes(30)),
            Duration.ofHours(1),
            null,
            null,
            null);

    // Then
    assertThat(properties.maxAttempts()).isEqualTo(3);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT0.5S", "PT24H0.5S", "PT24H1S", "PT-1H"})
  void givenInvalidCycleHorizon_whenCreated_thenThrows(String horizon) {
    // When / Then
    assertThatThrownBy(() ->
            new RetryPolicyProperties(
                List.of(Duration.ofSeconds(2)), Duration.parse(horizon), null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.retry.cycle-horizon");
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT-1S", "PT24H1S", "PT48H"})
  void givenMaxRetryAfterOutsideBounds_whenCreated_thenThrows(String maxRetryAfter) {
    // When / Then
    assertThatThrownBy(
            () -> new RetryPolicyProperties(null, null, Duration.parse(maxRetryAfter), null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.retry.max-retry-after");
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT-1S", "PT24H", "PT25H"})
  void givenDeadlineMarginNotBelowHorizonOrNegative_whenCreated_thenThrows(String margin) {
    // When / Then
    assertThatThrownBy(
            () -> new RetryPolicyProperties(null, null, null, Duration.parse(margin), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.retry.deadline-margin");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "v 2", "v2!", "version-with-more-than-thirty-two-chars"})
  void givenInvalidPolicyVersion_whenCreated_thenThrows(String policyVersion) {
    // When / Then
    assertThatThrownBy(() -> new RetryPolicyProperties(null, null, null, null, policyVersion))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.retry.policy-version");
  }
}
