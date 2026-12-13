package com.hookrelay.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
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

  /**
   * Apache HttpClient 5: at DEBUG its header and wire loggers print request headers, which carry
   * the Resend API key and other credentials ({@code docs/EMAIL_PLAN.md} Section 9.6).
   */
  private static final String HTTP_CLIENT_LOGGER = "org.apache.hc";

  /**
   * The loggers CFG-07 keeps below DEBUG, with their children and ancestors: the bound JDBC
   * parameters and the HTTP client's request headers.
   */
  private static final List<String> LEAKY_LOGGERS = List.of(JDBC_CORE_LOGGER, HTTP_CLIENT_LOGGER);

  private static final String HEALTH_GROUPS = "management.endpoint.health.group";

  /**
   * {@code hookrelay.http.max-request-bytes} when it is not configured
   * (RequestBodySizeLimitFilter).
   */
  private static final long DEFAULT_MAX_REQUEST_BYTES = 270_336;

  private static final int DEFAULT_SERVER_PORT = 8080;

  private static final String CONSOLE_ENABLED = "hookrelay.console.enabled";

  /**
   * One DNS label that starts with a letter: an internal service name ({@link
   * #isInternalServiceName}).
   */
  private static final Pattern INTERNAL_SERVICE_NAME =
      Pattern.compile("[A-Za-z](?:[A-Za-z0-9-]*[A-Za-z0-9])?");

  private static final String OIDC = "hookrelay.console.oidc.";
  private static final String DASHBOARD_BASE_URL = "hookrelay.console.dashboard-base-url";
  private static final String KEYCLOAK_ADMIN = "hookrelay.console.keycloak-admin.";
  private static final String EMAIL = "hookrelay.notification.email.";
  private static final String EMAIL_ENABLED = EMAIL + "enabled";

  /** The only Resend API origin production accepts (CFG-20, {@code docs/EMAIL_PLAN.md} D-E19). */
  private static final String RESEND_BASE_URL = "https://api.resend.com";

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
    checkConsoleOidc(settings, violations);
    checkDashboardBaseUrl(settings, violations);
    checkKeycloakAdmin(settings, violations);
    checkDatabaseSocketTimeout(settings, violations);
    checkEmail(settings, violations);
    if (!violations.isEmpty()) {
      throw new IllegalStateException(FAILURE_PREFIX + String.join("; ", violations));
    }
  }

  // ==================== RULES ====================

  /**
   * CFG-17 (defect R9.1-D1): the pool's pgjdbc {@code socketTimeout} bounds every database read, so
   * a database that stops answering cannot block request threads, the fan-out consumer or the
   * background loops without limit. It must be a whole number of seconds from 1 to {@value
   * DatabaseSocketTimeout#MAX_SECONDS}: 0 disables it, a negative value is silently ignored by
   * pgjdbc and a larger one overflows. A {@code socketTimeout} in the JDBC URL wins over the pool
   * property, as in pgjdbc.
   */
  private static void checkDatabaseSocketTimeout(Settings settings, List<String> violations) {
    boolean bounded =
        DatabaseSocketTimeout.configured(
                settings.text("spring.datasource.url").orElse(null),
                settings.map(DatabaseSocketTimeout.POOL_PROPERTIES))
            .filter(value -> DatabaseSocketTimeout.seconds(value, 1).isPresent())
            .isPresent();
    if (!bounded) {
      violations.add(
          "CFG-17 "
              + DatabaseSocketTimeout.KEY
              + " (and socketTimeout in spring.datasource.url) must be a whole number of seconds"
              + " from 1 to "
              + DatabaseSocketTimeout.MAX_SECONDS);
    }
  }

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
              || LEAKY_LOGGERS.stream().anyMatch(leaky -> related(logger, leaky));
      if (guarded && VERBOSE_LEVELS.contains(level.getValue().trim().toLowerCase(Locale.ROOT))) {
        violations.add("CFG-07 logging.level." + logger + " must not be DEBUG or TRACE");
      }
    }
  }

  /**
   * Whether a level set on {@code logger} reaches {@code leaky}: the logger itself, one of its
   * children, or one of its ancestors (a level on {@code org} or {@code org.apache} is inherited by
   * {@code org.apache.hc}, decision D-E55 and review L4).
   */
  private static boolean related(String logger, String leaky) {
    return logger.equals(leaky) || logger.startsWith(leaky + ".") || leaky.startsWith(logger + ".");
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
    // Step A.2 of docs/AUTH_PLAN.md: whether this instance serves the console API is an explicit
    // decision as well; false is the normal state until the operator enables it, so no warning.
    if (settings.bool(CONSOLE_ENABLED).isEmpty()) {
      violations.add("CFG-10 " + CONSOLE_ENABLED + " must be set to true or false");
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

  /**
   * Rule CFG-AUTH-OIDC (step A.2 of {@code docs/AUTH_PLAN.md}, Section 8), assigned CFG-14: with
   * the console enabled, the token issuer is an {@code https://} URI, the JWKS URI is set and is
   * {@code https://} or {@code http://} to an internal service name ({@link
   * #isInternalServiceName}: the Compose alias of Keycloak, such as {@code keycloak-edge}), and the
   * JWKS cache and refetch settings keep their production minimums. The record's own binding rules
   * (ranges, refetch interval below the cache TTL) apply in every profile.
   */
  private static void checkConsoleOidc(Settings settings, List<String> violations) {
    if (!settings.isTrue(CONSOLE_ENABLED)) {
      return;
    }
    String issuer = OIDC + "issuer";
    if (!settings
        .text(issuer)
        .flatMap(ProductionConfigurationGuard::uri)
        .map(uri -> "https".equals(scheme(uri)))
        .orElse(false)) {
      violations.add("CFG-14 " + issuer + " must be an https:// URI when the console is enabled");
    }
    String jwksUri = OIDC + "jwks-uri";
    if (!settings
        .text(jwksUri)
        .flatMap(ProductionConfigurationGuard::uri)
        .map(ProductionConfigurationGuard::isAllowedJwksUri)
        .orElse(false)) {
      violations.add(
          "CFG-14 "
              + jwksUri
              + " must be set, https:// or http:// to an internal service name (no dot, not"
              + " localhost or an IP literal), when the console is enabled");
    }
    for (String name : List.of(OIDC + "audience", OIDC + "authorized-party")) {
      if (settings.present(name) && settings.text(name).isEmpty()) {
        violations.add("CFG-14 " + name + " must not be blank when the console is enabled");
      }
    }
    requireAtLeast(settings, violations, OIDC + "jwks-cache-ttl", Duration.ofMinutes(1), "1m");
    requireAtLeast(
        settings, violations, OIDC + "jwks-min-refetch-interval", Duration.ofSeconds(5), "5s");
  }

  /**
   * Rule CFG-AUTH-DASHBOARD-URL (step A.4 of {@code docs/AUTH_PLAN.md}, Section 8), assigned
   * CFG-15: with the console enabled, the dashboard base URL that invitation links point to is an
   * {@code https://} URI with a host. The base default ({@code http://localhost:3001}) is the local
   * dashboard, so production must set it ({@code HOOKRELAY_DASHBOARD_BASE_URL}).
   */
  private static void checkDashboardBaseUrl(Settings settings, List<String> violations) {
    if (!settings.isTrue(CONSOLE_ENABLED)) {
      return;
    }
    if (!settings
        .text(DASHBOARD_BASE_URL)
        .flatMap(ProductionConfigurationGuard::uri)
        .map(uri -> "https".equals(scheme(uri)) && uri.getHost() != null)
        .orElse(false)) {
      violations.add(
          "CFG-15 " + DASHBOARD_BASE_URL + " must be an https:// URI when the console is enabled");
    }
  }

  /**
   * Rule CFG-AUTH-KEYCLOAK-ADMIN (step A.7 of {@code docs/AUTH_PLAN.md}, Section 8), assigned
   * CFG-16: with the console enabled, account deletion reaches the Keycloak Admin REST API, so its
   * client secret (a file secret, {@code
   * /run/secrets/hookrelay.console.keycloak-admin.client-secret}) is set and its base URL is {@code
   * https://}, or {@code http://} to an internal service name ({@link #isInternalServiceName},
   * decision D-A18). Without them a deletion would stay {@code DELETION_PENDING} for ever.
   */
  private static void checkKeycloakAdmin(Settings settings, List<String> violations) {
    if (!settings.isTrue(CONSOLE_ENABLED)) {
      return;
    }
    String secret = KEYCLOAK_ADMIN + "client-secret";
    if (settings.text(secret).isEmpty()) {
      violations.add("CFG-16 " + secret + " must be set when the console is enabled");
    }
    String baseUrl = KEYCLOAK_ADMIN + "base-url";
    if (!settings
        .text(baseUrl)
        .flatMap(ProductionConfigurationGuard::uri)
        .map(ProductionConfigurationGuard::isAllowedJwksUri)
        .orElse(false)) {
      violations.add(
          "CFG-16 "
              + baseUrl
              + " must be set, https:// or http:// to an internal service name (no dot, not"
              + " localhost or an IP literal), when the console is enabled");
    }
  }

  /**
   * Rules CFG-EMAIL-EXPLICIT, CFG-EMAIL-PROVIDER, CFG-EMAIL-RESEND and CFG-EMAIL-CONSOLE ({@code
   * docs/EMAIL_PLAN.md} Section 11, decisions D-E19 and D-E51), assigned CFG-18 to CFG-21. A
   * console-enabled instance sends email (CFG-21, E3). Whether an instance sends transactional
   * email is an explicit decision (CFG-18). The capture provider writes messages, invitation links
   * included, to files, so production never configures its directory and an enabled instance uses
   * the resend provider (CFG-19). An enabled instance has the Resend API key (a file secret, {@code
   * /run/secrets/hookrelay.notification.email.resend.api-key}), the exact Resend API origin and a
   * sender address (CFG-20). The record's own binding rules apply in every profile. An enabled
   * instance keeps a monthly budget (CFG-22, rule CFG-EMAIL-BUDGET, review M2 of the deployment):
   * {@code budget.monthly-limit=0} turns the window off, but every Resend plan has a monthly quota,
   * so production never runs without one; a daily limit of 0 stays allowed (a plan without a daily
   * quota).
   */
  private static void checkEmail(Settings settings, List<String> violations) {
    Optional<Boolean> enabled = settings.bool(EMAIL_ENABLED);
    if (enabled.isEmpty()) {
      violations.add("CFG-18 " + EMAIL_ENABLED + " must be set to true or false");
    }
    String captureDirectory = EMAIL + "capture.directory";
    if (settings.text(captureDirectory).isPresent()) {
      violations.add("CFG-19 " + captureDirectory + " must not be set in production");
    }
    // CFG-EMAIL-CONSOLE (Q-E01, fail closed; D-E51): since E3 an invitation reaches its invitee
    // by email only, so a console without email could invite nobody
    if (settings.isTrue(CONSOLE_ENABLED) && enabled.isPresent() && !enabled.get()) {
      violations.add("CFG-21 " + CONSOLE_ENABLED + "=true requires " + EMAIL_ENABLED + "=true");
    }
    if (!enabled.orElse(false)) {
      return;
    }
    String provider = EMAIL + "provider";
    if (!settings.text(provider).map("resend"::equalsIgnoreCase).orElse(true)) {
      violations.add("CFG-19 " + provider + " must be resend when email is enabled");
    }
    String apiKey = EMAIL + "resend.api-key";
    if (settings.text(apiKey).isEmpty()) {
      violations.add("CFG-20 " + apiKey + " must be set when email is enabled");
    }
    String baseUrl = EMAIL + "resend.base-url";
    if (!settings.text(baseUrl).map(RESEND_BASE_URL::equals).orElse(true)) {
      violations.add(
          "CFG-20 " + baseUrl + " must be " + RESEND_BASE_URL + " when email is enabled");
    }
    String fromAddress = EMAIL + "from-address";
    if (settings.text(fromAddress).isEmpty()) {
      violations.add("CFG-20 " + fromAddress + " must be set when email is enabled");
    }
    String monthlyLimit = EMAIL + "budget.monthly-limit";
    if (settings.text(monthlyLimit).filter(ProductionConfigurationGuard::isZero).isPresent()) {
      violations.add("CFG-22 " + monthlyLimit + " must be above 0 when email is enabled");
    }
    // The test-only switch (decision D-E65, review L3): an enabled instance whose loop never runs
    // would queue mail that is never sent
    String scheduling = EMAIL + "worker.scheduling-enabled";
    if (!settings.bool(scheduling).orElse(true)) {
      violations.add("CFG-20 " + scheduling + " must be true when email is enabled");
    }
  }

  /** Whether {@code value} is a whole number equal to 0 (as the integer binding reads it). */
  private static boolean isZero(String value) {
    try {
      return Integer.parseInt(value.strip()) == 0;
    } catch (NumberFormatException notAnInteger) {
      return false;
    }
  }

  private static void requireAtLeast(
      Settings settings, List<String> violations, String name, Duration minimum, String text) {
    if (settings.text(name).isEmpty()) {
      return;
    }
    Optional<Duration> value = settings.duration(name);
    if (value.isEmpty() || value.get().compareTo(minimum) < 0) {
      violations.add(
          "CFG-14 " + name + " must be at least " + text + " when the console is enabled");
    }
  }

  private static boolean isAllowedJwksUri(URI uri) {
    String scheme = scheme(uri);
    String host = uri.getHost();
    if (host == null) {
      return false;
    }
    return "https".equals(scheme) || ("http".equals(scheme) && isInternalServiceName(host));
  }

  /**
   * Whether {@code host} is a plain internal service name, the only target plain {@code http://}
   * may reach (decision D-A18): one DNS label of letters, digits and hyphens that starts with a
   * letter and does not end with a hyphen, so no dot (no public name), no IP literal (IPv4, an
   * all-digit or {@code 0x} integer form, or a bracketed IPv6 address), and not {@code localhost},
   * which inside the container is the backend itself. Any service or alias name is accepted, for
   * example {@code keycloak-edge} or {@code keycloak}.
   */
  static boolean isInternalServiceName(String host) {
    return INTERNAL_SERVICE_NAME.matcher(host).matches()
        && !"localhost".equals(host.toLowerCase(Locale.ROOT));
  }

  private static Optional<URI> uri(String value) {
    try {
      return Optional.of(new URI(value));
    } catch (URISyntaxException invalid) {
      return Optional.empty();
    }
  }

  private static String scheme(URI uri) {
    return uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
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

    /** Whether the key is bound at all, blank or with an unresolved placeholder included. */
    boolean present(String name) {
      return binder.bind(name, Bindable.of(String.class)).isBound();
    }

    Optional<Duration> duration(String name) {
      try {
        return Optional.ofNullable(binder.bind(name, Bindable.of(Duration.class)).orElse(null));
      } catch (RuntimeException invalid) {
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
