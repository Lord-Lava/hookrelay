package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of the project request quota {@code hookrelay.rate-limit.*} from the packaged {@code
 * application.yml}, without overrides: the defaults that the developer documentation publishes
 * (claim {@code project-request-quota} of {@code docs-site/claims.json}, 1000 requests per 60
 * seconds) and their environment variables. The process environment is removed from the context, so
 * the test proves the file's defaults whatever the machine sets. The context holds only the
 * binding; the HTTP behaviour over the quota is proven by {@code HttpSecurityIntegrationTest}.
 */
class RateLimitPropertiesBindingTest {

  private static final List<PropertySource<?>> PACKAGED = load();

  private final ApplicationContextRunner context =
      new ApplicationContextRunner().withUserConfiguration(BindingConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(RateLimitProperties.class)
  static class BindingConfiguration {}

  // ==================== DEFAULTS ====================

  @Test
  void givenPackagedApplicationYmlWithoutOverrides_whenBound_thenThousandRequestsPerSixtySeconds() {
    // Given: the packaged file declares both keys through their environment variables
    assertThat(PACKAGED)
        .anySatisfy(source ->
            assertThat(source.getProperty("hookrelay.rate-limit.requests"))
                .hasToString("${PROJECT_REQUESTS_PER_WINDOW:1000}"));
    assertThat(PACKAGED)
        .anySatisfy(source ->
            assertThat(source.getProperty("hookrelay.rate-limit.window-seconds"))
                .hasToString("${PROJECT_REQUEST_WINDOW_SECONDS:60}"));

    // When
    context
        .withInitializer(applicationContext -> packagedOnly(applicationContext, Map.of()))
        .run(bound -> {
          // Then
          assertThat(bound).hasNotFailed();
          assertThat(bound.getBean(RateLimitProperties.class))
              .isEqualTo(new RateLimitProperties(1000, 60));
        });
  }

  // ==================== OVERRIDES ====================

  @ParameterizedTest(name = "{displayName} [{0}={1}]")
  @CsvSource({
    "PROJECT_REQUESTS_PER_WINDOW, 50, 50, 60",
    "PROJECT_REQUEST_WINDOW_SECONDS, 10, 1000, 10"
  })
  void givenEnvironmentVariable_whenBound_thenItReplacesTheDefault(
      String variable, String value, int requests, int windowSeconds) {
    // When: the deployment sets one of the documented variables
    context
        .withInitializer(
            applicationContext -> packagedOnly(applicationContext, Map.of(variable, value)))
        .run(bound -> {
          // Then
          assertThat(bound).hasNotFailed();
          assertThat(bound.getBean(RateLimitProperties.class))
              .isEqualTo(new RateLimitProperties(requests, windowSeconds));
        });
  }

  /**
   * Leaves the packaged file as the only configuration: the process environment and the system
   * properties are replaced by {@code environment} (empty for none).
   */
  private static void packagedOnly(
      ConfigurableApplicationContext applicationContext, Map<String, Object> environment) {
    MutablePropertySources sources = applicationContext.getEnvironment().getPropertySources();
    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
    sources.addFirst(new MapPropertySource("test-environment", environment));
    PACKAGED.forEach(sources::addLast);
  }

  private static List<PropertySource<?>> load() {
    try {
      return new YamlPropertySourceLoader()
          .load("packaged-application-yml", new ClassPathResource("application.yml"));
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }
}
