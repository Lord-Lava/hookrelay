package com.hookrelay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.Mockito.mock;

import com.hookrelay.endpoint.application.SigningSecretReencryptionRunner;
import com.hookrelay.endpoint.application.SigningSecretReencryptionService;
import com.hookrelay.endpoint.application.SigningSecretVerificationRunner;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

/**
 * Binding of {@code hookrelay.signing.*} through Spring Boot's real configuration-properties binder
 * (audit M-21): the retired-key map as a YAML map and in {@code SPRING_APPLICATION_JSON}, blank
 * placeholders, the duplicate-version guard and the opt-in runners (remediation steps R2.3, R2.3b);
 * and the deployment sources of remediation step R8.4: configuration-tree secret files (flat names
 * and the keyring directory of deploy/compose.prod.yml), the relaxed environment-variable spelling,
 * its version-name limit, and the precedence between files, variables and {@code application.yml}.
 * The contexts hold only the signing beans; no database.
 *
 * <p>Every key below is a synthetic test value; it protects nothing.
 */
class SigningPropertiesBindingTest {

  private static final String CURRENT_KEY = syntheticKey(0x21);
  private static final String RETIRED_KEY = syntheticKey(0x41);
  private static final String OTHER_KEY = syntheticKey(0x61);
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

  // ==================== CONFIGURATION SOURCE TESTS ====================
  //
  // Remediation step R8.4 (audit M-21): the keyring through the sources a deployment uses, in a
  // real SpringApplication start that loads the packaged application.yml. The operating-system
  // environment of the JVM is replaced by the map each test supplies, so a variable set on the
  // machine running the tests can neither help nor break a case. docs/secrets.md documents the
  // file names, the variable spelling and the precedence these tests establish.

  @Test
  void givenConfigTreeSecretFiles_whenEnvironmentLoads_thenSigningPropertiesBound(
      @TempDir Path secrets) {
    // Given: one file per property, named exactly as the property
    write(secrets.resolve("hookrelay.signing.encryption-key"), CURRENT_KEY);
    write(secrets.resolve("hookrelay.signing.key-version"), "v2");
    write(secrets.resolve("hookrelay.signing.decryption-keys.v1"), RETIRED_KEY);

    // When
    try (ConfigurableApplicationContext context =
        start(SigningPropertiesOnly.class, Map.of(), configTreeImport(secrets))) {

      // Then
      SigningProperties properties = context.getBean(SigningProperties.class);
      assertThat(properties.encryptionKey()).isEqualTo(CURRENT_KEY);
      assertThat(properties.keyVersion()).isEqualTo("v2");
      assertThat(properties.decryptionKeys()).containsExactly(entry("v1", RETIRED_KEY));
    }
  }

  /**
   * The form of deploy/compose.prod.yml: the retired keys are the files of one directory named
   * after the map ({@code hookrelay.signing.decryption-keys/<version>}), mounted as a single
   * Compose secret, so a new version needs no change to the Compose file. Configuration-tree names
   * keep the file name as written, underscore included, and one trailing newline (as {@code openssl
   * rand -base64 32 > file} writes it) is removed. The version label comes from {@code
   * SIGNING_KEY_VERSION}, the {@code application.yml} placeholder variable the Compose file sets.
   */
  @ParameterizedTest(name = "import declared as {0}")
  @EnumSource(ConfigTreeImport.class)
  void givenConfigTreeKeyringDirectory_whenServiceStarts_thenEveryFileIsARetiredVersion(
      ConfigTreeImport style, @TempDir Path temp) throws IOException {
    // Given
    EncryptedSecret underRetiredKey = retiredKeyCiphertext();
    Path secrets = Files.createDirectory(temp.resolve("secrets"));
    write(secrets.resolve("hookrelay.signing.encryption-key"), CURRENT_KEY + "\n");
    Path keyring = Files.createDirectory(secrets.resolve("hookrelay.signing.decryption-keys"));
    write(keyring.resolve("v1"), RETIRED_KEY + "\n");
    write(keyring.resolve("v0_legacy"), OTHER_KEY);

    // When
    try (ConfigurableApplicationContext context =
        start(
            AesGcmSigningSecretService.class,
            Map.of("SIGNING_KEY_VERSION", "v2"),
            style.properties(secrets, temp))) {

      // Then
      assertThat(context.getBean(SigningProperties.class).decryptionKeys())
          .containsOnly(entry("v1", RETIRED_KEY), entry("v0_legacy", OTHER_KEY));
      SigningSecretService service = context.getBean(SigningSecretService.class);
      assertThat(service.currentKeyVersion()).isEqualTo("v2");
      assertThat(service.decrypt(underRetiredKey, BINDING)).isEqualTo(FIXTURE_PLAINTEXT);
    }
  }

  /**
   * A key-ring file name keeps its case, digits, dashes and underscores, but a leading dash is
   * dropped: the file {@code -v1} binds as version {@code v1}, so its rows would no longer decrypt
   * after a rotation, or the label would collide with the active one. deploy/bin/render-secrets.sh
   * and deploy/bin/deploy.sh therefore require a letter or digit first (docs/secrets.md).
   */
  @ParameterizedTest(name = "file {0} -> version {1}")
  @CsvSource({
    "v1, v1",
    "V2, V2",
    "Prod-2026, Prod-2026",
    "v0_legacy, v0_legacy",
    "1, 1",
    "-lead, lead",
    "_lead, _lead"
  })
  void givenKeyringFileName_whenBoundFromConfigTree_thenOnlyALeadingDashIsDropped(
      String fileName, String boundVersion, @TempDir Path secrets) throws IOException {
    // Given
    Path keyring = Files.createDirectory(secrets.resolve("hookrelay.signing.decryption-keys"));
    write(keyring.resolve(fileName), RETIRED_KEY);

    // When
    try (ConfigurableApplicationContext context =
        start(SigningPropertiesOnly.class, Map.of(), configTreeImport(secrets))) {

      // Then
      assertThat(context.getBean(SigningProperties.class).decryptionKeys())
          .containsExactly(entry(boundVersion, RETIRED_KEY));
    }
  }

  @Test
  void givenEnvironmentVariableForDecryptionKey_whenEnvironmentLoads_thenKeyringContainsVersion() {
    // Given: the relaxed name of hookrelay.signing.decryption-keys.v1 (dots to underscores, the
    // dash removed, upper case) next to the placeholder variables of application.yml
    Map<String, Object> environment =
        Map.of(
            "SIGNING_ENCRYPTION_KEY", CURRENT_KEY,
            "SIGNING_KEY_VERSION", "v2",
            "HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1", RETIRED_KEY);

    // When
    try (ConfigurableApplicationContext context =
        start(AesGcmSigningSecretService.class, environment)) {

      // Then
      assertThat(context.getBean(SigningProperties.class).decryptionKeys())
          .containsExactly(entry("v1", RETIRED_KEY));
      SigningSecretService service = context.getBean(SigningSecretService.class);
      assertThat(service.currentKeyVersion()).isEqualTo("v2");
      assertThat(service.decrypt(retiredKeyCiphertext(), BINDING)).isEqualTo(FIXTURE_PLAINTEXT);
    }
  }

  /**
   * A variable name cannot carry the version as written: relaxed binding lower-cases the name and
   * reads every underscore as a level separator, so the map key is not the version the operator
   * meant. Environment variables can therefore only carry versions of lower-case letters and
   * digits; configuration-tree files have no such limit (the keyring-directory test above).
   */
  @ParameterizedTest(name = "{0} -> key {2}, not {1}")
  @CsvSource({
    "HOOKRELAY_SIGNING_DECRYPTIONKEYS_V0_LEGACY, v0_legacy, v0.legacy",
    "HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1_2026, v1_2026, v1.2026"
  })
  void
      givenUnderscoreVersionViaEnvironmentVariable_whenEnvironmentLoads_thenVersionNotBoundAsWritten(
          String variable, String versionAsWritten, String boundKey) {
    // Given
    Map<String, Object> environment = Map.of(variable, RETIRED_KEY);

    // When
    try (ConfigurableApplicationContext context = start(SigningPropertiesOnly.class, environment)) {

      // Then
      Map<String, String> keyring = context.getBean(SigningProperties.class).decryptionKeys();
      assertThat(keyring).doesNotContainKey(versionAsWritten).containsOnlyKeys(boundKey);
    }
  }

  /**
   * The key such a variable binds is not a valid version label, so the service refuses to start,
   * and the failure names neither key.
   */
  @Test
  void
      givenUnderscoreVersionViaEnvironmentVariable_whenServiceStarts_thenStartupFailsWithoutKeys() {
    // Given
    Map<String, Object> environment =
        Map.of(
            "SIGNING_ENCRYPTION_KEY", CURRENT_KEY,
            "HOOKRELAY_SIGNING_DECRYPTIONKEYS_V0_LEGACY", RETIRED_KEY);

    // When
    Throwable failure =
        catchThrowable(() -> start(AesGcmSigningSecretService.class, environment).close());

    // Then
    assertThat(failure)
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage("Invalid or duplicate signing key version");
    assertThat(messageChain(failure)).doesNotContain(CURRENT_KEY).doesNotContain(RETIRED_KEY);
  }

  /**
   * Both sources name the same property: the relaxed environment variable outranks the file. A
   * stray {@code HOOKRELAY_SIGNING_*} variable on a host would silently replace the rendered secret
   * file, which is why the beta Compose file sets none (scripts/verify-compose-prod.py, rule
   * secret-in-environment).
   */
  @ParameterizedTest(name = "import declared as {0}")
  @EnumSource(ConfigTreeImport.class)
  void givenConfigTreeAndEnvironmentBothPresent_whenEnvironmentLoads_thenEnvironmentVariableWins(
      ConfigTreeImport style, @TempDir Path temp) throws IOException {
    // Given
    Path secrets = Files.createDirectory(temp.resolve("secrets"));
    write(secrets.resolve("hookrelay.signing.encryption-key"), CURRENT_KEY);
    write(secrets.resolve("hookrelay.signing.decryption-keys.v1"), RETIRED_KEY);
    write(secrets.resolve("hookrelay.signing.decryption-keys.v0"), RETIRED_KEY);
    Map<String, Object> environment =
        Map.of(
            "HOOKRELAY_SIGNING_ENCRYPTIONKEY", OTHER_KEY,
            "HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1", OTHER_KEY);

    // When
    try (ConfigurableApplicationContext context =
        start(SigningPropertiesOnly.class, environment, style.properties(secrets, temp))) {

      // Then
      SigningProperties properties = context.getBean(SigningProperties.class);
      assertThat(properties.encryptionKey()).isEqualTo(OTHER_KEY);
      // v0 exists only as a file, so the tree is imported; for v1 the variable wins.
      assertThat(properties.decryptionKeys())
          .containsOnly(entry("v1", OTHER_KEY), entry("v0", RETIRED_KEY));
    }
  }

  /**
   * The placeholder variables of {@code application.yml} ({@code SIGNING_ENCRYPTION_KEY}, {@code
   * SIGNING_KEY_VERSION}) only fill that file's values, which an imported configuration tree
   * outranks. A {@code hookrelay.signing.key-version} file would therefore override the
   * deployment's {@code SIGNING_KEY_VERSION}: deploy/bin/render-secrets.sh never writes one.
   */
  @ParameterizedTest(name = "import declared as {0}")
  @EnumSource(ConfigTreeImport.class)
  void givenConfigTreeFileAndApplicationYamlPlaceholderVariable_whenEnvironmentLoads_thenFileWins(
      ConfigTreeImport style, @TempDir Path temp) throws IOException {
    // Given
    Path secrets = Files.createDirectory(temp.resolve("secrets"));
    write(secrets.resolve("hookrelay.signing.encryption-key"), CURRENT_KEY);
    write(secrets.resolve("hookrelay.signing.key-version"), "v3");
    Map<String, Object> environment =
        Map.of("SIGNING_ENCRYPTION_KEY", OTHER_KEY, "SIGNING_KEY_VERSION", "v2");

    // When
    try (ConfigurableApplicationContext context =
        start(SigningPropertiesOnly.class, environment, style.properties(secrets, temp))) {

      // Then
      SigningProperties properties = context.getBean(SigningProperties.class);
      assertThat(properties.encryptionKey()).isEqualTo(CURRENT_KEY);
      assertThat(properties.keyVersion()).isEqualTo("v3");
    }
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

  /** The binding source of the configuration-source tests: the properties record only. */
  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(SigningProperties.class)
  static class SigningPropertiesOnly {}

  /**
   * Starts a non-web application from {@code source} without component scanning. {@code
   * environmentVariables} replaces the operating-system environment (a {@link
   * SystemEnvironmentPropertySource} under the standard name, so relaxed binding applies exactly as
   * in a container); {@code defaultProperties} are Spring Boot's default properties.
   */
  private static ConfigurableApplicationContext start(
      Class<?> source, Map<String, Object> environmentVariables, String... defaultProperties) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environmentVariables));
    return new SpringApplicationBuilder(source)
        .environment(environment)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .logStartupInfo(false)
        .registerShutdownHook(false)
        .properties(defaultProperties)
        .run();
  }

  private static String configTreeImport(Path directory) {
    return "spring.config.import=configtree:" + directory.toAbsolutePath() + "/";
  }

  /** Where the configuration-tree import is declared; the precedence must not depend on it. */
  enum ConfigTreeImport {
    /** {@code spring.config.import} as a default property, the form of the step specification. */
    DEFAULT_PROPERTY {
      @Override
      String[] properties(Path secrets, Path workDirectory) {
        return new String[] {configTreeImport(secrets)};
      }
    },
    /**
     * In a profile-specific configuration document, as {@code application-prod.yml} declares {@code
     * optional:configtree:/run/secrets/}: the document sits in an additional location and its
     * profile is active.
     */
    PROFILE_DOCUMENT {
      @Override
      String[] properties(Path secrets, Path workDirectory) {
        Path config = workDirectory.resolve("config");
        try {
          Files.createDirectories(config);
        } catch (IOException exception) {
          throw new UncheckedIOException(exception);
        }
        write(
            config.resolve("application-secretfiles.yml"),
            "spring:\n  config:\n    import: optional:configtree:%s/\n"
                .formatted(secrets.toAbsolutePath()));
        return new String[] {
          "spring.config.additional-location=optional:file:" + config.toAbsolutePath() + "/",
          "spring.profiles.active=secretfiles"
        };
      }
    };

    abstract String[] properties(Path secrets, Path workDirectory);
  }

  private static void write(Path file, String content) {
    try {
      Files.writeString(file, content, StandardCharsets.US_ASCII);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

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
