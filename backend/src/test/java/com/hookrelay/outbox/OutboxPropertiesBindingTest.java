package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.config.OutboxConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of {@code hookrelay.outbox.*} through Spring Boot's configuration-properties binder
 * (ADR-021): the packaged {@code application.yml} declares every key with the record defaults, and
 * an invalid value or an unknown key aborts context startup with a message naming the key. The
 * context holds only {@link OutboxConfiguration}; no database or broker.
 */
class OutboxPropertiesBindingTest {

  private static final String PREFIX = "hookrelay.outbox.";

  private final ApplicationContextRunner outboxContext =
      new ApplicationContextRunner().withUserConfiguration(OutboxConfiguration.class);

  // ==================== STARTUP INVARIANT TESTS ====================

  @ParameterizedTest(name = "{displayName} [confirm-timeout-seconds={0}, lease-seconds={1}]")
  @CsvSource({"25, 30", "26, 30", "30, 30", "40, 30", "5, 10", "1, 6"})
  void givenConfirmTimeoutNotBelowLease_whenBindOutboxProperties_thenStartupFails(
      int confirmTimeoutSeconds, int leaseSeconds) {
    // When: confirm-timeout-seconds + 5 >= lease-seconds
    outboxContext
        .withPropertyValues(
            PREFIX + "confirm-timeout-seconds=" + confirmTimeoutSeconds,
            PREFIX + "lease-seconds=" + leaseSeconds)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.outbox.lease-seconds must be at most 3600 and greater than"
                      + " confirm-timeout-seconds + 5");
        });
  }

  @Test
  void givenConfirmTimeoutSixSecondsBelowLease_whenBindOutboxProperties_thenStarts() {
    // When: the tightest valid pair
    outboxContext
        .withPropertyValues(PREFIX + "confirm-timeout-seconds=24", PREFIX + "lease-seconds=30")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          OutboxProperties properties = context.getBean(OutboxProperties.class);
          assertThat(properties.confirmTimeoutSeconds()).isEqualTo(24);
          assertThat(properties.leaseSeconds()).isEqualTo(30);
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "batch-size=0",
        "batch-size=501",
        "max-batches-per-poll=0",
        "max-batches-per-poll=101",
        "max-immediate-polls=-1",
        "max-immediate-polls=101",
        "confirm-timeout-seconds=0",
        "confirm-timeout-seconds=301",
        "lease-seconds=3601",
        "max-publish-backoff-seconds=0",
        "max-publish-backoff-seconds=3601",
        "poll-interval=0",
        "metrics-sample-interval=0s",
        "batch-sise=25"
      })
  void givenInvalidOutboxProperty_whenContextStarts_thenStartupFailsNamingTheBlock(
      String property) {
    // When
    outboxContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains("hookrelay.outbox");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"poll-interval", "metrics-sample-interval"})
  void givenIntervalBeyondNanosecondRange_whenContextStarts_thenStartupFailsNamingTheKey(
      String key) {
    // When: 365,000 days do not fit the long nanosecond count the publisher measures with
    outboxContext
        .withPropertyValues(PREFIX + key + "=365000d")
        .run(context -> {
          // Then: refused at startup, not by the first round or poll that converts it
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  PREFIX
                      + key
                      + " must be at most "
                      + OutboxProperties.MAX_INTERVAL_DAYS
                      + " days");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"poll-interval", "metrics-sample-interval"})
  void givenIntervalAtNanosecondRangeLimit_whenContextStarts_thenStarts(String key) {
    // When
    outboxContext
        .withPropertyValues(PREFIX + key + "=" + OutboxProperties.MAX_INTERVAL_DAYS + "d")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
        });
  }

  // ==================== PACKAGED CONFIGURATION TESTS ====================

  @Test
  void givenPackagedApplicationYml_whenBound_thenEveryOutboxKeyDeclaredWithTheRecordDefaults() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    for (String key :
        List.of(
            "enabled",
            "scheduling-enabled",
            "poll-interval",
            "batch-size",
            "max-batches-per-poll",
            "max-immediate-polls",
            "lease-seconds",
            "confirm-timeout-seconds",
            "max-publish-backoff-seconds",
            "metrics-sample-interval")) {
      assertThat(packaged)
          .as("application.yml declares %s%s", PREFIX, key)
          .anySatisfy(source -> assertThat(source.containsProperty(PREFIX + key)).isTrue());
    }

    // When
    outboxContext
        .withInitializer(
            context -> packaged.forEach(context.getEnvironment().getPropertySources()::addFirst))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(OutboxProperties.class))
              .isEqualTo(OutboxProperties.defaults());
        });
  }

  @Test
  void givenNoOutboxProperties_whenContextStarts_thenDefaultsApply() {
    // When
    outboxContext.run(context -> {
      // Then
      assertThat(context).hasNotFailed();
      OutboxProperties properties = context.getBean(OutboxProperties.class);
      assertThat(properties).isEqualTo(OutboxProperties.defaults());
      assertThat(properties.batchSize()).isEqualTo(25);
      assertThat(properties.maxBatchesPerPoll()).isEqualTo(20);
      assertThat(properties.maxImmediatePolls()).isEqualTo(4);
      assertThat(properties.leaseSeconds()).isEqualTo(30);
      assertThat(properties.confirmTimeoutSeconds()).isEqualTo(5);
      assertThat(properties.pollInterval()).isEqualTo(Duration.ofSeconds(1));
      assertThat(properties.metricsSampleInterval()).isEqualTo(Duration.ofSeconds(10));
    });
  }

  private static List<PropertySource<?>> load(ClassPathResource resource) {
    try {
      return new YamlPropertySourceLoader().load("packaged-application-yml", resource);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  private static String messageChain(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.add(String.valueOf(cause.getMessage()));
    }
    return String.join(" | ", messages);
  }
}
