package com.hookrelay.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for the defaults and bounds of {@link MetricsSamplerProperties}. */
@ExtendWith(MockitoExtension.class)
class MetricsSamplerPropertiesTest {

  // ==================== DEFAULT TESTS ====================

  @Test
  void givenNoSettings_whenBound_thenEnabledEveryThirtySeconds() {
    // When
    MetricsSamplerProperties properties = MetricsSamplerProperties.defaults();

    // Then
    assertThat(properties.enabled()).isTrue();
    assertThat(properties.interval()).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  void givenSamplerDisabled_whenBound_thenDisabledWithDefaultInterval() {
    // When
    MetricsSamplerProperties properties = new MetricsSamplerProperties(false, null);

    // Then
    assertThat(properties.enabled()).isFalse();
    assertThat(properties.interval()).isEqualTo(Duration.ofSeconds(30));
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"PT1S", "PT15S", "PT5M", "PT10M"})
  void givenIntervalWithinBounds_whenBound_thenAccepted(String interval) {
    // When
    MetricsSamplerProperties properties =
        new MetricsSamplerProperties(true, Duration.parse(interval));

    // Then
    assertThat(properties.interval()).isEqualTo(Duration.parse(interval));
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT0.999S", "PT10M0.001S", "PT1H", "-PT30S"})
  void givenIntervalOutsideBounds_whenBound_thenRejected(String interval) {
    // When / Then
    assertThatThrownBy(() -> new MetricsSamplerProperties(true, Duration.parse(interval)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.metrics.sampler.interval");
  }
}
