package com.hookrelay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.hookrelay.endpoint.application.SigningSecretReencryptionRunner;
import com.hookrelay.endpoint.application.SigningSecretReencryptionService;
import com.hookrelay.endpoint.application.SigningSecretVerificationRunner;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

/**
 * Binding of {@code hookrelay.signing.*} through Spring Boot's real configuration-properties binder
 * (audit M-21): the retired-key map in the two documented injection forms (YAML map and {@code
 * SPRING_APPLICATION_JSON}), blank placeholders, the duplicate-version guard, and the opt-in
 * re-encryption runner. The contexts hold only the signing beans; no database.
 *
 * <p>Every key below is a synthetic test value; it protects nothing.
 */
class SigningPropertiesBindingTest {

  private static final String CURRENT_KEY = syntheticKey(0x21);
  private static final String RETIRED_KEY = syntheticKey(0x41);
  private static final String FIXTURE_PLAINTEXT = "whsec_keyring_binding_fixture";
  private static final SecretBinding BINDING =
      new SecretBinding(
          UUID.fromString("5a5a5a5a-0000-4000-8000-000000000001"),
          UUID.fromString("5a5a5a5a-1111-4111-8111-000000000002"));

  private final ApplicationContextRunner signingContext =
      new ApplicationContextRunner().withUserConfiguration(AesGcmSigningSecretService.class);

  private final ApplicationContextRunner runnerContext =
      new ApplicationContextRunner()
          .withUserConfiguration(
              SigningSecretReencryptionRunner.class, SigningSecretVerificationRunner.class)
          .withBean(
              SigningSecretReencryptionService.class,
              () -> mock(SigningSecretReencryptionService.class));

  // ==================== KEYRING BINDING TESTS ====================

  @Test
  void givenDecryptionKeysMapProperty_whenBound_thenKeyringContainsVersion() {
    // Given: the documented YAML map form
    EncryptedSecret underRetiredKey = retiredKeyCiphertext();
    String yaml =
        """
        hookrelay:
          signing:
            encryption-key: "%s"
            key-version: v2
            decryption-keys:
              v1: "%s"
        """
            .formatted(CURRENT_KEY, RETIRED_KEY);

    // When
    signingContext
        .withInitializer(yamlSource(yaml))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(SigningProperties.class).decryptionKeys())
              .containsOnlyKeys("v1");
          SigningSecretService service = context.getBean(SigningSecretService.class);
          assertThat(service.currentKeyVersion()).isEqualTo("v2");
          assertThat(service.decrypt(underRetiredKey, BINDING)).isEqualTo(FIXTURE_PLAINTEXT);
          assertThat(service.encrypt(FIXTURE_PLAINTEXT, BINDING).keyVersion()).isEqualTo("v2");
        });
  }

  /**
   * The container form: the whole keyring in {@code SPRING_APPLICATION_JSON}. Boot's {@code
   * SpringApplicationJsonEnvironmentPostProcessor} reads it from any property source under {@code
   * spring.application.json} or {@code SPRING_APPLICATION_JSON}, so a real {@link
   * SpringApplication} start proves the form without changing this JVM's environment.
   */
  @Test
  void givenSpringApplicationJsonKeyring_whenApplicationStarts_thenKeyringContainsVersion() {
    // Given
    EncryptedSecret underRetiredKey = retiredKeyCiphertext();
    String json =
        """
        {"hookrelay":{"signing":{"encryption-key":"%s","key-version":"v2",\
        "decryption-keys":{"v1":"%s"}}}}\
        """
            .formatted(CURRENT_KEY, RETIRED_KEY);

    // When
    try (ConfigurableApplicationContext context =
        new SpringApplicationBuilder(AesGcmSigningSecretService.class)
            .web(WebApplicationType.NONE)
            .bannerMode(Banner.Mode.OFF)
            .logStartupInfo(false)
            .registerShutdownHook(false)
            .properties(Map.of("spring.application.json", json))
            .run()) {

      // Then
      assertThat(context.getBean(SigningProperties.class).decryptionKeys()).containsOnlyKeys("v1");
      SigningSecretService service = context.getBean(SigningSecretService.class);
      assertThat(service.currentKeyVersion()).isEqualTo("v2");
      assertThat(service.decrypt(underRetiredKey, BINDING)).isEqualTo(FIXTURE_PLAINTEXT);
    }
  }

  /**
   * An operator template may reference a retired-key variable that is not set. Before remediation
   * step R2.3 the empty value failed startup ("must decode to exactly 32 bytes").
   */
  @Test
  void givenBlankDecryptionKeyPlaceholder_whenBound_thenIgnored() {
    // Given
    String yaml =
        """
        hookrelay:
          signing:
            encryption-key: "%s"
            key-version: v2
            decryption-keys:
              v1: ${HOOKRELAY_TEST_UNSET_DECRYPTION_KEY_V1:}
              v0: "  "
        """
            .formatted(CURRENT_KEY);

    // When
    signingContext
        .withInitializer(yamlSource(yaml))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(SigningProperties.class).decryptionKeys()).isEmpty();
          SigningSecretService service = context.getBean(SigningSecretService.class);
          assertThat(service.isConfigured()).isTrue();
          assertThatThrownBy(() -> service.decrypt(retiredKeyCiphertext(), BINDING))
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("Unsupported key version: v1");
        });
  }

  @Test
  void givenDuplicateOfCurrentVersion_whenServiceInitialised_thenFailsFast() {
    // Given: the current version also listed as a retired key
    String yaml =
        """
        hookrelay:
          signing:
            encryption-key: "%s"
            key-version: v1
            decryption-keys:
              v1: "%s"
        """
            .formatted(CURRENT_KEY, RETIRED_KEY);

    // When
    signingContext
        .withInitializer(yamlSource(yaml))
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(context)
              .getFailure()
              .hasRootCauseInstanceOf(IllegalStateException.class)
              .hasRootCauseMessage("Invalid or duplicate signing key version");
          assertThat(messageChain(context.getStartupFailure()))
              .doesNotContain(CURRENT_KEY)
              .doesNotContain(RETIRED_KEY);
        });
  }

  // ==================== RE-ENCRYPTION RUNNER TESTS ====================

  @ParameterizedTest(name = "reencrypt-on-startup={0} -> runner present: {1}")
  @CsvSource({"<absent>, false", "false, false", "true, true"})
  void givenReencryptOnStartupProperty_whenBound_thenRunnerBeanPresentOnlyWhenTrue(
      String value, boolean expectedPresent) {
    // Given
    ApplicationContextRunner context =
        "<absent>".equals(value)
            ? runnerContext
            : runnerContext.withPropertyValues("hookrelay.signing.reencrypt-on-startup=" + value);

    // When
    context.run(started -> {
      // Then
      assertThat(started).hasNotFailed();
      if (expectedPresent) {
        assertThat(started).hasSingleBean(SigningSecretReencryptionRunner.class);
      } else {
        assertThat(started).doesNotHaveBean(SigningSecretReencryptionRunner.class);
      }
    });
  }

  /**
   * The packaged {@code application.yml} defaults the switch to {@code false} through {@code
   * ${SIGNING_REENCRYPT_ON_STARTUP:false}}. Resolved against that file alone (no environment
   * variables), the runner is absent.
   */
  @Test
  void givenPackagedApplicationYaml_whenSwitchVariableUnset_thenRunnerAbsent() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    MutablePropertySources sources = new MutablePropertySources();
    packaged.forEach(sources::addLast);
    String resolved =
        new PropertySourcesPropertyResolver(sources)
            .getProperty("hookrelay.signing.reencrypt-on-startup");

    // When
    runnerContext
        .withPropertyValues("hookrelay.signing.reencrypt-on-startup=" + resolved)
        .run(context -> {
          // Then
          assertThat(resolved).isEqualTo("false");
          assertThat(context).doesNotHaveBean(SigningSecretReencryptionRunner.class);
        });
  }

  // ==================== VERIFICATION RUNNER TESTS ====================

  @ParameterizedTest(name = "verify-on-startup={0} -> runner present: {1}")
  @CsvSource({"<absent>, false", "false, false", "true, true"})
  void givenVerifyOnStartupProperty_whenBound_thenRunnerBeanPresentOnlyWhenTrue(
      String value, boolean expectedPresent) {
    // Given
    ApplicationContextRunner context =
        "<absent>".equals(value)
            ? runnerContext
            : runnerContext.withPropertyValues("hookrelay.signing.verify-on-startup=" + value);

    // When
    context.run(started -> {
      // Then
      assertThat(started).hasNotFailed();
      if (expectedPresent) {
        assertThat(started).hasSingleBean(SigningSecretVerificationRunner.class);
      } else {
        assertThat(started).doesNotHaveBean(SigningSecretVerificationRunner.class);
      }
    });
  }

  @Test
  void givenPackagedApplicationYaml_whenVerifyVariableUnset_thenVerificationRunnerAbsent() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    MutablePropertySources sources = new MutablePropertySources();
    packaged.forEach(sources::addLast);
    String resolved =
        new PropertySourcesPropertyResolver(sources)
            .getProperty("hookrelay.signing.verify-on-startup");

    // When
    runnerContext
        .withPropertyValues("hookrelay.signing.verify-on-startup=" + resolved)
        .run(context -> {
          // Then
          assertThat(resolved).isEqualTo("false");
          assertThat(context).doesNotHaveBean(SigningSecretVerificationRunner.class);
        });
  }

  @Test
  void givenBothRunnersEnabled_whenOrdered_thenVerificationRunsAfterReencryption() {
    // Given
    ApplicationContextRunner context =
        runnerContext.withPropertyValues(
            "hookrelay.signing.reencrypt-on-startup=true",
            "hookrelay.signing.verify-on-startup=true");

    // When
    context.run(started -> {
      // Then
      assertThat(started).hasNotFailed();
      List<ApplicationRunner> runners =
          new ArrayList<>(started.getBeansOfType(ApplicationRunner.class).values());
      AnnotationAwareOrderComparator.sort(runners);
      assertThat(runners)
          .extracting(Object::getClass)
          .containsExactly(
              SigningSecretReencryptionRunner.class, SigningSecretVerificationRunner.class);
    });
  }

  // ==================== HELPERS ====================

  private static EncryptedSecret retiredKeyCiphertext() {
    AesGcmSigningSecretService retired = new AesGcmSigningSecretService(RETIRED_KEY, "v1");
    retired.afterPropertiesSet();
    return retired.encrypt(FIXTURE_PLAINTEXT, BINDING);
  }

  private static ApplicationContextInitializer<ConfigurableApplicationContext> yamlSource(
      String yaml) {
    List<PropertySource<?>> sources =
        load(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8), "signing test yaml"));
    return context -> sources.forEach(context.getEnvironment().getPropertySources()::addFirst);
  }

  private static List<PropertySource<?>> load(Resource resource) {
    try {
      return new YamlPropertySourceLoader().load("signing-test", resource);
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

  private static String syntheticKey(int firstByte) {
    byte[] key = new byte[32];
    for (int i = 0; i < key.length; i++) {
      key[i] = (byte) (firstByte + i);
    }
    return Base64.getEncoder().encodeToString(key);
  }
}
