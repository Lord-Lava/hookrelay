package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Startup behaviour of {@link ConnectionBudgetValidator} in a real application context (audit
 * M-32): each test boots the application on its own database and virtual host of the shared
 * containers with the {@code test} profile (outbox, fan-out and dispatcher off unless a test
 * enables one). Command-line arguments take precedence over {@code application-test.yml}.
 */
class ConnectionBudgetIntegrationTest {

  // ==================== STARTUP FAILURE TESTS ====================

  @Test
  void givenPoolBelowBackgroundDemandPlusWebFloor_whenContextStarts_thenStartupFails() {
    // Given: 7 scheduler threads + 4 web floor = 11 > 8
    List<String> arguments =
        arguments("r34pool8", "--spring.datasource.hikari.maximum-pool-size=8");

    // When / Then
    assertStartupFails(
        arguments,
        "spring.datasource.hikari.maximum-pool-size (DB_POOL_MAX_SIZE) is 8 but must be at least"
            + " 11");
  }

  @Test
  void givenDispatcherEnabledAndPoolBelowBudget_whenContextStarts_thenStartupFailsNamingWorkers() {
    // Given: 7 scheduler threads + min(16, 8) workers + 4 web floor = 19 > 16
    List<String> arguments =
        arguments(
            "r34pool16",
            "--spring.datasource.hikari.maximum-pool-size=16",
            "--hookrelay.delivery.dispatcher.enabled=true");

    // When / Then
    assertStartupFails(
        arguments,
        "is 16 but must be at least 19",
        "hookrelay.delivery.dispatcher.max-concurrent-claims (16;");
  }

  @Test
  void givenConsoleEnabledAndPoolFive_whenStarted_thenStartupFails() {
    // Given: retention, the outbox publisher, the dispatcher's three loops and, with the console
    // enabled, the offboarding loop of step A.7 (docs/AUTH_PLAN.md): six loops on five threads.
    // The servlet stack runs on ephemeral ports because the console's filter chain needs it; the
    // issuer is never contacted at start-up.
    List<String> arguments =
        arguments(
            "a7pool5",
            "--spring.task.scheduling.pool.size=5",
            "--hookrelay.retention.enabled=true",
            "--hookrelay.outbox.enabled=true",
            "--hookrelay.delivery.dispatcher.enabled=true",
            "--hookrelay.console.enabled=true",
            "--hookrelay.console.oidc.issuer=http://127.0.0.1:9/realms/hookrelay",
            "--hookrelay.console.oidc.jwks-uri=http://127.0.0.1:9/realms/hookrelay/certs",
            "--server.port=0",
            "--management.server.port=0");

    // When / Then
    assertStartupFails(
        WebApplicationType.SERVLET,
        arguments,
        "spring.task.scheduling.pool.size (5) is below 6, one thread per scheduled loop: retention,"
            + " outbox, dispatch, lease recovery, horizon expiry, offboarding");
  }

  @Test
  void givenEmailEnabledAndPoolFive_whenStarted_thenStartupFailsNamingTheEmailLoop() {
    // Given: retention, the outbox publisher, the dispatcher's three loops and, with transactional
    // email enabled (docs/EMAIL_PLAN.md Section 7.2), the email dispatch loop: six loops on five
    // threads. The Resend key is synthetic and never used: nothing is sent at start-up.
    List<String> arguments =
        arguments(
            "emailpool5",
            "--spring.task.scheduling.pool.size=5",
            "--hookrelay.retention.enabled=true",
            "--hookrelay.outbox.enabled=true",
            "--hookrelay.delivery.dispatcher.enabled=true",
            "--hookrelay.notification.email.enabled=true",
            "--hookrelay.notification.email.from-address=notifications@notify.example.com",
            "--hookrelay.notification.email.resend.api-key=re_synthetic_budget_test_key_unused",
            "--hookrelay.notification.email.worker.scheduling-enabled=false");

    // When / Then
    assertStartupFails(
        arguments,
        "spring.task.scheduling.pool.size (5) is below 6, one thread per scheduled loop: retention,"
            + " outbox, dispatch, lease recovery, horizon expiry, email");
  }

  // ==================== STARTUP SUCCESS TESTS ====================

  @Test
  void givenPoolExactlyAtBudget_whenContextStarts_thenStartsWithValidator() {
    // Given: 7 scheduler threads + 4 web floor = 11
    List<String> arguments =
        arguments("r34pool11", "--spring.datasource.hikari.maximum-pool-size=11");

    // When
    try (ConfigurableApplicationContext context = start(arguments)) {
      // Then
      assertThat(context.getBeansOfType(ConnectionBudgetValidator.class)).hasSize(1);
    }
  }

  // ==================== HELPERS ====================

  private static List<String> arguments(String prefix, String... overrides) {
    IsolatedDatabase database = SharedContainers.newDatabase(prefix);
    String virtualHost = SharedContainers.newVhost(prefix);
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    List<String> arguments = new ArrayList<>();
    arguments.add("--spring.profiles.active=test");
    arguments.add("--spring.datasource.url=" + database.jdbcUrl());
    arguments.add("--spring.datasource.username=" + database.username());
    arguments.add("--spring.datasource.password=" + database.password());
    arguments.add("--spring.rabbitmq.host=" + broker.getHost());
    arguments.add("--spring.rabbitmq.port=" + broker.getAmqpPort());
    arguments.add("--spring.rabbitmq.username=" + broker.getAdminUsername());
    arguments.add("--spring.rabbitmq.password=" + broker.getAdminPassword());
    arguments.add("--spring.rabbitmq.virtual-host=" + virtualHost);
    arguments.addAll(List.of(overrides));
    return arguments;
  }

  private static ConfigurableApplicationContext start(List<String> arguments) {
    return start(WebApplicationType.NONE, arguments);
  }

  private static ConfigurableApplicationContext start(
      WebApplicationType type, List<String> arguments) {
    return new SpringApplicationBuilder(HookRelayApplication.class)
        .web(type)
        .run(arguments.toArray(String[]::new));
  }

  private static void assertStartupFails(List<String> arguments, String... messageParts) {
    assertStartupFails(WebApplicationType.NONE, arguments, messageParts);
  }

  private static void assertStartupFails(
      WebApplicationType type, List<String> arguments, String... messageParts) {
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();
    try {
      assertThatThrownBy(() -> started.set(start(type, arguments)))
          .rootCause()
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContainingAll(messageParts);
      assertThat(started.get()).isNull();
    } finally {
      ConfigurableApplicationContext unexpected = started.get();
      if (unexpected != null) {
        unexpected.close();
      }
    }
  }
}
