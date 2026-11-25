package com.hookrelay.delivery.application;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.signing.HmacSha256WebhookSigner;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * First Spring context that boots with {@code hookrelay.delivery.dispatcher.enabled=true} (audit
 * H-01, L-15, M-03 startup part). It asserts wiring only, not delivery, so it runs in the default
 * {@code test} task. Infrastructure and the dispatcher, fan-out and outbox-scheduling flags come
 * from {@link AbstractDispatcherEnabledIntegrationTest}; the synthetic signing key comes from
 * {@code application-test.yml}.
 */
class DispatcherEnabledContextIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  @Autowired private ConfigurableApplicationContext context;

  // ==================== WIRING TESTS ====================

  @Test
  void
      givenDispatcherEnabledAndSigningKeyConfigured_whenContextStarts_thenDispatcherWorkerSignerAndValidatorBeansExist() {
    // Given: dispatcher enabled by the base class, signing key from application-test.yml

    // When: the context has started

    // Then
    assertThat(context.getBean(DeliveryDispatcher.class)).isNotNull();
    assertThat(context.getBean(DeliveryWorker.class)).isNotNull();
    assertThat(context.getBean(WebhookSigner.class)).isInstanceOf(HmacSha256WebhookSigner.class);
    assertThat(context.getBean(DeliveryDispatcherStartupValidator.class)).isNotNull();
  }

  @Test
  void givenDispatcherEnabled_whenContextStarts_thenExactlyOneBeanDefinitionPerDeliveryComponent() {
    // Given: dispatcher enabled by the base class

    // When: the context has started

    // Then
    assertThat(context.getBeanNamesForType(DeliveryStore.class)).containsExactly("deliveryStore");
    assertThat(context.getBeanNamesForType(DeliveryWorker.class)).hasSize(1);
    assertThat(context.getBeanNamesForType(DeliveryDispatcher.class)).hasSize(1);
    assertThat(context.getBeanNamesForType(DispatchControlService.class)).hasSize(1);
    assertThat(context.getBeanNamesForType(WebhookSigner.class)).hasSize(1);
    // A scanned definition carries the class name; a @Bean factory-method definition does not.
    assertThat(context.getBeanFactory().getBeanDefinition("deliveryStore").getBeanClassName())
        .isEqualTo("com.hookrelay.delivery.repository.DeliveryStore");
  }

  // ==================== EXECUTION MODEL TESTS ====================

  @Test
  void givenDispatcherEnabled_whenContextStarts_thenSchedulerHasFourHookrelaySchedThreads()
      throws Exception {
    // Given: four scheduled loops (outbox publisher, dispatch poll, lease recovery, horizon)
    ThreadPoolTaskScheduler scheduler = context.getBean(ThreadPoolTaskScheduler.class);

    // When
    String loopThread = scheduler.submit(() -> Thread.currentThread().getName()).get(5, SECONDS);

    // Then
    assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(4);
    Poll.untilEquals(
        Duration.ofSeconds(5),
        Duration.ofMillis(50),
        "scheduler threads started for the four loops",
        4,
        scheduler::getPoolSize);
    assertThat(scheduler.getThreadNamePrefix()).isEqualTo("hookrelay-sched-");
    assertThat(loopThread).startsWith("hookrelay-sched-");
  }

  @Test
  void givenDispatcherEnabled_whenContextStarts_thenWorkerPoolIsBoundedAndQualifiedOnly() {
    // Given / When: the context has started

    // Then: one platform thread per claim, a hand-off queue of the same size, abort on overflow
    ThreadPoolExecutor workers =
        context.getBean(DeliveryDispatcherConfiguration.WORKER_EXECUTOR, ThreadPoolExecutor.class);
    assertThat(workers.getCorePoolSize()).isEqualTo(16);
    assertThat(workers.getMaximumPoolSize()).isEqualTo(16);
    assertThat(workers.getQueue().remainingCapacity() + workers.getQueue().size()).isEqualTo(16);
    assertThat(workers.getRejectedExecutionHandler())
        .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
    // Then: the pool does not displace Boot's application executor (a non-default candidate)
    assertThat(
            context
                .getBeanFactory()
                .getBeanDefinition(DeliveryDispatcherConfiguration.WORKER_EXECUTOR))
        .satisfies(definition ->
            assertThat(((AbstractBeanDefinition) definition).isDefaultCandidate()).isFalse());
    assertThat(context.containsBean("applicationTaskExecutor")).isTrue();
    assertThat(context.getBean(DeliveryTimingInvariants.class)).isNotNull();
    assertThat(context.getBean(DeliveryDispatcher.class).isRunning()).isTrue();
  }

  // ==================== FAIL-FAST TESTS ====================

  @Test
  void
      givenDispatcherEnabledWithoutSigningKey_whenContextStarts_thenStartupFailsNamingTheSigningKey() {
    // Given: command-line arguments take precedence over application-test.yml, so the blank key
    // cannot be re-supplied by the test profile
    IsolatedDatabase database = SharedContainers.newDatabase("r11nokey");
    String virtualHost = SharedContainers.newVhost("r11nokey");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String[] arguments = {
      "--spring.profiles.active=test",
      "--spring.datasource.url=" + database.jdbcUrl(),
      "--spring.datasource.username=" + database.username(),
      "--spring.datasource.password=" + database.password(),
      "--spring.rabbitmq.host=" + broker.getHost(),
      "--spring.rabbitmq.port=" + broker.getAmqpPort(),
      "--spring.rabbitmq.username=" + broker.getAdminUsername(),
      "--spring.rabbitmq.password=" + broker.getAdminPassword(),
      "--spring.rabbitmq.virtual-host=" + virtualHost,
      "--hookrelay.outbox.enabled=false",
      "--hookrelay.fanout.enabled=false",
      "--hookrelay.delivery.dispatcher.enabled=true",
      "--hookrelay.signing.encryption-key="
    };
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(HookRelayApplication.class).web(WebApplicationType.NONE);
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();

    try {
      // When / Then
      assertThatThrownBy(() -> started.set(application.run(arguments)))
          .rootCause()
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("hookrelay.signing.encryption-key");
      assertThat(started.get()).isNull();
    } finally {
      ConfigurableApplicationContext unexpected = started.get();
      if (unexpected != null) {
        unexpected.close();
      }
    }
  }

  @Test
  void givenInvalidTiming_whenContextStarts_thenFailsFast() {
    // Given: 3 s connect + 3 s handshake + 10 s total + 5 s margin = 21 s, lease only 20 s
    IsolatedDatabase database = SharedContainers.newDatabase("r31timing");
    String virtualHost = SharedContainers.newVhost("r31timing");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String[] arguments = {
      "--spring.profiles.active=test",
      "--spring.datasource.url=" + database.jdbcUrl(),
      "--spring.datasource.username=" + database.username(),
      "--spring.datasource.password=" + database.password(),
      "--spring.rabbitmq.host=" + broker.getHost(),
      "--spring.rabbitmq.port=" + broker.getAmqpPort(),
      "--spring.rabbitmq.username=" + broker.getAdminUsername(),
      "--spring.rabbitmq.password=" + broker.getAdminPassword(),
      "--spring.rabbitmq.virtual-host=" + virtualHost,
      "--hookrelay.outbox.enabled=false",
      "--hookrelay.fanout.enabled=false",
      "--hookrelay.delivery.dispatcher.enabled=true",
      "--hookrelay.delivery.dispatcher.lease-duration=20s"
    };
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(HookRelayApplication.class).web(WebApplicationType.NONE);
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();

    try {
      // When / Then
      assertThatThrownBy(() -> started.set(application.run(arguments)))
          .rootCause()
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("hookrelay.delivery.dispatcher.lease-duration (PT20S)")
          .hasMessageContaining("hookrelay.delivery.transport.connect-timeout (PT3S)");
      assertThat(started.get()).isNull();
    } finally {
      ConfigurableApplicationContext unexpected = started.get();
      if (unexpected != null) {
        unexpected.close();
      }
    }
  }
}
