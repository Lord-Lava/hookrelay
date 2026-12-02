package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.MetricsSamplerProperties;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.DeliveryStore.QueueStatistics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Pure unit tests for {@link DeliveryQueueMetricsSampler}: failure classification and the scheduled
 * run's process boundary, with the store mocked.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryQueueMetricsSamplerTest {

  private static final QueueStatistics SAMPLE =
      new QueueStatistics(7, 3, 1, 4, 600.0, 7_200.0, 1_796_200_000.0);

  @Mock private DeliveryStore deliveryStore;

  private MeterRegistry registry;
  private DeliveryQueueMetricsSampler sampler;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    sampler =
        new DeliveryQueueMetricsSampler(
            deliveryStore, new MetricsSamplerProperties(true, Duration.ofSeconds(1)), registry);
  }

  // ==================== SAMPLE TESTS ====================

  @Test
  void givenStatistics_whenSampled_thenEveryGaugeReportsItsValue() {
    // Given
    when(deliveryStore.queueStatistics()).thenReturn(SAMPLE);

    // When
    boolean sampled = sampler.sample();

    // Then
    assertThat(sampled).isTrue();
    assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isEqualTo(7.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DUE)).isEqualTo(3.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_IN_PROGRESS)).isEqualTo(1.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED)).isEqualTo(4.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DUE_OLDEST_AGE)).isEqualTo(600.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED_OLDEST_AGE)).isEqualTo(7_200.0);
    assertThat(gauge(HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS)).isEqualTo(1_796_200_000.0);
  }

  @Test
  void givenStatementTimeout_whenSampled_thenFailureCountedAndGaugesKeepLastValues() {
    // Given
    when(deliveryStore.queueStatistics())
        .thenReturn(SAMPLE)
        .thenThrow(new QueryTimeoutException("canceling statement due to statement timeout"));
    sampler.sample();

    // When
    boolean sampled = sampler.sample();

    // Then
    assertThat(sampled).isFalse();
    assertThat(failures()).isEqualTo(1.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isEqualTo(7.0);
  }

  @Test
  void givenNoConnection_whenSampled_thenFailureCountedAndGaugesStayNaN() {
    // Given
    when(deliveryStore.queueStatistics())
        .thenThrow(new CannotCreateTransactionException("pool closed"));

    // When
    boolean sampled = sampler.sample();

    // Then
    assertThat(sampled).isFalse();
    assertThat(failures()).isEqualTo(1.0);
    assertThat(gauge(HookRelayMeters.DELIVERY_DEAD_LETTERED)).isNaN();
    assertThat(gauge(HookRelayMeters.METRICS_SAMPLER_LAST_SUCCESS)).isNaN();
  }

  // ==================== SCHEDULE TESTS ====================

  @Test
  void givenUnexpectedFailure_whenScheduledSampleRuns_thenCountedAndLaterSamplesStillRun() {
    // Given: the first scheduled sample fails with an unclassified exception
    when(deliveryStore.queueStatistics())
        .thenThrow(new IllegalStateException("unexpected"))
        .thenReturn(SAMPLE);

    // When
    sampler.start();

    // Then: the failure did not cancel the fixed-delay schedule
    try {
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(gauge(HookRelayMeters.DELIVERY_QUEUED)).isEqualTo(7.0));
      assertThat(failures()).isEqualTo(1.0);
      verify(deliveryStore, atLeast(2)).queueStatistics();
    } finally {
      sampler.stop();
    }
  }

  @Test
  void givenStartedSampler_whenStartedAgain_thenStillOneScheduleAndStopEndsIt() {
    // Given: the first scheduled sample may or may not run before the stop
    lenient().when(deliveryStore.queueStatistics()).thenReturn(SAMPLE);
    sampler.start();

    // When
    sampler.start();
    sampler.stop();

    // Then
    assertThat(sampler.isRunning()).isFalse();
  }

  // ==================== HELPERS ====================

  private double gauge(String name) {
    return registry.get(name).gauge().value();
  }

  private double failures() {
    return registry.get(HookRelayMeters.METRICS_SAMPLER_FAILURES).counter().count();
  }
}
