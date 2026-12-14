package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.testsupport.containers.BrokerUser;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.filter.ForwardedHeaderFilter;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The {@code prod} profile on real PostgreSQL and RabbitMQ (remediation step R8.1, audit M-03).
 * Each test boots {@link HookRelayApplication} with only the {@code prod} profile (no {@code test}
 * profile, so {@code application-test.yml} is not loaded) on its own database, virtual host and
 * broker user; every setting the profile requires is passed as a command-line argument.
 */
class ProdProfileStartupIntegrationTest {

  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

  // ==================== STARTUP FAILURE TESTS ====================

  @Test
  void givenProdProfileWithoutSigningKey_whenApplicationStarts_thenFailsBeforeFlywayRuns()
      throws SQLException {
    // Given: complete production settings except hookrelay.signing.encryption-key
    IsolatedDatabase database = SharedContainers.newDatabase("prodnokey");
    List<String> arguments = productionArguments(database, "prodnokey");
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();

    // When
    Throwable failure = catchThrowable(() -> started.set(start(arguments)));

    // Then: the guard's exception is in the cause chain and no context was created
    try {
      assertThat(started.get()).isNull();
      assertThat(causalChain(failure))
          .anySatisfy(cause ->
              assertThat(cause)
                  .isInstanceOf(IllegalStateException.class)
                  .hasMessageContaining("CFG-02 hookrelay.signing.encryption-key"));
    } finally {
      ConfigurableApplicationContext unexpected = started.get();
      if (unexpected != null) {
        unexpected.close();
      }
    }

    // Then: the guard ran before Flyway, so the database is still empty
    assertThat(flywayHistoryTable(database)).isNull();
  }

  // ==================== STARTUP SUCCESS TESTS ====================

  @Test
  void givenProdProfileWithCompleteConfiguration_whenApplicationStarts_thenReadyAndUnseeded()
      throws Exception {
    // Given
    IsolatedDatabase database = SharedContainers.newDatabase("prodfull");
    List<String> arguments = productionArguments(database, "prodfull");
    arguments.add("--hookrelay.signing.encryption-key=" + randomEncryptionKey());

    // When
    try (ConfigurableApplicationContext context = start(arguments);
        HttpClient client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
      // Then: readiness is UP on the management port, without health details (prod override)
      String managementPort = context.getEnvironment().getProperty("local.management.port");
      HttpResponse<String> readiness =
          client.send(
              HttpRequest.newBuilder(
                      URI.create(
                          "http://127.0.0.1:" + managementPort + "/actuator/health/readiness"))
                  .timeout(HTTP_TIMEOUT)
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(readiness.statusCode()).isEqualTo(200);
      assertThat(readiness.body()).contains("\"UP\"").doesNotContain("\"details\"");

      // Then: the local seed did not run
      assertThat(countRows(database, "SELECT count(*) FROM api_keys WHERE key_prefix='localdev'"))
          .isZero();

      // Then: forwarded headers are honoured, and a forged prefix does not open admission
      assertThat(context.getBeansOfType(FilterRegistrationBean.class).values())
          .anySatisfy(registration ->
              assertThat(registration.getFilter()).isInstanceOf(ForwardedHeaderFilter.class));
      String serverPort = context.getEnvironment().getProperty("local.server.port");
      HttpResponse<String> unauthenticated =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + serverPort + "/v1/endpoints"))
                  .timeout(HTTP_TIMEOUT)
                  .header("X-Forwarded-Prefix", "/actuator")
                  .header("X-Forwarded-Host", "attacker.example")
                  .header("X-Forwarded-Proto", "https")
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertThat(unauthenticated.statusCode()).isEqualTo(401);
    }
  }

  // ==================== HELPERS ====================

  /**
   * Every setting the {@code prod} profile requires, except the signing key: the database, a
   * virtual host with its own (non-default) broker user, random listener ports and an explicit
   * decision for the four switches that {@code application-prod.yml} leaves unresolved (the two
   * operator switches, from step A.2 of {@code docs/AUTH_PLAN.md} the console API and, from {@code
   * docs/EMAIL_PLAN.md} E2, transactional email).
   */
  private static List<String> productionArguments(IsolatedDatabase database, String prefix) {
    String virtualHost = SharedContainers.newVhost(prefix);
    BrokerUser brokerUser = SharedContainers.newUser(prefix, virtualHost);
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    List<String> arguments = new ArrayList<>();
    arguments.add("--spring.datasource.url=" + database.jdbcUrl());
    arguments.add("--spring.datasource.username=" + database.username());
    arguments.add("--spring.datasource.password=" + database.password());
    arguments.add("--spring.rabbitmq.host=" + broker.getHost());
    arguments.add("--spring.rabbitmq.port=" + broker.getAmqpPort());
    arguments.add("--spring.rabbitmq.username=" + brokerUser.username());
    arguments.add("--spring.rabbitmq.password=" + brokerUser.password());
    arguments.add("--spring.rabbitmq.virtual-host=" + virtualHost);
    arguments.add("--server.port=0");
    arguments.add("--management.server.port=0");
    arguments.add("--FANOUT_ENABLED=false");
    arguments.add("--DELIVERY_DISPATCHER_ENABLED=false");
    arguments.add("--HOOKRELAY_CONSOLE_ENABLED=false");
    arguments.add("--HOOKRELAY_EMAIL_ENABLED=false");
    return arguments;
  }

  private static ConfigurableApplicationContext start(List<String> arguments) {
    return new SpringApplicationBuilder(HookRelayApplication.class)
        .profiles("prod")
        .run(arguments.toArray(String[]::new));
  }

  private static List<Throwable> causalChain(Throwable failure) {
    List<Throwable> chain = new ArrayList<>();
    Throwable cause = failure;
    while (cause != null && !chain.contains(cause)) {
      chain.add(cause);
      cause = cause.getCause();
    }
    return chain;
  }

  private static String randomEncryptionKey() {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    return Base64.getEncoder().encodeToString(key);
  }

  private static String flywayHistoryTable(IsolatedDatabase database) throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
        Statement statement = connection.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT to_regclass('flyway_schema_history')::text")) {
      result.next();
      return result.getString(1);
    }
  }

  private static long countRows(IsolatedDatabase database, String sql) throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
        Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getLong(1);
    }
  }
}
