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
    // Given: 5 scheduler threads + 4 web floor = 9 > 8
    List<String> arguments =
        arguments("r34pool8", "--spring.datasource.hikari.maximum-pool-size=8");

    // When / Then
    assertStartupFails(
        arguments,
        "spring.datasource.hikari.maximum-pool-size (DB_POOL_MAX_SIZE) is 8 but must be at least 9");
  }

  @Test
  void givenDispatcherEnabledAndPoolBelowBudget_whenContextStarts_thenStartupFailsNamingWorkers() {
    // Given: 5 scheduler threads + min(16, 8) workers + 4 web floor = 17 > 16
    List<String> arguments =
        arguments(
            "r34pool16",
            "--spring.datasource.hikari.maximum-pool-size=16",
            "--hookrelay.delivery.dispatcher.enabled=true");

    // When / Then
    assertStartupFails(
        arguments,
        "is 16 but must be at least 17",
        "hookrelay.delivery.dispatcher.max-concurrent-claims (16;");
  }

  // ==================== STARTUP SUCCESS TESTS ====================

  @Test
  void givenPoolExactlyAtBudget_whenContextStarts_thenStartsWithValidator() {
    // Given
    // Given: 5 scheduler threads + 4 web floor = 9
    List<String> arguments =
        arguments("r34pool9", "--spring.datasource.hikari.maximum-pool-size=9");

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
    return new SpringApplicationBuilder(HookRelayApplication.class)
        .web(WebApplicationType.NONE)
        .run(arguments.toArray(String[]::new));
  }

  private static void assertStartupFails(List<String> arguments, String... messageParts) {
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();
    try {
      assertThatThrownBy(() -> started.set(start(arguments)))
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
