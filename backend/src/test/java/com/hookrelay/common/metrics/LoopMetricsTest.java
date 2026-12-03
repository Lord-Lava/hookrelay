package com.hookrelay.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link LoopMetrics}: one timer sample per tick, a failure counter for ticks
 * that hit a failure, and a last-success gauge that only a successful tick advances.
 */
@ExtendWith(MockitoExtension.class)
class LoopMetricsTest {

  private static final Instant NOW = Instant.parse("2026-12-02T10:15:30Z");

  private MeterRegistry registry;
  private LoopMetrics loopMetrics;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    loopMetrics =
        new LoopMetrics(registry, HookRelayMeters.LOOP_DISPATCH, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  // ==================== REGISTRATION TESTS ====================

  @Test
  void givenNewLoop_whenRegistered_thenMetersExistWithZeroValues() {
    // Given: no tick yet

    // When
    Timer duration = timer();

    // Then
    assertThat(duration.count()).isZero();
    assertThat(failures()).isZero();
    assertThat(lastSuccess()).isZero();
  }

  // ==================== RECORDING TESTS ====================

  @Test
  void givenSuccessfulTick_whenRecorded_thenDurationAndLastSuccessAdvance() {
    // Given
    long started = System.nanoTime();

    // When
    loopMetrics.record(started, true);

    // Then
    assertThat(timer().count()).isEqualTo(1);
    assertThat(failures()).isZero();
    assertThat(lastSuccess()).isEqualTo(NOW.getEpochSecond());
  }

  @Test
  void givenFailedTick_whenRecorded_thenFailureCountedAndLastSuccessUnchanged() {
    // Given
    long started = System.nanoTime();

    // When
    loopMetrics.record(started, false);

    // Then
    assertThat(timer().count()).isEqualTo(1);
    assertThat(failures()).isEqualTo(1.0);
    assertThat(lastSuccess()).isZero();
  }

  @Test
  void givenTwoLoops_whenRecorded_thenSeriesSeparatedByLoopTag() {
    // Given
    LoopMetrics outbox = new LoopMetrics(registry, HookRelayMeters.LOOP_OUTBOX);

    // When
    outbox.record(System.nanoTime(), false);
    loopMetrics.record(System.nanoTime(), true);

    // Then
    assertThat(registry.find(HookRelayMeters.SCHEDULER_LOOP_FAILURES).counters()).hasSize(2);
    assertThat(
            registry
                .get(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
                .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_OUTBOX)
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(failures()).isZero();
  }

  // ==================== HELPERS ====================

  private Timer timer() {
    return registry
        .get(HookRelayMeters.SCHEDULER_LOOP_DURATION)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_DISPATCH)
        .timer();
  }

  private double failures() {
    return registry
        .get(HookRelayMeters.SCHEDULER_LOOP_FAILURES)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_DISPATCH)
        .counter()
        .count();
  }

  private double lastSuccess() {
    return registry
        .get(HookRelayMeters.SCHEDULER_LOOP_LAST_SUCCESS)
        .tag(HookRelayMeters.LOOP, HookRelayMeters.LOOP_DISPATCH)
        .gauge()
        .value();
  }
}
