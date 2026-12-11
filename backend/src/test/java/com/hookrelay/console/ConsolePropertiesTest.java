package com.hookrelay.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Binding of {@code hookrelay.console.*} through Spring Boot's configuration-properties binder
 * (step A.2 of {@code docs/AUTH_PLAN.md}, Section 8): an invalid value or an unknown key aborts
 * context start-up with a message naming the property, never its value; the packaged {@code
 * application.yml} binds to the record defaults with the console disabled. The context holds only
 * the binding; no database, no security chain.
 */
class ConsolePropertiesTest {

  private static final String PREFIX = "hookrelay.console.";
  private static final String ISSUER = "https://auth.example.com/realms/hookrelay";
  private static final String JWKS_URI =
      "http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs";

  private final ApplicationContextRunner consoleContext =
      new ApplicationContextRunner().withUserConfiguration(BindingConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ConsoleProperties.class)
  static class BindingConfiguration {}

  // ==================== REQUIRED SETTINGS TESTS ====================

  @Test
  void givenEnabledWithoutIssuer_whenBound_thenStartupFails() {
    // When
    consoleContext
        .withPropertyValues(PREFIX + "enabled=true", PREFIX + "oidc.jwks-uri=" + JWKS_URI)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.console.oidc.issuer and hookrelay.console.oidc.jwks-uri must be set"
                      + " when hookrelay.console.enabled");
        });
  }

  @Test
  void givenEnabledWithoutJwksUri_whenBound_thenStartupFails() {
    // When
    consoleContext
        .withPropertyValues(PREFIX + "enabled=true", PREFIX + "oidc.issuer=" + ISSUER)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains("hookrelay.console.oidc.jwks-uri must be set");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void givenDisabled_whenBoundWithoutIssuer_thenAccepted(String blank) {
    // When: the documented empty defaults
    consoleContext
        .withPropertyValues(
            PREFIX + "enabled=false", PREFIX + "oidc.issuer=" + blank, PREFIX + "oidc.jwks-uri=")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          ConsoleProperties properties = context.getBean(ConsoleProperties.class);
          assertThat(properties.enabled()).isFalse();
          assertThat(properties.oidc().issuer()).isNull();
          assertThat(properties.oidc().jwksLocation()).isNull();
          assertThat(properties.oidc().userinfoLocation()).isNull();
        });
  }

  @Test
  void givenEnabledWithIssuerAndJwksUri_whenBound_thenDefaultsAndUserinfoSibling() {
    // When
    consoleContext
        .withPropertyValues(
            PREFIX + "enabled=true",
            PREFIX + "oidc.issuer=" + ISSUER,
            PREFIX + "oidc.jwks-uri=" + JWKS_URI)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          ConsoleProperties.Oidc oidc = context.getBean(ConsoleProperties.class).oidc();
          assertThat(oidc.issuer()).isEqualTo(ISSUER);
          assertThat(oidc.audience()).isEqualTo("hookrelay-api");
          assertThat(oidc.authorizedParty()).isEqualTo("hookrelay-dashboard");
          assertThat(oidc.clockSkew()).isEqualTo(Duration.ofSeconds(30));
          assertThat(oidc.jwksConnectTimeout()).isEqualTo(Duration.ofSeconds(2));
          assertThat(oidc.jwksReadTimeout()).isEqualTo(Duration.ofSeconds(2));
          assertThat(oidc.jwksCacheTtl()).isEqualTo(Duration.ofMinutes(5));
          assertThat(oidc.jwksMinRefetchInterval()).isEqualTo(Duration.ofSeconds(30));
          assertThat(oidc.jwksOutageTolerance()).isEqualTo(Duration.ofHours(1));
          assertThat(oidc.jwksUnknownKidWait()).isEqualTo(Duration.ofMillis(100));
          assertThat(oidc.userinfoLocation())
              .isEqualTo(
                  URI.create(
                      "http://keycloak:8080/realms/hookrelay/protocol/openid-connect/userinfo"));
        });
  }

  // ==================== RANGE TESTS ====================

  @Test
  void givenClockSkewAbove120Seconds_whenBound_thenStartupFails() {
    // When
    enabledWith("oidc.clock-skew=121s")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains("hookrelay.console.oidc.clock-skew must be between 0s and 2m");
        });
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "oidc.clock-skew=-1s                 | clock-skew must be between 0s and 2m",
        "oidc.jwks-connect-timeout=99ms      | jwks-connect-timeout must be between 100ms and 10s",
        "oidc.jwks-connect-timeout=11s       | jwks-connect-timeout must be between 100ms and 10s",
        "oidc.jwks-read-timeout=0s           | jwks-read-timeout must be between 100ms and 10s",
        "oidc.jwks-cache-ttl=2h              | jwks-cache-ttl must be between 1s and 1h",
        "oidc.jwks-min-refetch-interval=499ms | jwks-min-refetch-interval must be between 500ms and 5m",
        "oidc.jwks-outage-tolerance=7h       | jwks-outage-tolerance must be between 1m and 6h",
        "oidc.jwks-unknown-kid-wait=-1ms     | jwks-unknown-kid-wait must be between 0s and 1s",
        "oidc.jwks-unknown-kid-wait=1001ms   | jwks-unknown-kid-wait must be between 0s and 1s",
        "oidc.audience=                      | audience and hookrelay.console.oidc.authorized-party",
        "oidc.authorized-party=              | audience and hookrelay.console.oidc.authorized-party",
        "oidc.issuer=ftp://auth.example.com  | issuer must be an absolute http:// or https:// URI",
        "oidc.issuer=https:///realms/x       | issuer must be an absolute http:// or https:// URI",
        "oidc.jwks-uri=file:/etc/passwd      | jwks-uri must be an absolute http:// or https:// URI",
        "oidc.jwks-uri=keycloak:8080/certs   | jwks-uri must be an absolute http:// or https:// URI",
        "oidc.jwks-ttl=5m                    | hookrelay.console",
        "oidc-issuer=x                       | hookrelay.console"
      })
  void givenInvalidConsoleProperty_whenBound_thenStartupFailsNamingTheProperty(
      String property, String message) {
    // When
    enabledWith(property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains(message);
        });
  }

  @ParameterizedTest
  @CsvSource({"30s, 30s", "1m, 1m", "1m, 2m"})
  void givenRefetchIntervalNotBelowCacheTtl_whenBound_thenStartupFails(
      String cacheTtl, String refetchInterval) {
    // When: Nimbus JWKSourceBuilder.build() would refuse the pair
    enabledWith(
            "oidc.jwks-cache-ttl=" + cacheTtl, "oidc.jwks-min-refetch-interval=" + refetchInterval)
        .run(context -> {
          // Then: refused at start-up with the property names, not by the first token
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.console.oidc.jwks-min-refetch-interval must be less than"
                      + " hookrelay.console.oidc.jwks-cache-ttl");
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"0s", "0", "59s"})
  void givenZeroOutageTolerance_whenBound_thenStartupFails(String tolerance) {
    // When: outage tolerance is always on, at least one minute
    enabledWith("oidc.jwks-outage-tolerance=" + tolerance)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains("hookrelay.console.oidc.jwks-outage-tolerance must be between 1m and 6h");
        });
  }

  @Test
  void givenTightestValidJwksTimings_whenBound_thenAccepted() {
    // When: the shortest values the binding accepts (the test profile of the outage test)
    enabledWith(
            "oidc.jwks-cache-ttl=2s",
            "oidc.jwks-min-refetch-interval=1s",
            "oidc.jwks-outage-tolerance=1m",
            "oidc.clock-skew=0s",
            "oidc.jwks-connect-timeout=100ms",
            "oidc.jwks-read-timeout=10s",
            "oidc.jwks-unknown-kid-wait=0ms")
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(ConsoleProperties.class).oidc().jwksCacheTtl())
              .isEqualTo(Duration.ofSeconds(2));
          assertThat(context.getBean(ConsoleProperties.class).oidc().jwksUnknownKidWait()).isZero();
        });
  }

  // ==================== ORGANIZATION AND MEMBERSHIP LIMITS (STEP A.3) ====================

  @Test
  void givenNoLimitSettings_whenBound_thenApprovedDefaults() {
    // When
    consoleContext.run(context -> {
      // Then: 5 owned organizations and 100 memberships per user (approved 2026-12-05)
      assertThat(context).hasNotFailed();
      ConsoleProperties properties = context.getBean(ConsoleProperties.class);
      assertThat(properties.organizations().maxOwnedPerUser()).isEqualTo(5);
      assertThat(properties.memberships().maxPerUser()).isEqualTo(100);
    });
  }

  @ParameterizedTest
  @CsvSource({
    "organizations.max-owned-per-user=0, hookrelay.console.organizations.max-owned-per-user must"
        + " be from 1 to 100",
    "organizations.max-owned-per-user=101, hookrelay.console.organizations.max-owned-per-user must"
        + " be from 1 to 100",
    "memberships.max-per-user=0, hookrelay.console.memberships.max-per-user must be from 1 to 100",
    "memberships.max-per-user=101, hookrelay.console.memberships.max-per-user must be from 1 to"
        + " 100"
  })
  void givenLimitOutOfRange_whenBound_thenStartupFailsNamingTheProperty(
      String property, String message) {
    // When
    consoleContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains(message);
        });
  }

  @ParameterizedTest
  @CsvSource({"1, 1", "100, 100"})
  void givenLimitsAtTheirBounds_whenBound_thenAccepted(int owned, int memberships) {
    // When
    consoleContext
        .withPropertyValues(
            PREFIX + "organizations.max-owned-per-user=" + owned,
            PREFIX + "memberships.max-per-user=" + memberships)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          ConsoleProperties properties = context.getBean(ConsoleProperties.class);
          assertThat(properties.organizations().maxOwnedPerUser()).isEqualTo(owned);
          assertThat(properties.memberships().maxPerUser()).isEqualTo(memberships);
        });
  }

  // ==================== PROJECT AND API-KEY LIMITS (STEP A.5) ====================

  @Test
  void givenNoProjectOrApiKeySettings_whenBound_thenApprovedDefaults() {
    // When
    consoleContext.run(context -> {
      // Then: 20 projects per organization and 20 active keys per project (approved 2026-12-05)
      assertThat(context).hasNotFailed();
      ConsoleProperties properties = context.getBean(ConsoleProperties.class);
      assertThat(properties.projects().maxPerOrganization()).isEqualTo(20);
      assertThat(properties.apiKeys().maxActivePerProject()).isEqualTo(20);
    });
  }

  @ParameterizedTest
  @CsvSource({
    "projects.max-per-organization=0, hookrelay.console.projects.max-per-organization must be"
        + " from 1 to 1000",
    "projects.max-per-organization=1001, hookrelay.console.projects.max-per-organization must be"
        + " from 1 to 1000",
    "api-keys.max-active-per-project=0, hookrelay.console.api-keys.max-active-per-project must be"
        + " from 1 to 1000",
    "api-keys.max-active-per-project=1001, hookrelay.console.api-keys.max-active-per-project must"
        + " be from 1 to 1000"
  })
  void givenProjectOrApiKeyLimitOutOfRange_whenBound_thenStartupFailsNamingTheProperty(
      String property, String message) {
    // When
    consoleContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains(message);
        });
  }

  @ParameterizedTest
  @CsvSource({"1, 1", "1000, 1000"})
  void givenProjectAndApiKeyLimitsAtTheirBounds_whenBound_thenAccepted(int projects, int keys) {
    // When
    consoleContext
        .withPropertyValues(
            PREFIX + "projects.max-per-organization=" + projects,
            PREFIX + "api-keys.max-active-per-project=" + keys)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          ConsoleProperties properties = context.getBean(ConsoleProperties.class);
          assertThat(properties.projects().maxPerOrganization()).isEqualTo(projects);
          assertThat(properties.apiKeys().maxActivePerProject()).isEqualTo(keys);
        });
  }

  // ==================== INVITATIONS AND DASHBOARD URL (STEP A.4) ====================

  @Test
  void givenNoInvitationSettings_whenBound_thenApprovedDefaultsAndLocalDashboard() {
    // When
    consoleContext.run(context -> {
      // Then: 7 days, 50 pending invitations (approved 2026-12-05), the local dashboard port
      assertThat(context).hasNotFailed();
      ConsoleProperties properties = context.getBean(ConsoleProperties.class);
      assertThat(properties.invitations().ttl()).isEqualTo(Duration.ofDays(7));
      assertThat(properties.invitations().maxPendingPerOrganization()).isEqualTo(50);
      assertThat(properties.dashboardBaseUrl()).isEqualTo("http://localhost:3001");
    });
  }

  @ParameterizedTest
  @CsvSource({
    "invitations.ttl=59m, hookrelay.console.invitations.ttl must be between 1h and 30d",
    "invitations.ttl=31d, hookrelay.console.invitations.ttl must be between 1h and 30d",
    "invitations.max-pending-per-organization=0, hookrelay.console.invitations"
        + ".max-pending-per-organization must be from 1 to 1000",
    "invitations.max-pending-per-organization=1001, hookrelay.console.invitations"
        + ".max-pending-per-organization must be from 1 to 1000"
  })
  void givenInvitationSettingOutOfRange_whenBound_thenStartupFailsNamingTheProperty(
      String property, String message) {
    // When
    consoleContext
        .withPropertyValues(PREFIX + property)
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains(message);
        });
  }

  @ParameterizedTest
  @CsvSource({"1h, PT1H, 1", "30d, P30D, 1000"})
  void givenInvitationSettingsAtTheirBounds_whenBound_thenAccepted(
      String ttl, Duration expected, int pending) {
    // When
    consoleContext
        .withPropertyValues(
            PREFIX + "invitations.ttl=" + ttl,
            PREFIX + "invitations.max-pending-per-organization=" + pending)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          ConsoleProperties properties = context.getBean(ConsoleProperties.class);
          assertThat(properties.invitations().ttl()).isEqualTo(expected);
          assertThat(properties.invitations().maxPendingPerOrganization()).isEqualTo(pending);
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ftp://app.example.com",
        "app.example.com",
        "https://",
        "https://user:secret-value@app.example.com",
        "https://app.example.com/?secret-value",
        "https://app.example.com/#secret-value",
        "https://app example.com"
      })
  void givenInvalidDashboardBaseUrl_whenBound_thenStartupFailsWithoutEchoingTheValue(String value) {
    // When
    consoleContext
        .withPropertyValues(PREFIX + "dashboard-base-url=" + value)
        .run(context -> {
          // Then: the rule names the property, never the value
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.console.dashboard-base-url must be an absolute http:// or https:// URI"
                      + " without user information, query or fragment");
          assertThat(ruleMessage(context.getStartupFailure())).doesNotContain("secret-value");
        });
  }

  @ParameterizedTest
  @CsvSource({
    "https://app.example.com/, https://app.example.com",
    "https://app.example.com/dashboard//, https://app.example.com/dashboard",
    "http://localhost:3001, http://localhost:3001"
  })
  void givenDashboardBaseUrl_whenBound_thenStoredWithoutTrailingSlash(
      String value, String expected) {
    // When
    consoleContext
        .withPropertyValues(PREFIX + "dashboard-base-url=" + value)
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(ConsoleProperties.class).dashboardBaseUrl())
              .isEqualTo(expected);
        });
  }

  // ==================== PACKAGED CONFIGURATION TESTS ====================

  @Test
  void givenPackagedApplicationYml_whenBound_thenConsoleDisabledWithTheRecordDefaults() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    for (String key :
        List.of(
            "enabled",
            "oidc.issuer",
            "oidc.jwks-uri",
            "oidc.audience",
            "oidc.authorized-party",
            "oidc.clock-skew",
            "oidc.jwks-connect-timeout",
            "oidc.jwks-read-timeout",
            "oidc.jwks-cache-ttl",
            "oidc.jwks-min-refetch-interval",
            "oidc.jwks-outage-tolerance",
            "oidc.jwks-unknown-kid-wait",
            "organizations.max-owned-per-user",
            "memberships.max-per-user",
            "invitations.ttl",
            "invitations.max-pending-per-organization",
            "dashboard-base-url",
            "projects.max-per-organization",
            "api-keys.max-active-per-project",
            "keycloak-admin.base-url",
            "keycloak-admin.realm",
            "keycloak-admin.client-id",
            "offboarding.retry-interval",
            "rate-limit.requests",
            "rate-limit.window-seconds",
            "rate-limit.actions.organization-create.limit",
            "rate-limit.actions.organization-create.window",
            "rate-limit.actions.invitation-create.limit",
            "rate-limit.actions.invitation-accept.limit",
            "rate-limit.actions.api-key-create.limit",
            "rate-limit.actions.endpoint-secret-rotate.limit",
            "rate-limit.actions.account-delete.limit",
            "rate-limit.actions.organization-deactivate.limit",
            "rate-limit.actions.checkout-start.window")) {
      assertThat(packaged)
          .as("application.yml declares %s%s", PREFIX, key)
          .anySatisfy(source -> assertThat(source.containsProperty(PREFIX + key)).isTrue());
    }

    // When
    consoleContext
        .withInitializer(
            context -> packaged.forEach(context.getEnvironment().getPropertySources()::addFirst))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(ConsoleProperties.class))
              .isEqualTo(
                  new ConsoleProperties(
                      false,
                      ConsoleProperties.Oidc.defaults(),
                      ConsoleProperties.Organizations.defaults(),
                      ConsoleProperties.Memberships.defaults(),
                      ConsoleProperties.Invitations.defaults(),
                      ConsoleProperties.DEFAULT_DASHBOARD_BASE_URL,
                      ConsoleProperties.Projects.defaults(),
                      ConsoleProperties.ApiKeys.defaults(),
                      ConsoleProperties.KeycloakAdmin.defaults(),
                      ConsoleProperties.Offboarding.defaults(),
                      ConsoleRateLimitProperties.defaults()));
        });
  }

  // ==================== HELPERS ====================

  private ApplicationContextRunner enabledWith(String... properties) {
    List<String> values = new ArrayList<>();
    values.add(PREFIX + "enabled=true");
    values.add(PREFIX + "oidc.issuer=" + ISSUER);
    values.add(PREFIX + "oidc.jwks-uri=" + JWKS_URI);
    for (String property : properties) {
      values.add(PREFIX + property);
    }
    return consoleContext.withPropertyValues(values.toArray(String[]::new));
  }

  private static List<PropertySource<?>> load(ClassPathResource resource) {
    try {
      return new YamlPropertySourceLoader().load("packaged-application-yml", resource);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  /** The message of the binding rule's own {@link IllegalArgumentException} in the chain. */
  private static String ruleMessage(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof IllegalArgumentException) {
        return cause.getMessage();
      }
    }
    throw new AssertionError("No IllegalArgumentException in " + messageChain(failure));
  }

  private static String messageChain(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.add(String.valueOf(cause.getMessage()));
    }
    return String.join(" | ", messages);
  }
}
