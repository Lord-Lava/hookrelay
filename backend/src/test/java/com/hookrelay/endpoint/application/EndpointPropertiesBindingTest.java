package com.hookrelay.endpoint.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.config.EndpointConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of {@code hookrelay.endpoints.*} (remediation step R5.2; audit M-26): the packaged {@code
 * application.yml} declares the 100-subscription default, and an invalid value or an unknown key
 * aborts startup. The context holds only {@link EndpointConfiguration}.
 */
class EndpointPropertiesBindingTest {

  private static final String PREFIX = "hookrelay.endpoints.";

  private final ApplicationContextRunner endpointContext =
      new ApplicationContextRunner().withUserConfiguration(EndpointConfiguration.class);

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "max-subscriptions-per-endpoint=0",
        "max-subscriptions-per-endpoint=1001",
        "max-subscription-per-endpoint=100"
      })
  void givenInvalidEndpointProperty_whenContextStarts_thenStartupFailsNamingTheBlock(
      String property) {
    // When
    endpointContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains("hookrelay.endpoints");
        });
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 1000})
  void givenBoundaryCap_whenContextStarts_thenBound(int cap) {
    // When
    endpointContext
        .withPropertyValues(PREFIX + "max-subscriptions-per-endpoint=" + cap)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(EndpointProperties.class).maxSubscriptionsPerEndpoint())
              .isEqualTo(cap);
        });
  }

  // ==================== PACKAGED CONFIGURATION TESTS ====================

  @Test
  void givenPackagedApplicationYml_whenBound_thenCapIsTheRecordDefaultOfOneHundred() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    assertThat(packaged)
        .anySatisfy(source ->
            assertThat(source.containsProperty(PREFIX + "max-subscriptions-per-endpoint"))
                .isTrue());

    // When
    endpointContext
        .withInitializer(
            context -> packaged.forEach(context.getEnvironment().getPropertySources()::addFirst))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(EndpointProperties.class))
              .isEqualTo(EndpointProperties.defaults());
          assertThat(context.getBean(EndpointProperties.class).maxSubscriptionsPerEndpoint())
              .isEqualTo(100);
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
