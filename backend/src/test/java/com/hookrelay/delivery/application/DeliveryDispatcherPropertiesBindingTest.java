package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding rules of {@link DeliveryDispatcherProperties} through Spring Boot's real configuration
 * properties binder ({@link ApplicationContextRunner}: a minimal context holding only these
 * properties; no application beans, no database). The per-endpoint keys removed in remediation step
 * R3.2 must fail startup instead of being ignored.
 */
class DeliveryDispatcherPropertiesBindingTest {

  private static final String MIN_CLAIM_INTERVAL =
      "hookrelay.delivery.dispatcher.min-claim-interval";

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(BindingConfiguration.class);

  // ==================== REMOVED KEY TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "hookrelay.delivery.dispatcher.max-concurrent-per-endpoint",
        "hookrelay.delivery.dispatcher.rate-per-endpoint-per-second"
      })
  void givenRemovedPerEndpointKey_whenBinding_thenStartupFailsNamingTheKey(String removedKey) {
    runner
        .withPropertyValues(removedKey + "=2", "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(context)
              .getFailure()
              .hasStackTraceContaining("left unbound")
              .hasStackTraceContaining(removedKey);
        });
  }

  // ==================== PER-PROJECT KEY TESTS ====================

  @Test
  void givenPerProjectKeys_whenBinding_thenBound() {
    runner
        .withPropertyValues(
            "hookrelay.delivery.dispatcher.max-concurrent-per-project=6",
            "hookrelay.delivery.dispatcher.rate-per-project-per-second=30",
            "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          DeliveryDispatcherProperties properties =
              context.getBean(DeliveryDispatcherProperties.class);
          assertThat(properties.maxConcurrentPerProject()).isEqualTo(6);
          assertThat(properties.ratePerProjectPerSecond()).isEqualTo(30);
          assertThat(properties.instanceId()).isEqualTo("node-1");
        });
  }

  // ==================== HOUSEKEEPING KEY TESTS ====================

  @Test
  void givenHousekeepingKeys_whenBinding_thenBound() {
    runner
        .withPropertyValues(
            "hookrelay.delivery.dispatcher.housekeeping-batch-size=200",
            "hookrelay.delivery.dispatcher.max-batches-per-tick=7",
            "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          DeliveryDispatcherProperties properties =
              context.getBean(DeliveryDispatcherProperties.class);
          assertThat(properties.housekeepingBatchSize()).isEqualTo(200);
          assertThat(properties.maxBatchesPerTick()).isEqualTo(7);
        });
  }

  // ==================== CLAIM INTERVAL KEY TESTS ====================

  @Test
  void givenClaimIntervalKeys_whenBinding_thenBound() {
    runner
        .withPropertyValues(
            "hookrelay.delivery.dispatcher.polling-interval=500ms",
            "hookrelay.delivery.dispatcher.min-claim-interval=40ms",
            "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          DeliveryDispatcherProperties properties =
              context.getBean(DeliveryDispatcherProperties.class);
          assertThat(properties.pollingInterval()).isEqualTo(Duration.ofMillis(500));
          assertThat(properties.minClaimInterval()).isEqualTo(Duration.ofMillis(40));
        });
  }

  @Test
  void givenMinimumAbovePollingInterval_whenBinding_thenStartupFailsNamingTheKey() {
    runner
        .withPropertyValues(
            "hookrelay.delivery.dispatcher.polling-interval=100ms",
            "hookrelay.delivery.dispatcher.min-claim-interval=101ms",
            "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(context)
              .getFailure()
              .hasStackTraceContaining("hookrelay.delivery.dispatcher.min-claim-interval");
        });
  }

  @Test
  void givenShortPollingIntervalAndOmittedMinimum_whenBinding_thenMinimumFollowsPollingInterval() {
    runner
        .withPropertyValues(
            "hookrelay.delivery.dispatcher.polling-interval=10ms",
            "hookrelay.delivery.dispatcher.instance-id=node-1")
        .run(context -> {
          // Then: a 10 ms polling interval, valid before min-claim-interval existed, still starts
          assertThat(context).hasNotFailed();
          DeliveryDispatcherProperties properties =
              context.getBean(DeliveryDispatcherProperties.class);
          assertThat(properties.pollingInterval()).isEqualTo(Duration.ofMillis(10));
          assertThat(properties.minClaimInterval()).isEqualTo(Duration.ofMillis(10));
        });
  }

  @ParameterizedTest
  @CsvSource({"'', 250, 25", "10ms, 10, 10"})
  void givenPackagedApplicationYml_whenBindingWithPollingInterval_thenMinimumTakesTheRecordDefault(
      String pollingInterval, long expectedPollingMillis, long expectedMinimumMillis) {
    // Given: the packaged file leaves min-claim-interval unset, so the record default applies
    List<PropertySource<?>> packaged = packagedApplicationYml();
    assertThat(packaged)
        .as("application.yml must not pin %s", MIN_CLAIM_INTERVAL)
        .noneSatisfy(source -> assertThat(source.containsProperty(MIN_CLAIM_INTERVAL)).isTrue());
    Map<String, Object> overrides = new HashMap<>();
    overrides.put("hookrelay.delivery.dispatcher.instance-id", "node-1");
    if (!pollingInterval.isEmpty()) {
      overrides.put("hookrelay.delivery.dispatcher.polling-interval", pollingInterval);
    }

    // When
    runner
        .withInitializer(context -> {
          MutablePropertySources sources = context.getEnvironment().getPropertySources();
          packaged.forEach(sources::addFirst);
          sources.addFirst(new MapPropertySource("overrides", overrides));
        })
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          DeliveryDispatcherProperties properties =
              context.getBean(DeliveryDispatcherProperties.class);
          assertThat(properties.pollingInterval())
              .isEqualTo(Duration.ofMillis(expectedPollingMillis));
          assertThat(properties.minClaimInterval())
              .isEqualTo(Duration.ofMillis(expectedMinimumMillis));
        });
  }

  private static List<PropertySource<?>> packagedApplicationYml() {
    try {
      return new YamlPropertySourceLoader()
          .load("packaged-application-yml", new ClassPathResource("application.yml"));
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  /**
   * Registered with the runner only. Deliberately not a {@code @Configuration}: contexts built with
   * {@code SpringApplicationBuilder} in other tests scan {@code com.hookrelay} without Spring
   * Boot's test exclusion filter and would pick a stereotype up.
   */
  @EnableConfigurationProperties(DeliveryDispatcherProperties.class)
  static class BindingConfiguration {}
}
