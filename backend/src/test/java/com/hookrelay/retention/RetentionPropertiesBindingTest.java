package com.hookrelay.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.hookrelay.config.OutboxConfiguration;
import com.hookrelay.config.RetentionConfiguration;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of {@code hookrelay.retention.*} through Spring Boot's configuration-properties binder
 * (remediation step R5.2): the packaged {@code application.yml} ships the job disabled with the
 * record defaults, every invalid value or unknown key aborts startup, and an enabled job requires
 * one scheduler thread per loop. The context holds only the configuration classes and a mocked
 * store; no database or broker.
 */
class RetentionPropertiesBindingTest {

  private static final String PREFIX = "hookrelay.retention.";

  private final ApplicationContextRunner retentionContext =
      new ApplicationContextRunner()
          .withUserConfiguration(
              RetentionConfiguration.class, OutboxConfiguration.class, SchedulerSettings.class)
          .withBean(RetentionStore.class, () -> mock(RetentionStore.class))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

  // ==================== STARTUP INVARIANT TESTS ====================

  @Test
  void givenRetentionShorterThanFanoutCap_whenBindProperties_thenStartupFails() {
    // When: 29 days, one day less than the cap of every cycle deadline (FanoutStore)
    retentionContext
        .withPropertyValues(PREFIX + "event-retention=29d")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.retention.event-retention must be at least 30 days, the cap of every"
                      + " delivery cycle deadline");
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "batch-size=0",
        "batch-size=1001",
        "max-batches-per-run=0",
        "max-batches-per-run=1001",
        "outbox-published-age=59m",
        "deleted-row-age=6d",
        "audit-age=0s",
        "fanout-rejection-age=0s",
        "email-message-age=6d23h",
        "interval=0s",
        "initial-delay=-1s",
        "event-retension=30d"
      })
  void givenInvalidRetentionProperty_whenContextStarts_thenStartupFailsNamingTheBlock(
      String property) {
    // When
    retentionContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains("hookrelay.retention");
        });
  }

  @Test
  void givenTightestValidValues_whenBindProperties_thenStarts() {
    // When
    retentionContext
        .withPropertyValues(
            PREFIX + "event-retention=30d",
            PREFIX + "outbox-published-age=1h",
            PREFIX + "deleted-row-age=7d",
            PREFIX + "email-message-age=7d",
            PREFIX + "batch-size=1000",
            PREFIX + "max-batches-per-run=1",
            PREFIX + "initial-delay=0s")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          RetentionProperties properties = context.getBean(RetentionProperties.class);
          assertThat(properties.eventRetention()).isEqualTo(Duration.ofDays(30));
          assertThat(properties.outboxPublishedAge()).isEqualTo(Duration.ofHours(1));
          assertThat(properties.deletedRowAge()).isEqualTo(Duration.ofDays(7));
          assertThat(properties.emailMessageAge()).isEqualTo(Duration.ofDays(7));
          assertThat(properties.batchSize()).isEqualTo(1000);
        });
  }

  // ==================== JOB WIRING TESTS ====================

  @Test
  void givenNoRetentionProperties_whenContextStarts_thenDisabledWithApprovedDefaultsAndNoJob() {
    // When
    retentionContext.run(context -> {
      // Then
      assertThat(context).hasNotFailed().doesNotHaveBean(RetentionJob.class);
      RetentionProperties properties = context.getBean(RetentionProperties.class);
      assertThat(properties).isEqualTo(RetentionProperties.defaults());
      assertThat(properties.enabled()).isFalse();
      assertThat(properties.interval()).isEqualTo(Duration.ofMinutes(10));
      assertThat(properties.initialDelay()).isEqualTo(Duration.ofMinutes(2));
      assertThat(properties.batchSize()).isEqualTo(500);
      assertThat(properties.maxBatchesPerRun()).isEqualTo(100);
      assertThat(properties.eventRetention()).isEqualTo(Duration.ofDays(30));
      assertThat(properties.outboxPublishedAge()).isEqualTo(Duration.ofHours(24));
      assertThat(properties.deletedRowAge()).isEqualTo(Duration.ofDays(30));
      assertThat(properties.auditAge()).isEqualTo(Duration.ofDays(90));
      assertThat(properties.emailMessageAge()).isEqualTo(Duration.ofDays(30));
    });
  }

  @ParameterizedTest(name = "{displayName} [pool={0}, dispatcher={1}, starts={2}]")
  @CsvSource({"5, true, true", "4, true, false", "2, false, true", "1, false, false"})
  void givenRetentionEnabled_whenContextStarts_thenOneSchedulerThreadPerLoopRequired(
      int poolSize, boolean dispatcherEnabled, boolean starts) {
    // When: the outbox publisher is enabled (its default); the dispatcher adds three loops
    retentionContext
        .withUserConfiguration(DispatcherSettings.class)
        .withPropertyValues(
            PREFIX + "enabled=true",
            "spring.task.scheduling.pool.size=" + poolSize,
            "hookrelay.delivery.dispatcher.enabled=" + dispatcherEnabled)
        .run(context -> {
          // Then
          if (starts) {
            assertThat(context).hasNotFailed().hasSingleBean(RetentionJob.class);
          } else {
            assertThat(context).hasFailed();
            assertThat(messageChain(context.getStartupFailure()))
                .contains("spring.task.scheduling.pool.size (" + poolSize + ") is below");
          }
        });
  }

  // ==================== PACKAGED CONFIGURATION TESTS ====================

  @Test
  void givenPackagedApplicationYml_whenBound_thenEveryRetentionKeyDeclaredAndJobDisabled() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    for (String key :
        List.of(
            "enabled",
            "interval",
            "initial-delay",
            "batch-size",
            "max-batches-per-run",
            "event-retention",
            "outbox-published-age",
            "deleted-row-age",
            "audit-age",
            "fanout-rejection-age")) {
      assertThat(packaged)
          .as("application.yml declares %s%s", PREFIX, key)
          .anySatisfy(source -> assertThat(source.containsProperty(PREFIX + key)).isTrue());
    }

    // When: only the packaged file is visible; the process environment and system properties are
    // removed, so an inherited RETENTION_ENABLED (or -Dhookrelay.retention.*) cannot hide the
    // file's own fallback
    retentionContext
        .withInitializer(context -> {
          MutablePropertySources sources = context.getEnvironment().getPropertySources();
          sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
          sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
          packaged.forEach(sources::addFirst);
        })
        .run(context -> {
          // Then: RETENTION_ENABLED resolves to the file's fallback, so the job is off; every value
          // is the default
          assertThat(context).hasNotFailed().doesNotHaveBean(RetentionJob.class);
          assertThat(context.getBean(RetentionProperties.class))
              .isEqualTo(RetentionProperties.defaults());
          assertThat(context.getBean(TaskSchedulingProperties.class).getPool().getSize())
              .isEqualTo(7);
        });
  }

  @Test
  void givenPackagedApplicationYml_whenRead_thenSchedulerPoolCommentListsExactlyTheSevenLoops()
      throws IOException {
    // Given
    String yaml =
        new ClassPathResource("application.yml").getContentAsString(StandardCharsets.UTF_8);
    int size = yaml.indexOf("        size: 7");
    int comment = yaml.lastIndexOf("pool:", size);

    // When
    List<String> loops =
        yaml.substring(comment, size)
            .lines()
            .map(String::strip)
            .filter(line -> line.matches("#\\s+[1-9]\\.\\s.*"))
            .map(line -> line.replaceFirst("#\\s+[1-9]\\.\\s+", "").split(" {2,}")[0])
            .toList();

    // Then
    assertThat(size).isPositive();
    assertThat(loops)
        .containsExactly(
            "outbox",
            "dispatch",
            "lease recovery",
            "horizon expiry",
            "retention",
            "offboarding",
            "email");
  }

  // ==================== HELPERS ====================

  /** Binds {@code spring.task.scheduling.*}, as Spring Boot's task auto-configuration does. */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(TaskSchedulingProperties.class)
  static class SchedulerSettings {}

  /** Binds {@code hookrelay.delivery.dispatcher.*}, as the dispatcher configuration does. */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(DeliveryDispatcherProperties.class)
  static class DispatcherSettings {}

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
