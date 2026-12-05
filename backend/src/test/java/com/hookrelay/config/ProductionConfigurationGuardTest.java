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
        "logging.structured.format.console               | ''            | CFG-13 logging.structured.format.console must be set (structured logs)"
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

    // When / Then
    assertThatThrownBy(() -> run("prod", "local"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContainingAll(
            "CFG-01", "CFG-02", "CFG-03", "CFG-04", "CFG-05", "CFG-06", "CFG-07", "CFG-08",
            "CFG-09", "CFG-10", "CFG-11", "CFG-12", "CFG-13")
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
    return map;
  }
}
