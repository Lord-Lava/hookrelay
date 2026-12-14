package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.application.NotificationEmailProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The Resend API key reaches the application only as a file secret ({@code docs/EMAIL_PLAN.md}
 * Section 9.6): the prod profile's configuration tree turns {@code
 * /run/secrets/hookrelay.notification.email.resend.api-key} into the property, and no {@code
 * toString} of the settings carries it. A real {@code SpringApplication} start with the
 * operating-system environment replaced by an empty map, so a variable on the machine running the
 * tests cannot interfere. The key is synthetic.
 */
class ResendApiKeyBindingTest {

  private static final String SYNTHETIC_KEY = "re_synthetic_configtree_test_key_not_a_secret";

  @Test
  void givenConfigTreeKeyFile_whenEnvironmentLoads_thenKeyBoundAndRedacted(@TempDir Path secrets)
      throws IOException {
    // Given: the file Compose mounts, with the trailing newline an editor or echo leaves
    Files.writeString(
        secrets.resolve("hookrelay.notification.email.resend.api-key"),
        SYNTHETIC_KEY + "\n",
        StandardCharsets.US_ASCII);

    // When
    try (ConfigurableApplicationContext context =
        start("spring.config.import=configtree:" + secrets.toAbsolutePath() + "/")) {

      // Then
      NotificationEmailProperties properties = context.getBean(NotificationEmailProperties.class);
      assertThat(properties.resend().configured()).isTrue();
      assertThat(properties.resend().apiKey()).isEqualTo(SYNTHETIC_KEY);
      assertThat(properties.toString()).doesNotContain(SYNTHETIC_KEY);
      assertThat(properties.resend().toString())
          .contains("apiKey=<redacted>")
          .doesNotContain(SYNTHETIC_KEY);
    }
  }

  @Test
  void givenNoKeyFile_whenEnvironmentLoads_thenNotConfigured(@TempDir Path secrets) {
    // When: an empty secrets directory, as on a host with email disabled
    try (ConfigurableApplicationContext context =
        start("spring.config.import=configtree:" + secrets.toAbsolutePath() + "/")) {

      // Then
      NotificationEmailProperties properties = context.getBean(NotificationEmailProperties.class);
      assertThat(properties.resend().configured()).isFalse();
      assertThat(properties.resend().toString()).contains("apiKey=<unset>");
    }
  }

  // ==================== HELPERS ====================

  /** The binding source: the properties record only. */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(NotificationEmailProperties.class)
  static class EmailPropertiesOnly {}

  private static ConfigurableApplicationContext start(String... defaultProperties) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of()));
    return new SpringApplicationBuilder(EmailPropertiesOnly.class)
        .environment(environment)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .logStartupInfo(false)
        .registerShutdownHook(false)
        .properties(defaultProperties)
        .run();
  }
}
