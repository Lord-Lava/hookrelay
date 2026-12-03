package com.hookrelay.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;
import org.springframework.util.unit.DataSize;

/**
 * Refuses to start the {@code prod} profile with unsafe or incomplete configuration (remediation
 * step R8.1, audit M-03, ruling X-08; {@code docs/configuration.md}).
 *
 * <p>Runs as an {@link EnvironmentPostProcessor} after the configuration files are loaded and
 * before any bean exists, so a rejected configuration never opens a database connection, never runs
 * a Flyway migration and never seeds data. It is active only when the {@code prod} profile is
 * active; every other profile (and no profile) is left unchanged. All rules are evaluated, then one
 * {@link IllegalStateException} lists every failed rule as {@code CFG-nn <property> <rule>}.
 *
 * <p>The message, and the one warning this class logs, name properties only: a configured value is
 * never included, so a rejected password or key cannot reach a log (guarantee G11). There is no
 * property that disables the guard; a rule that rejects a legitimate production configuration is
 * changed, with a test, instead.
 */
public final class ProductionConfigurationGuard implements EnvironmentPostProcessor, Ordered {

  /** The profile this guard protects. */
  public static final String PRODUCTION_PROFILE = "prod";

  static final String FAILURE_PREFIX = "Production configuration guard failed: ";

  private static final String LOCAL_PROFILE = "local";
  private static final Set<String> EXPOSABLE_ENDPOINTS = Set.of("health", "prometheus", "info");
  private static final Set<String> LOCAL_ONLY_PASSWORDS =
      Set.of("local_only_change_me", "guest", "postgres", "hookrelay");
  private static final Set<String> VERBOSE_LEVELS = Set.of("debug", "trace", "all");
  private static final Set<String> SAFE_SHOW_DETAILS = Set.of("never", "when_authorized");
  private static final String JDBC_CORE_LOGGER = "org.springframework.jdbc.core";
  private static final String HEALTH_GROUPS = "management.endpoint.health.group";

  /**
   * {@code hookrelay.http.max-request-bytes} when it is not configured
   * (RequestBodySizeLimitFilter).
   */
  private static final long DEFAULT_MAX_REQUEST_BYTES = 270_336;

  private static final int DEFAULT_SERVER_PORT = 8080;

  private final Log log;

  /**
   * @param logFactory Spring Boot's deferred log factory: logging is not initialised yet when
   *     environment post-processors run, so warnings are replayed once it is
   */
  public ProductionConfigurationGuard(DeferredLogFactory logFactory) {
    this.log = logFactory.getLog(ProductionConfigurationGuard.class);
  }

  /** After every other post-processor, so all configuration files and imports are loaded. */
  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    if (!environment.acceptsProfiles(Profiles.of(PRODUCTION_PROFILE))) {
      return;
    }
    Settings settings = new Settings(Binder.get(environment));
    List<String> violations = new ArrayList<>();
    if (environment.acceptsProfiles(Profiles.of(LOCAL_PROFILE))) {
      violations.add("CFG-01 spring.profiles.active must not include local together with prod");
    }
    checkSigningKey(settings, violations);
    checkOutbox(settings, violations);
    checkFlyway(settings, violations);
    checkManagement(settings, violations);
    checkErrorResponses(settings, violations);
    checkLogLevels(settings, violations);
    checkPasswords(settings, violations);
    checkDevApiKey(settings, violations);
    checkOperatorSwitches(settings, violations);
    checkHealthDetails(settings, violations);
    checkTomcatHardening(settings, violations);
    checkStructuredLogs(settings, violations);
    if (!violations.isEmpty()) {
      throw new IllegalStateException(FAILURE_PREFIX + String.join("; ", violations));
    }
  }

  // ==================== RULES ====================

  private static void checkSigningKey(Settings settings, List<String> violations) {
    if (settings.text("hookrelay.signing.encryption-key").isEmpty()) {
      violations.add("CFG-02 hookrelay.signing.encryption-key must be set");
    }
  }

  private static void checkOutbox(Settings settings, List<String> violations) {
    for (String name : List.of("hookrelay.outbox.enabled", "hookrelay.outbox.scheduling-enabled")) {
      if (!settings.isTrue(name)) {
        violations.add("CFG-03 " + name + " must be true");
      }
    }
  }

  private static void checkFlyway(Settings settings, List<String> violations) {
    for (String name : List.of("spring.flyway.enabled", "spring.flyway.clean-disabled")) {
      if (!settings.isTrue(name)) {
        violations.add("CFG-04 " + name + " must be true");
      }
    }
  }

  private static void checkManagement(Settings settings, List<String> violations) {
    Optional<Integer> managementPort = settings.integer("management.server.port");
    Optional<Integer> serverPort =
        settings.text("server.port").isEmpty()
            ? Optional.of(DEFAULT_SERVER_PORT)
            : settings.integer("server.port");
    if (managementPort.isEmpty() || managementPort.get() < 0) {
      violations.add("CFG-05 management.server.port must be set to a port number");
    } else if (managementPort.get() != 0 && managementPort.equals(serverPort)) {
      violations.add("CFG-05 management.server.port must differ from server.port");
    }
    String exposure = "management.endpoints.web.exposure.include";
    for (String endpoint : settings.list(exposure)) {
      if (!EXPOSABLE_ENDPOINTS.contains(endpointId(endpoint))) {
        violations.add("CFG-05 " + exposure + " must list only health, prometheus and info");
        break;
      }
    }
  }

  private static void checkErrorResponses(Settings settings, List<String> violations) {
    for (String name :
        List.of("server.error.include-message", "server.error.include-binding-errors")) {
      if (!settings.text(name).map("never"::equalsIgnoreCase).orElse(false)) {
        violations.add("CFG-06 " + name + " must be never");
      }
    }
    String stacktrace = "server.error.include-stacktrace";
    if (!settings.text(stacktrace).map("never"::equalsIgnoreCase).orElse(true)) {
      violations.add("CFG-06 " + stacktrace + " must be unset or never");
    }
  }

  private static void checkLogLevels(Settings settings, List<String> violations) {
    for (Map.Entry<String, String> level : settings.map("logging.level").entrySet()) {
      String logger = level.getKey();
      boolean guarded =
          logger.equalsIgnoreCase("root")
              || logger.equals(JDBC_CORE_LOGGER)
              || logger.startsWith(JDBC_CORE_LOGGER + ".");
      if (guarded && VERBOSE_LEVELS.contains(level.getValue().trim().toLowerCase(Locale.ROOT))) {
        violations.add("CFG-07 logging.level." + logger + " must not be DEBUG or TRACE");
      }
    }
  }

  private static void checkPasswords(Settings settings, List<String> violations) {
    for (String name : List.of("spring.datasource.password", "spring.rabbitmq.password")) {
      Optional<String> password = settings.text(name);
      if (password.isEmpty()) {
        violations.add("CFG-08 " + name + " must be set");
      } else if (LOCAL_ONLY_PASSWORDS.contains(password.get().toLowerCase(Locale.ROOT))) {
        violations.add("CFG-08 " + name + " must not be a local or default password");
      }
    }
  }

  private static void checkDevApiKey(Settings settings, List<String> violations) {
    if (settings.text("hookrelay.local.dev-api-key").isPresent()) {
      violations.add("CFG-09 hookrelay.local.dev-api-key must not be set");
    }
  }

  private void checkOperatorSwitches(Settings settings, List<String> violations) {
    for (String name :
        List.of("hookrelay.fanout.enabled", "hookrelay.delivery.dispatcher.enabled")) {
      Optional<Boolean> value = settings.bool(name);
      if (value.isEmpty()) {
        violations.add("CFG-10 " + name + " must be set to true or false");
      } else if (!value.get()) {
        log.warn(
            "Production profile: "
                + name
                + " is false; this instance does not run that stage, so another instance must"
                + " (an API-only node is a legitimate topology)");
      }
    }
  }

  private static void checkHealthDetails(Settings settings, List<String> violations) {
    String name = "management.endpoint.health.show-details";
    if (!settings.text(name).map(ProductionConfigurationGuard::isSafeShowDetails).orElse(true)) {
      violations.add("CFG-11 " + name + " must be never or when_authorized");
    }
    for (String group : settings.childNames(HEALTH_GROUPS)) {
      String groupName = HEALTH_GROUPS + "." + group + ".show-details";
      if (!settings
          .text(groupName)
          .map(ProductionConfigurationGuard::isSafeShowDetails)
          .orElse(true)) {
        violations.add("CFG-11 " + groupName + " must be unset, never or when_authorized");
      }
    }
  }

  private static void checkTomcatHardening(Settings settings, List<String> violations) {
    String solidus = "hookrelay.http.tomcat.encoded-solidus-handling";
    if (!settings.text(solidus).map("reject"::equalsIgnoreCase).orElse(false)) {
      violations.add("CFG-12 " + solidus + " must be reject");
    }
    for (String name :
        List.of("hookrelay.http.tomcat.allow-backslash", "hookrelay.http.tomcat.allow-trace")) {
      if (!settings.bool(name).map(value -> !value).orElse(false)) {
        violations.add("CFG-12 " + name + " must be false");
      }
    }
    String swallow = "server.tomcat.max-swallow-size";
    String requestCap = "hookrelay.http.max-request-bytes";
    Optional<DataSize> swallowSize = settings.dataSize(swallow);
    Optional<DataSize> maxRequest =
        settings.text(requestCap).isEmpty()
            ? Optional.of(DataSize.ofBytes(DEFAULT_MAX_REQUEST_BYTES))
            : settings.dataSize(requestCap);
    if (maxRequest.isEmpty()) {
      violations.add("CFG-12 " + requestCap + " must be a byte count");
    } else if (swallowSize.isEmpty() || swallowSize.get().toBytes() < maxRequest.get().toBytes()) {
      violations.add("CFG-12 " + swallow + " must be set and at least " + requestCap);
    }
  }

  private static void checkStructuredLogs(Settings settings, List<String> violations) {
    if (settings.text("logging.structured.format.console").isEmpty()) {
      violations.add("CFG-13 logging.structured.format.console must be set (structured logs)");
    }
  }

  // ==================== HELPERS ====================

  private static boolean isSafeShowDetails(String value) {
    return SAFE_SHOW_DETAILS.contains(value.trim().toLowerCase(Locale.ROOT).replace('-', '_'));
  }

  /** Actuator's endpoint id form: lowercase, without dashes and dots ({@code EndpointId}). */
  private static String endpointId(String value) {
    return value.trim().toLowerCase(Locale.ROOT).replace("-", "").replace(".", "");
  }

  /**
   * Reads settings through Spring Boot's relaxed binding, so a key written in any supported form
   * (YAML, environment variable, configuration tree) is evaluated. A value that still contains an
   * unresolved {@code ${...}} placeholder counts as not set.
   */
  private record Settings(Binder binder) {

    Optional<String> text(String name) {
      return Optional.ofNullable(binder.bind(name, Bindable.of(String.class)).orElse(null))
          .map(String::trim)
          .filter(value -> !value.isEmpty() && !value.contains("${"));
    }

    Optional<Boolean> bool(String name) {
      return text(name)
          .map(value -> value.toLowerCase(Locale.ROOT))
          .filter(value -> value.equals("true") || value.equals("false"))
          .map(Boolean::valueOf);
    }

    boolean isTrue(String name) {
      return bool(name).orElse(false);
    }

    Optional<Integer> integer(String name) {
      try {
        return text(name).map(Integer::valueOf);
      } catch (NumberFormatException exception) {
        return Optional.empty();
      }
    }

    Optional<DataSize> dataSize(String name) {
      try {
        return text(name).map(DataSize::parse);
      } catch (IllegalArgumentException exception) {
        return Optional.empty();
      }
    }

    List<String> list(String name) {
      return binder.bind(name, Bindable.listOf(String.class)).orElse(List.of());
    }

    Map<String, String> map(String name) {
      return binder.bind(name, Bindable.mapOf(String.class, String.class)).orElse(Map.of());
    }

    Set<String> childNames(String name) {
      return binder
          .bind(name, Bindable.mapOf(String.class, Object.class))
          .map(Map::keySet)
          .orElse(Set.of());
    }
  }
}
