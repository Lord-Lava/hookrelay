package com.hookrelay.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the cardinality backstops of {@link MetricsConfiguration}: a catalogue meter
 * accepts at most the bounded number of distinct values per bounded tag key and denies any further
 * value; the bound is per meter name, and meters outside the catalogue are untouched.
 */
@ExtendWith(MockitoExtension.class)
class MetricsConfigurationTest {

  private MeterRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    new MetricsConfiguration().hookrelayTagValueBounds().customize(registry);
  }

  // ==================== BOUND TESTS ====================

  @ParameterizedTest(name = "{0} tag {1} keeps {2} values")
  @CsvSource({
    "hookrelay.delivery.attempts, error_code, 64",
    "hookrelay.fanout.rejections, reason, 32",
    "hookrelay.delivery.attempts, status_class, 8"
  })
  void givenMoreDistinctValuesThanTheBound_whenRegistered_thenExcessValuesDenied(
      String meter, String key, int limit) {
    // Given: one value more than the bound
    IntStream.rangeClosed(1, limit + 1)
        .forEach(value -> registry.counter(meter, key, "value_" + value).increment());

    // When
    int registered = registry.find(meter).counters().size();

    // Then: the bounded values are registered; the excess one is a no-op meter
    assertThat(registered).isEqualTo(limit);
    assertThat(registry.find(meter).tag(key, "value_" + (limit + 1)).counter()).isNull();
    assertThat(registry.find(meter).tag(key, "value_1").counter())
        .extracting(Counter::count)
        .isEqualTo(1.0);
  }

  @Test
  void givenTwoCatalogueMeters_whenEachUsesItsVocabulary_thenEachHasItsOwnBound() {
    // Given: 30 reasons on each of two meters, 60 distinct values across both
    IntStream.rangeClosed(1, 30)
        .forEach(value -> {
          registry.counter(HookRelayMeters.FANOUT_REJECTIONS, "reason", "r" + value);
          registry.counter(HookRelayMeters.RETENTION_DELETED, "reason", "q" + value);
        });

    // When
    int fanout = registry.find(HookRelayMeters.FANOUT_REJECTIONS).counters().size();
    int retention = registry.find(HookRelayMeters.RETENTION_DELETED).counters().size();

    // Then: a shared bound of 32 would have denied 28 of them
    assertThat(fanout).isEqualTo(30);
    assertThat(retention).isEqualTo(30);
  }

  @Test
  void givenMeterOutsideTheCatalogue_whenManyValuesRegistered_thenNotBounded() {
    // Given: a framework meter (for example http.server.requests) with many status values
    IntStream.rangeClosed(1, 100)
        .forEach(value -> registry.counter("http.server.requests", "status_class", "s" + value));

    // When
    int registered = registry.find("http.server.requests").counters().size();

    // Then
    assertThat(registered).isEqualTo(100);
  }

  @Test
  void givenCatalogueMeterWithAnUnboundedKey_whenRegistered_thenOtherKeysUnaffected() {
    // Given: the loop tag is a closed set by construction and carries no backstop
    IntStream.rangeClosed(1, 10)
        .forEach(value ->
            registry.counter(HookRelayMeters.SCHEDULER_LOOP_FAILURES, "loop", "l" + value));

    // When
    int registered = registry.find(HookRelayMeters.SCHEDULER_LOOP_FAILURES).counters().size();

    // Then
    assertThat(registered).isEqualTo(10);
  }

  // ==================== FILTER LIST TESTS ====================

  @Test
  void givenCatalogue_whenFiltersBuilt_thenOnePerMeterAndBoundedKey() {
    // When
    int filters = MetricsConfiguration.tagValueBounds().size();

    // Then
    assertThat(filters)
        .isEqualTo(
            HookRelayMeters.METER_NAMES.size() * MetricsConfiguration.TAG_VALUE_LIMITS.size());
  }
}
