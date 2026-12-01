package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The startup WARN of an instance that publishes but does not consume (remediation step R5.2; audit
 * M-15), in a real application context on its own database and virtual host of the shared
 * containers with the {@code test} profile. The context is started inside the test so that its
 * startup log is captured.
 */
@ExtendWith(OutputCaptureExtension.class)
class PublishOnlyInstanceWarningIntegrationTest {

  // ==================== STARTUP WARNING TESTS ====================

  @Test
  void givenOutboxEnabledAndFanoutDisabled_whenContextStarts_thenWarningLogged(
      CapturedOutput output) {
    // Given: the default deployment shape, publishing without consuming
    List<String> arguments =
        arguments("r52warn", "--hookrelay.outbox.enabled=true", "--hookrelay.fanout.enabled=false");

    // When
    try (ConfigurableApplicationContext context = start(arguments)) {
      // Then
      assertThat(context.getBean(PublishOnlyInstanceWarning.class)).isNotNull();
      assertThat(output.getOut())
          .contains("WARN")
          .contains(PublishOnlyInstanceWarning.WARNING)
          .containsOnlyOnce("this instance publishes events to RabbitMQ but does not consume");
    }
  }

  @Test
  void givenOutboxDisabled_whenContextStarts_thenNoPublishOnlyWarning(CapturedOutput output) {
    // Given: the test profile disables the outbox publisher
    List<String> arguments = arguments("r52nowarn");

    // When
    try (ConfigurableApplicationContext context = start(arguments)) {
      // Then
      assertThat(context.getBean(PublishOnlyInstanceWarning.class)).isNotNull();
      assertThat(output.getOut()).doesNotContain(PublishOnlyInstanceWarning.WARNING);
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
}
