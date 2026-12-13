package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.HashMap;
import java.util.Map;
import org.apache.commons.logging.Log;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * Pure unit tests for {@link ProductionConfigurationGuard} (remediation step R8.1): a {@link
 * StandardEnvironment} holding one {@link MapPropertySource} with a complete production
 * configuration, from which each test removes or changes the properties it is about.
 */
@ExtendWith(MockitoExtension.class)
class ProductionConfigurationGuardTest {

  private static final String FAKE_PASSWORD = "pw-should-not-appear";

  /** A synthetic Keycloak admin client secret (step A.7); it protects nothing. */
  private static final String ADMIN_SECRET = "synthetic-admin-client-secret-for-guard-tests";

  /** A synthetic Resend API key (docs/EMAIL_PLAN.md); it protects nothing. */
  private static final String RESEND_KEY = "re_synthetic_guard_test_key_not_a_secret";

  @Mock private Log log;

  private ProductionConfigurationGuard guard;
  private Map<String, Object> properties;

  @BeforeEach
  void setUp() {
    guard = new ProductionConfigurationGuard(destination -> log);
    properties = completeProductionConfiguration();
  }

  // ==================== SIGNING KEY AND PROFILE TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "${SIGNING_ENCRYPTION_KEY}"})
  void givenProdProfileWithBlankSigningKey_whenPostProcessEnvironment_thenFailsWithCfg02(
      String key) {
    // Given
    properties.put("hookrelay.signing.encryption-key", key);

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith(ProductionConfigurationGuard.FAILURE_PREFIX)
        .hasMessageContaining("CFG-02 hookrelay.signing.encryption-key must be set");
  }

  @Test
  void givenProdProfileWithoutSigningKey_whenPostProcessEnvironment_thenFailsWithCfg02Only() {
    // Given
    properties.remove("hookrelay.signing.encryption-key");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-02 hookrelay.signing.encryption-key must be set");
  }

  @Test
  void givenProdAndLocalProfiles_whenPostProcessEnvironment_thenFailsWithCfg01() {
    // Given: everything else is a complete production configuration

    // When / Then
    assertThatThrownBy(() -> run("prod", "local"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-01 spring.profiles.active must not include local together with prod");
  }

  // ==================== SINGLE RULE TESTS ====================

  @ParameterizedTest(name = "{0}={1} -> {2}")
  @CsvSource(
      delimiter = '|',
      nullValues = "<removed>",
      value = {
        "hookrelay.outbox.enabled                        | false         | CFG-03 hookrelay.outbox.enabled must be true",
        "hookrelay.outbox.scheduling-enabled             | false         | CFG-03 hookrelay.outbox.scheduling-enabled must be true",
        "spring.flyway.enabled                           | false         | CFG-04 spring.flyway.enabled must be true",
        "spring.flyway.clean-disabled                    | false         | CFG-04 spring.flyway.clean-disabled must be true",
        "management.server.port                          | <removed>     | CFG-05 management.server.port must be set to a port number",
        "management.server.port                          | -1            | CFG-05 management.server.port must be set to a port number",
        "management.server.port                          | 8080          | CFG-05 management.server.port must differ from server.port",
        "management.endpoints.web.exposure.include       | health,env    | CFG-05 management.endpoints.web.exposure.include must list only health, prometheus and info",
        "management.endpoints.web.exposure.include       | *             | CFG-05 management.endpoints.web.exposure.include must list only health, prometheus and info",
        "server.error.include-message                    | always        | CFG-06 server.error.include-message must be never",
        "server.error.include-binding-errors             | on_param      | CFG-06 server.error.include-binding-errors must be never",
        "server.error.include-stacktrace                 | always        | CFG-06 server.error.include-stacktrace must be unset or never",
        "logging.level.root                              | DEBUG         | CFG-07 logging.level.root must not be DEBUG or TRACE",
        "logging.level.org.springframework.jdbc.core     | TRACE         | CFG-07 logging.level.org.springframework.jdbc.core must not be DEBUG or TRACE",
        "logging.level.org.apache.hc                     | DEBUG         | CFG-07 logging.level.org.apache.hc must not be DEBUG or TRACE",
        "logging.level.org.apache.hc.client5.http.headers | debug        | CFG-07 logging.level.org.apache.hc.client5.http.headers must not be DEBUG or TRACE",
        "logging.level.org.apache.hc.client5.http.wire   | TRACE         | CFG-07 logging.level.org.apache.hc.client5.http.wire must not be DEBUG or TRACE",
        "logging.level.org.apache                        | DEBUG         | CFG-07 logging.level.org.apache must not be DEBUG or TRACE",
        "logging.level.org                               | trace         | CFG-07 logging.level.org must not be DEBUG or TRACE",
        "logging.level.org.springframework               | DEBUG         | CFG-07 logging.level.org.springframework must not be DEBUG or TRACE",
        "logging.level.org.springframework.jdbc          | TRACE         | CFG-07 logging.level.org.springframework.jdbc must not be DEBUG or TRACE",
        "spring.datasource.password                      | <removed>     | CFG-08 spring.datasource.password must be set",
        "spring.datasource.password                      | local_only_change_me | CFG-08 spring.datasource.password must not be a local or default password",
        "spring.rabbitmq.password                        | guest         | CFG-08 spring.rabbitmq.password must not be a local or default password",
        "spring.rabbitmq.password                        | Hookrelay     | CFG-08 spring.rabbitmq.password must not be a local or default password",
        "spring.datasource.password                      | postgres      | CFG-08 spring.datasource.password must not be a local or default password",
        "hookrelay.local.dev-api-key                     | hr_live_localdev_development_only_change_me | CFG-09 hookrelay.local.dev-api-key must not be set",
        "hookrelay.fanout.enabled                        | ${FANOUT_ENABLED} | CFG-10 hookrelay.fanout.enabled must be set to true or false",
        "hookrelay.delivery.dispatcher.enabled           | yes           | CFG-10 hookrelay.delivery.dispatcher.enabled must be set to true or false",
        "management.endpoint.health.show-details         | always        | CFG-11 management.endpoint.health.show-details must be never or when_authorized",
        "management.endpoint.health.group.readiness.show-details | always | CFG-11 management.endpoint.health.group.readiness.show-details must be unset, never or when_authorized",
        "hookrelay.http.tomcat.encoded-solidus-handling  | decode        | CFG-12 hookrelay.http.tomcat.encoded-solidus-handling must be reject",
        "hookrelay.http.tomcat.encoded-solidus-handling  | passthrough   | CFG-12 hookrelay.http.tomcat.encoded-solidus-handling must be reject",
        "hookrelay.http.tomcat.allow-backslash           | true          | CFG-12 hookrelay.http.tomcat.allow-backslash must be false",
        "hookrelay.http.tomcat.allow-trace               | true          | CFG-12 hookrelay.http.tomcat.allow-trace must be false",
        "server.tomcat.max-swallow-size                  | 64KB          | CFG-12 server.tomcat.max-swallow-size must be set and at least hookrelay.http.max-request-bytes",
        "server.tomcat.max-swallow-size                  | <removed>     | CFG-12 server.tomcat.max-swallow-size must be set and at least hookrelay.http.max-request-bytes",
        "logging.structured.format.console               | ''            | CFG-13 logging.structured.format.console must be set (structured logs)",
        "hookrelay.notification.email.enabled            | <removed>     | CFG-18 hookrelay.notification.email.enabled must be set to true or false",
        "hookrelay.notification.email.enabled            | ${HOOKRELAY_EMAIL_ENABLED} | CFG-18 hookrelay.notification.email.enabled must be set to true or false",
        "hookrelay.notification.email.enabled            | yes           | CFG-18 hookrelay.notification.email.enabled must be set to true or false",
        "hookrelay.notification.email.capture.directory  | /tmp/capture  | CFG-19 hookrelay.notification.email.capture.directory must not be set in production",
        "spring.datasource.hikari.data-source-properties.socketTimeout | 0       | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483",
        "spring.datasource.hikari.data-source-properties.socketTimeout | -60     | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483",
        "spring.datasource.hikari.data-source-properties.socketTimeout | 2147484 | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483",
        "spring.datasource.hikari.data-source-properties.socketTimeout | 60s     | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483",
        "spring.datasource.hikari.data-source-properties.socketTimeout | <removed> | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483",
        "spring.datasource.url                           | jdbc:postgresql://postgres:5432/hookrelay?socketTimeout=0 | CFG-17 spring.datasource.hikari.data-source-properties.socketTimeout (and socketTimeout in spring.datasource.url) must be a whole number of seconds from 1 to 2147483"
      })
  void givenSingleViolation_whenPostProcessEnvironment_thenReportsThatRule(
      String property, String value, String expectedViolation) {
    // Given
    if (value == null) {
      properties.remove(property);
    } else {
      properties.put(property, value);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(ProductionConfigurationGuard.FAILURE_PREFIX + expectedViolation);
  }

  @Test
  void givenExposureAsYamlList_whenPostProcessEnvironment_thenEveryElementIsChecked() {
    // Given: the list form of management.endpoints.web.exposure.include
    properties.remove("management.endpoints.web.exposure.include");
    properties.put("management.endpoints.web.exposure.include[0]", "health");
    properties.put("management.endpoints.web.exposure.include[1]", "heapdump");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-05 management.endpoints.web.exposure.include must list only health,"
                + " prometheus and info");
  }

  @Test
  void givenVerboseJdbcChildLogger_whenPostProcessEnvironment_thenFailsWithCfg07() {
    // Given: the logger that prints bound JDBC parameters
    properties.put("logging.level.org.springframework.jdbc.core.StatementCreatorUtils", "trace");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-07 logging.level.org.springframework.jdbc.core.StatementCreatorUtils"
                + " must not be DEBUG or TRACE");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "org.apache.kafka",
        "org.apache.hcx",
        "org.springframework.web",
        "org.springframework.jdbcx",
        "com.hookrelay"
      })
  void givenVerboseLoggerUnrelatedToTheLeakyOnes_whenPostProcessEnvironment_thenAccepted(
      String logger) {
    // Given: a sibling, not an ancestor or child, of org.apache.hc and
    // org.springframework.jdbc.core
    properties.put("logging.level." + logger, "DEBUG");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  // ==================== CONSOLE OIDC TESTS (CFG-AUTH-OIDC, step A.2) ====================

  @Test
  void givenConsoleEnabledWithHttpIssuer_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc() {
    // Given
    consoleEnabled(properties);
    properties.put("hookrelay.console.oidc.issuer", "http://auth.example.com/realms/hookrelay");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-14 hookrelay.console.oidc.issuer must be an https:// URI when the console is"
                + " enabled")
        .message()
        .doesNotContain("auth.example.com");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<removed>",
        "",
        "${HOOKRELAY_OIDC_JWKS_URI}",
        "http://keycloak.example.com/realms/hookrelay/protocol/openid-connect/certs",
        "file:///etc/jwks.json",
        "http://localhost:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://LOCALHOST/realms/hookrelay/protocol/openid-connect/certs",
        "http://[fd00::1]:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://[::1]/realms/hookrelay/protocol/openid-connect/certs",
        "http://172.30.0.30:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://2130706433:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://0x7f000001:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://keycloak-:8080/realms/hookrelay/protocol/openid-connect/certs"
      })
  void givenConsoleEnabledWithoutJwksUri_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc(
      String jwksUri) {
    // Given: no JWKS URI, or one that is neither https:// nor http:// to an internal service name
    // (a dotted name, localhost, an IPv4 or IPv6 literal, an integer IPv4 form, a malformed label)
    consoleEnabled(properties);
    if ("<removed>".equals(jwksUri)) {
      properties.remove("hookrelay.console.oidc.jwks-uri");
    } else {
      properties.put("hookrelay.console.oidc.jwks-uri", jwksUri);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-14 hookrelay.console.oidc.jwks-uri must be set, https:// or http:// to an"
                + " internal service name (no dot, not localhost or an IP literal), when the"
                + " console is enabled");
  }

  @ParameterizedTest
  @ValueSource(strings = {"<removed>", "${HOOKRELAY_CONSOLE_ENABLED}", "yes"})
  void givenConsoleEnabledUnset_whenPostProcessEnvironment_thenFailsWithBooleanMustBeSetRule(
      String value) {
    // Given
    if ("<removed>".equals(value)) {
      properties.remove("hookrelay.console.enabled");
    } else {
      properties.put("hookrelay.console.enabled", value);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-10 hookrelay.console.enabled must be set to true or false");
  }

  @ParameterizedTest(name = "{0}={1}")
  @CsvSource({
    "hookrelay.console.oidc.jwks-cache-ttl, 59s, CFG-14 hookrelay.console.oidc.jwks-cache-ttl must be at least 1m when the console is enabled",
    "hookrelay.console.oidc.jwks-cache-ttl, 2s, CFG-14 hookrelay.console.oidc.jwks-cache-ttl must be at least 1m when the console is enabled",
    "hookrelay.console.oidc.jwks-min-refetch-interval, 4s, CFG-14 hookrelay.console.oidc.jwks-min-refetch-interval must be at least 5s when the console is enabled"
  })
  void givenJwksCacheTtlBelowOneMinute_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc(
      String property, String value, String expectedViolation) {
    // Given
    consoleEnabled(properties);
    properties.put(property, value);

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(ProductionConfigurationGuard.FAILURE_PREFIX + expectedViolation);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"hookrelay.console.oidc.audience", "hookrelay.console.oidc.authorized-party"})
  void
      givenConsoleEnabledWithBlankAudienceOrParty_whenPostProcessEnvironment_thenFailsWithCfgAuthOidc(
          String property) {
    // Given
    consoleEnabled(properties);
    properties.put(property, " ");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-14 "
                + property
                + " must not be blank when the console is enabled");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs",
        "http://keycloak-edge:8080/realms/hookrelay/protocol/openid-connect/certs",
        "https://auth.example.com/realms/hookrelay/protocol/openid-connect/certs",
        "https://[fd00::1]/realms/hookrelay/protocol/openid-connect/certs"
      })
  void givenConsoleEnabledWithValidOidc_whenPostProcessEnvironment_thenPasses(String jwksUri) {
    // Given
    consoleEnabled(properties);
    properties.put("hookrelay.console.oidc.jwks-uri", jwksUri);

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  @Test
  void givenConsoleDisabled_whenPostProcessEnvironment_thenOidcSettingsNotRequired() {
    // Given: the console is off and no OIDC setting exists
    properties.put("hookrelay.console.enabled", "false");
    properties.remove("hookrelay.console.oidc.issuer");
    properties.remove("hookrelay.console.oidc.jwks-uri");

    // When / Then: false needs no warning either (unlike the operator switches)
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  // ==================== DASHBOARD URL TESTS (CFG-AUTH-DASHBOARD-URL, step A.4)
  // ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://app.example.com",
        "http://localhost:3001",
        "<removed>",
        "",
        "${HOOKRELAY_DASHBOARD_BASE_URL}",
        "ftp://app.example.com",
        "https:///invitations",
        "app.example.com"
      })
  void
      givenConsoleEnabledWithHttpDashboardBaseUrl_whenPostProcessEnvironment_thenFailsWithCfgAuthDashboardUrl(
          String dashboardBaseUrl) {
    // Given: the invitation links' base is missing, plain http, not https or without a host
    consoleEnabled(properties);
    if ("<removed>".equals(dashboardBaseUrl)) {
      properties.remove("hookrelay.console.dashboard-base-url");
    } else {
      properties.put("hookrelay.console.dashboard-base-url", dashboardBaseUrl);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-15 hookrelay.console.dashboard-base-url must be an https:// URI when the"
                + " console is enabled")
        .message()
        .doesNotContain("app.example.com");
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://app.example.com", "https://app.example.com/dashboard/"})
  void givenConsoleEnabledWithHttpsDashboardBaseUrl_whenPostProcessEnvironment_thenPasses(
      String dashboardBaseUrl) {
    // Given
    consoleEnabled(properties);
    properties.put("hookrelay.console.dashboard-base-url", dashboardBaseUrl);

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void givenConsoleDisabledWithLocalDashboardBaseUrl_whenPostProcessEnvironment_thenPasses() {
    // Given: no invitation link is made while the console is off
    properties.put("hookrelay.console.enabled", "false");
    properties.put("hookrelay.console.dashboard-base-url", "http://localhost:3001");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  // ==================== KEYCLOAK ADMIN TESTS (CFG-AUTH-KEYCLOAK-ADMIN, step A.7)
  // ====================

  @ParameterizedTest
  @ValueSource(strings = {"<removed>", "", "   ", "${KEYCLOAK_ADMIN_SECRET}"})
  void
      givenConsoleEnabledWithoutAdminSecret_whenPostProcessEnvironment_thenFailsWithCfgAuthKeycloakAdmin(
          String secret) {
    // Given: the console is enabled, the admin client's secret is missing, blank or unresolved
    consoleEnabled(properties);
    if ("<removed>".equals(secret)) {
      properties.remove("hookrelay.console.keycloak-admin.client-secret");
    } else {
      properties.put("hookrelay.console.keycloak-admin.client-secret", secret);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-16 hookrelay.console.keycloak-admin.client-secret must be set when the"
                + " console is enabled");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<removed>",
        "",
        "http://keycloak.internal.example:8080",
        "ftp://keycloak:8080",
        "${HOOKRELAY_KEYCLOAK_ADMIN_BASE_URL}",
        "keycloak:8080",
        "http://localhost:8080",
        "http://[fd00::1]:8080",
        "http://172.30.0.30:8080",
        "http://2130706433"
      })
  void
      givenConsoleEnabledWithInvalidAdminBaseUrl_whenPostProcessEnvironment_thenFailsWithCfgAuthKeycloakAdmin(
          String baseUrl) {
    // Given: the admin base URL is missing, plain http to a dotted host, localhost or an IP
    // literal, another scheme or no URI
    consoleEnabled(properties);
    if ("<removed>".equals(baseUrl)) {
      properties.remove("hookrelay.console.keycloak-admin.base-url");
    } else {
      properties.put("hookrelay.console.keycloak-admin.base-url", baseUrl);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-16 hookrelay.console.keycloak-admin.base-url must be set, https:// or"
                + " http:// to an internal service name (no dot, not localhost or an IP literal),"
                + " when the console is enabled");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"http://keycloak:8080", "http://keycloak-edge:8080", "https://auth.example.com"})
  void givenConsoleEnabledWithAdminClient_whenPostProcessEnvironment_thenPassesWithoutTheSecret(
      String baseUrl) {
    // Given
    consoleEnabled(properties);
    properties.put("hookrelay.console.keycloak-admin.base-url", baseUrl);

    // When / Then: accepted, and no message could carry the secret
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  @Test
  void givenConsoleDisabled_whenPostProcessEnvironment_thenKeycloakAdminNotRequired() {
    // Given: no account can be deleted while the console is off
    properties.put("hookrelay.console.enabled", "false");
    properties.remove("hookrelay.console.keycloak-admin.base-url");
    properties.remove("hookrelay.console.keycloak-admin.client-secret");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  // ==================== TRANSACTIONAL EMAIL TESTS (CFG-18 to CFG-20, docs/EMAIL_PLAN.md)
  // ====================

  @Test
  void givenProdWithoutEmailEnabled_whenPostProcessEnvironment_thenFailsWithCfgEmailExplicit() {
    // Given: the operator switch of transactional email is missing
    properties.remove("hookrelay.notification.email.enabled");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-18 hookrelay.notification.email.enabled must be set to true or false");
  }

  @Test
  void givenProdWithCaptureProvider_whenPostProcessEnvironment_thenFailsWithCfgEmailProvider() {
    // Given: email enabled with the file-writing capture provider
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.provider", "capture");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-19 hookrelay.notification.email.provider must be resend when email is"
                + " enabled");
  }

  @ParameterizedTest
  @ValueSource(strings = {"<removed>", "", "   ", "${RESEND_API_KEY}"})
  void givenProdWithoutResendKey_whenPostProcessEnvironment_thenFailsWithCfgEmailResend(
      String apiKey) {
    // Given: email enabled, the API key file missing, blank or unresolved
    emailEnabled(properties);
    if ("<removed>".equals(apiKey)) {
      properties.remove("hookrelay.notification.email.resend.api-key");
    } else {
      properties.put("hookrelay.notification.email.resend.api-key", apiKey);
    }

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-20 hookrelay.notification.email.resend.api-key must be set when email is"
                + " enabled");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://api.resend.com.example.com",
        "https://127.0.0.1:8443",
        "http://api.resend.com",
        "https://API.resend.com",
        "https://api.resend.com/"
      })
  void givenProdWithOtherResendBaseUrl_whenPostProcessEnvironment_thenFailsWithCfgEmailResend(
      String baseUrl) {
    // Given: email enabled against another origin than Resend's
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.resend.base-url", baseUrl);

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-20 hookrelay.notification.email.resend.base-url must be"
                + " https://api.resend.com when email is enabled");
  }

  @Test
  void givenProdWithoutFromAddress_whenPostProcessEnvironment_thenFailsWithCfgEmailResend() {
    // Given
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.from-address", "");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-20 hookrelay.notification.email.from-address must be set when email is"
                + " enabled");
  }

  @Test
  void
      givenProdConsoleEnabledEmailDisabled_whenPostProcessEnvironment_thenFailsWithCfgEmailConsole() {
    // Given: the console on and email explicitly off (Q-E01: fail closed)
    consoleEnabled(properties);
    properties.put("hookrelay.notification.email.enabled", "false");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-21 hookrelay.console.enabled=true requires"
                + " hookrelay.notification.email.enabled=true");
  }

  @Test
  void givenProdConsoleAndEmailEnabled_whenPostProcessEnvironment_thenPasses() {
    // Given
    consoleEnabled(properties);

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void
      givenProdEmailEnabledWithLoopUnscheduled_whenPostProcessEnvironment_thenFailsWithCfgEmailResend() {
    // Given: the test-only switch in production (decision D-E65)
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.worker.scheduling-enabled", "false");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-20 hookrelay.notification.email.worker.scheduling-enabled must be true when"
                + " email is enabled");
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "00", " 0 "})
  void givenProdEmailEnabledWithMonthlyBudgetOff_whenPostProcessEnvironment_thenFailsWithCfg22(
      String monthly) {
    // Given: 0 turns the monthly window off, but every Resend plan has a monthly quota
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.budget.monthly-limit", monthly);

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            ProductionConfigurationGuard.FAILURE_PREFIX
                + "CFG-22 hookrelay.notification.email.budget.monthly-limit must be above 0 when"
                + " email is enabled");
  }

  @ParameterizedTest
  @CsvSource({"true, 0, 1000", "true, 40, 1000", "false, 0, 0"})
  void givenProdBudgetsTheGuardAllows_whenPostProcessEnvironment_thenPasses(
      boolean enabled, int daily, int monthly) {
    // Given: a daily window may be off (0); the monthly one only while email is disabled
    if (enabled) {
      emailEnabled(properties);
    } else {
      properties.put("hookrelay.notification.email.enabled", "false");
    }
    properties.put("hookrelay.notification.email.budget.daily-limit", String.valueOf(daily));
    properties.put("hookrelay.notification.email.budget.monthly-limit", String.valueOf(monthly));

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void givenProdEmailDisabledWithLoopUnscheduled_whenPostProcessEnvironment_thenAccepted() {
    // Given: no loop runs while email is disabled, so the switch is irrelevant
    properties.put("hookrelay.notification.email.enabled", "false");
    properties.put("hookrelay.notification.email.worker.scheduling-enabled", "false");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void givenProdEmailEnabledWithResend_whenPostProcessEnvironment_thenPassesWithoutTheKey() {
    // Given: the complete email configuration, the base URL and provider left at their defaults
    emailEnabled(properties);
    properties.remove("hookrelay.notification.email.resend.base-url");
    properties.remove("hookrelay.notification.email.provider");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  @Test
  void givenProdEmailDisabled_whenPostProcessEnvironment_thenResendSettingsNotRequired() {
    // Given: email off (the beta's state), no key and no sender
    properties.put("hookrelay.notification.email.enabled", "false");
    properties.remove("hookrelay.notification.email.resend.api-key");
    properties.remove("hookrelay.notification.email.from-address");
    properties.put("hookrelay.notification.email.provider", "capture");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void givenProdEmailSettingsBroken_whenPostProcessEnvironment_thenMessageNamesNoValues() {
    // Given: every email rule broken with distinctive values
    emailEnabled(properties);
    properties.put("hookrelay.notification.email.provider", "capture-" + FAKE_PASSWORD);
    properties.put("hookrelay.notification.email.capture.directory", "/" + FAKE_PASSWORD);
    properties.put("hookrelay.notification.email.resend.api-key", "");
    properties.put("hookrelay.notification.email.resend.base-url", "https://" + FAKE_PASSWORD);
    properties.put("hookrelay.notification.email.from-address", "");

    // When / Then
    assertThatThrownBy(() -> run("prod"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContainingAll("CFG-19", "CFG-20")
        .message()
        .doesNotContain(FAKE_PASSWORD);
  }

  // ==================== MESSAGE CONTENT TESTS ====================

  @Test
  void givenSeveralViolations_whenPostProcessEnvironment_thenMessageListsAllRulesAndNoValues() {
    // Given: one violation per rule, with distinctive values
    properties.remove("hookrelay.signing.encryption-key");
    properties.put("hookrelay.outbox.scheduling-enabled", "false");
    properties.put("spring.flyway.clean-disabled", "false");
    properties.put("management.endpoints.web.exposure.include", "health,env");
    properties.put("server.error.include-stacktrace", "always");
    properties.put("logging.level.root", "TRACE");
    properties.put("spring.datasource.password", "guest");
    properties.put("spring.rabbitmq.password", FAKE_PASSWORD);
    properties.put("hookrelay.local.dev-api-key", FAKE_PASSWORD);
    properties.put("hookrelay.fanout.enabled", FAKE_PASSWORD);
    properties.put("management.endpoint.health.show-details", "always");
    properties.put("hookrelay.http.tomcat.encoded-solidus-handling", "decode");
    properties.put("logging.structured.format.console", "");
    properties.put("hookrelay.console.enabled", "true");
    properties.put("hookrelay.console.oidc.issuer", "http://" + FAKE_PASSWORD + ".example");
    properties.put("hookrelay.console.dashboard-base-url", "http://" + FAKE_PASSWORD + ".example");
    properties.put(
        "hookrelay.console.keycloak-admin.base-url", "http://" + FAKE_PASSWORD + ".example");
    properties.put("spring.datasource.hikari.data-source-properties.socketTimeout", "0");
    properties.put("hookrelay.notification.email.enabled", FAKE_PASSWORD);
    properties.put("hookrelay.notification.email.capture.directory", "/" + FAKE_PASSWORD);

    // When / Then
    assertThatThrownBy(() -> run("prod", "local"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContainingAll(
            "CFG-01", "CFG-02", "CFG-03", "CFG-04", "CFG-05", "CFG-06", "CFG-07", "CFG-08",
            "CFG-09", "CFG-10", "CFG-11", "CFG-12", "CFG-13", "CFG-14", "CFG-15", "CFG-16",
            "CFG-17", "CFG-18", "CFG-19")
        .message()
        .doesNotContain(FAKE_PASSWORD)
        .doesNotContain("guest")
        .doesNotContain("local_only_change_me")
        .doesNotContain("decode")
        .doesNotContain("env")
        .doesNotContain("always");
  }

  // ==================== PASSING CONFIGURATION TESTS ====================

  @Test
  void givenCompleteProductionConfiguration_whenPostProcessEnvironment_thenPasses() {
    // Given: the complete configuration of setUp

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  @Test
  void givenUnsetOptionalSettings_whenPostProcessEnvironment_thenPasses() {
    // Given: keys whose absence is safe (Boot's defaults or the code default apply)
    properties.remove("server.port");
    properties.remove("server.error.include-stacktrace");
    properties.remove("management.endpoint.health.show-details");
    properties.remove("management.endpoint.health.group.readiness.show-details");
    properties.remove("hookrelay.http.max-request-bytes");
    properties.remove("hookrelay.local.dev-api-key");
    properties.put("management.server.port", "0");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
  }

  @Test
  void givenOperatorSwitchesFalse_whenPostProcessEnvironment_thenWarnsWithoutFailing() {
    // Given: an API-only node
    properties.put("hookrelay.fanout.enabled", "false");
    properties.put("hookrelay.delivery.dispatcher.enabled", "FALSE");

    // When / Then
    assertThatCode(() -> run("prod")).doesNotThrowAnyException();
    verify(log)
        .warn(argThat(message -> message.toString().contains("hookrelay.fanout.enabled is false")));
    verify(log)
        .warn(
            argThat(message ->
                message.toString().contains("hookrelay.delivery.dispatcher.enabled is false")));
  }

  @Test
  void givenProfileOtherThanProd_whenPostProcessEnvironment_thenNoRuleEvaluated() {
    // Given: a configuration that breaks most rules, under the local profile
    properties.remove("hookrelay.signing.encryption-key");
    properties.put("hookrelay.outbox.scheduling-enabled", "false");
    properties.put("spring.rabbitmq.password", "guest");
    properties.put("management.endpoint.health.show-details", "always");
    properties.put("hookrelay.http.tomcat.allow-trace", "true");

    // When / Then
    assertThatCode(() -> run("local")).doesNotThrowAnyException();
    assertThatCode(() -> run()).doesNotThrowAnyException();
    verify(log, never()).warn(any());
  }

  @Test
  void givenGuard_whenOrdered_thenRunsAfterConfigurationFilesAreLoaded() {
    // Given / When
    int order = guard.getOrder();

    // Then
    assertThat(order).isEqualTo(Integer.MAX_VALUE);
  }

  // ==================== HELPERS ====================

  private void run(String... profiles) {
    StandardEnvironment environment = new StandardEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
    environment.setActiveProfiles(profiles);
    guard.postProcessEnvironment(environment, new SpringApplication());
  }

  /** The values of application.yml plus application-prod.yml, with production credentials. */
  private static Map<String, Object> completeProductionConfiguration() {
    Map<String, Object> map = new HashMap<>();
    map.put("hookrelay.signing.encryption-key", "c3ludGhldGljLXRlc3Qta2V5LW5vdC1hLXNlY3JldA==");
    map.put("hookrelay.outbox.enabled", "true");
    map.put("hookrelay.outbox.scheduling-enabled", "true");
    map.put("spring.flyway.enabled", "true");
    map.put("spring.flyway.clean-disabled", "true");
    map.put("server.port", "8080");
    map.put("management.server.port", "9090");
    map.put("management.endpoints.web.exposure.include", "health,prometheus,info");
    map.put("server.error.include-message", "never");
    map.put("server.error.include-binding-errors", "never");
    map.put("server.error.include-stacktrace", "never");
    map.put("logging.level.com.hookrelay", "INFO");
    map.put("logging.level.org.springframework.jdbc.core", "WARN");
    map.put("spring.datasource.password", "synthetic-database-password");
    map.put("spring.rabbitmq.password", "synthetic-broker-password");
    map.put("hookrelay.local.dev-api-key", "");
    map.put("hookrelay.fanout.enabled", "true");
    map.put("hookrelay.delivery.dispatcher.enabled", "true");
    map.put("management.endpoint.health.show-details", "never");
    map.put("management.endpoint.health.group.readiness.include", "readinessState,db");
    map.put("management.endpoint.health.group.readiness.show-details", "never");
    map.put("management.endpoint.health.group.liveness.include", "livenessState,ping");
    map.put("hookrelay.http.max-request-bytes", "270336");
    map.put("hookrelay.http.tomcat.encoded-solidus-handling", "reject");
    map.put("hookrelay.http.tomcat.allow-backslash", "false");
    map.put("hookrelay.http.tomcat.allow-trace", "false");
    map.put("server.tomcat.max-swallow-size", "1MB");
    map.put("logging.structured.format.console", "ecs");
    map.put("hookrelay.console.enabled", "false");
    map.put("spring.datasource.url", "jdbc:postgresql://postgres:5432/hookrelay");
    map.put("spring.datasource.hikari.data-source-properties.socketTimeout", "60");
    map.put("hookrelay.notification.email.enabled", "false");
    map.put("hookrelay.notification.email.provider", "resend");
    map.put("hookrelay.notification.email.resend.base-url", "https://api.resend.com");
    return map;
  }

  /**
   * The complete configuration with transactional email enabled: the resend provider, a synthetic
   * API key (it protects nothing) and a sender on a placeholder domain.
   */
  private static Map<String, Object> emailEnabled(Map<String, Object> map) {
    map.put("hookrelay.notification.email.enabled", "true");
    map.put("hookrelay.notification.email.resend.api-key", RESEND_KEY);
    map.put("hookrelay.notification.email.from-address", "notifications@notify.example.com");
    return map;
  }

  /**
   * The complete configuration with the console enabled, a valid OIDC configuration and an https
   * dashboard base URL.
   */
  private static Map<String, Object> consoleEnabled(Map<String, Object> map) {
    map.put("hookrelay.console.enabled", "true");
    map.put("hookrelay.console.dashboard-base-url", "https://app.example.com");
    map.put("hookrelay.console.oidc.issuer", "https://auth.example.com/realms/hookrelay");
    map.put(
        "hookrelay.console.oidc.jwks-uri",
        "http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs");
    map.put("hookrelay.console.oidc.jwks-cache-ttl", "5m");
    map.put("hookrelay.console.oidc.jwks-min-refetch-interval", "30s");
    // Step A.7 (CFG-16): the Keycloak admin client of account deletion.
    map.put("hookrelay.console.keycloak-admin.base-url", "http://keycloak:8080");
    map.put("hookrelay.console.keycloak-admin.client-secret", ADMIN_SECRET);
    // Step E3 of docs/EMAIL_PLAN.md (CFG-EMAIL-CONSOLE): a console needs email.
    return emailEnabled(map);
  }
}
