package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of {@code hookrelay.delivery.retry.*} through Spring Boot's real configuration-properties
 * binder (ADR-018, audit M-04): the packaged {@code application.yml} declares every key with the
 * record defaults, an operator override replaces the schedule, and an invalid or unknown key aborts
 * context startup. The context holds only {@link RetrySchedulerConfiguration}; no database.
 */
class RetryPolicyBindingTest {

  private static final String PREFIX = "hookrelay.delivery.retry.";

  private final ApplicationContextRunner retryContext =
      new ApplicationContextRunner().withUserConfiguration(RetrySchedulerConfiguration.class);

  // ==================== PACKAGED CONFIGURATION TESTS ====================

  @Test
  void givenPackagedApplicationYml_whenBound_thenEveryRetryKeyDeclaredWithTheRecordDefaults() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));

    // Then: the block is visible to operators, key by key
    for (String key :
        List.of(
            "schedule", "cycle-horizon", "max-retry-after", "deadline-margin", "policy-version")) {
      assertThat(packaged)
          .as("application.yml declares %s%s", PREFIX, key)
          .anySatisfy(source -> assertThat(source.containsProperty(PREFIX + key)).isTrue());
    }

    // When
    retryContext
        .withInitializer(
            context -> packaged.forEach(context.getEnvironment().getPropertySources()::addFirst))
        .run(context -> {
          // Then: it binds to exactly the record defaults
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(RetryPolicyProperties.class))
              .isEqualTo(RetryPolicyProperties.defaults());
          DeliveryPolicy policy = context.getBean(DeliveryPolicyProvider.class).current();
          assertThat(policy.version()).isEqualTo("v2");
          assertThat(policy.maxAttempts()).isEqualTo(8);
          assertThat(policy.horizon()).isEqualTo(Duration.ofHours(24));
          assertThat(context.getBean(RetryScheduler.class).maxAttempts()).isEqualTo(8);
        });
  }

  @Test
  void givenNoRetryProperties_whenContextStarts_thenBeansUseTheDefaults() {
    // When
    retryContext.run(context -> {
      // Then
      assertThat(context).hasNotFailed();
      assertThat(context.getBean(RetryPolicyProperties.class))
          .isEqualTo(RetryPolicyProperties.defaults());
    });
  }

  @Test
  void givenCommaSeparatedScheduleOverride_whenBound_thenScheduleReplacedAndAttemptsFollow() {
    // When: the documented rollback form (the pre-v2 nominal window)
    retryContext
        .withPropertyValues(PREFIX + "schedule=10s,20s,40s,80s,160s,320s,640s,1h")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(RetryScheduler.class).schedule())
              .containsExactly(
                  Duration.ofSeconds(10),
                  Duration.ofSeconds(20),
                  Duration.ofSeconds(40),
                  Duration.ofSeconds(80),
                  Duration.ofSeconds(160),
                  Duration.ofSeconds(320),
                  Duration.ofSeconds(640),
                  Duration.ofHours(1));
          assertThat(context.getBean(DeliveryPolicyProvider.class).current().maxAttempts())
              .isEqualTo(9);
        });
  }

  @Test
  void givenEnvironmentVariableOverride_whenBoundOverPackagedYml_thenScheduleReplaced() {
    // Given: the packaged block plus the documented environment-variable form, which wins
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    SystemEnvironmentPropertySource environment =
        new SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            Map.of("HOOKRELAY_DELIVERY_RETRY_SCHEDULE", "10s,20s,40s,80s,160s,320s,640s"));

    // When
    retryContext
        .withInitializer(context -> {
          MutablePropertySources sources = context.getEnvironment().getPropertySources();
          packaged.forEach(sources::addLast);
          sources.addFirst(environment);
        })
        .run(context -> {
          // Then: seven steps of the pre-v2 nominal window; the other keys keep the yml values
          assertThat(context).hasNotFailed();
          RetryPolicyProperties properties = context.getBean(RetryPolicyProperties.class);
          assertThat(properties.schedule())
              .extracting(Duration::toSeconds)
              .containsExactly(10L, 20L, 40L, 80L, 160L, 320L, 640L);
          assertThat(properties.cycleHorizon()).isEqualTo(Duration.ofHours(24));
          assertThat(context.getBean(DeliveryPolicyProvider.class).current().maxAttempts())
              .isEqualTo(8);
        });
  }

  // ==================== STARTUP FAILURE TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "schedule=500ms",
        "schedule=10s,1500ms",
        "schedule=10h,10h,5h",
        "schedule=0s",
        "schedule=25h",
        "cycle-horizon=25h",
        "cycle-horizon=1h",
        "max-retry-after=-1s",
        "max-retry-after=2d",
        "deadline-margin=24h",
        "policy-version=v 2",
        "schedual=10s"
      })
  void givenInvalidRetryProperty_whenContextStarts_thenStartupFailsNamingTheBlock(String property) {
    // When
    retryContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains("hookrelay.delivery.retry");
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
