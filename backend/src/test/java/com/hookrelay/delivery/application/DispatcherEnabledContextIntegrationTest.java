package com.hookrelay.delivery.application;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.signing.HmacSha256WebhookSigner;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.retention.RetentionJob;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * First Spring context that boots with {@code hookrelay.delivery.dispatcher.enabled=true} (audit
 * H-01, L-15, M-03 startup part). It asserts wiring only, not delivery, so it runs in the default
 * {@code test} task. Infrastructure and the dispatcher, fan-out and outbox-scheduling flags come
 * from {@link AbstractDispatcherEnabledIntegrationTest}; the synthetic signing key comes from
 * {@code application-test.yml}.
 */
class DispatcherEnabledContextIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  /** The retention loop is the fifth; its first run lies beyond the class's lifetime. */
  @DynamicPropertySource
  static void retentionLoop(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.retention.enabled", () -> "true");
    registry.add("hookrelay.retention.initial-delay", () -> "1h");
  }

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
  void givenDispatcherEnabled_whenContextStarts_thenSchedulerHasSevenHookrelaySchedThreads()
      throws Exception {
    // Given: five scheduled loops (outbox publisher, dispatch poll, lease recovery, horizon
    // expiry and, enabled for this class, retention; remediation step R5.2, ruling X-16) on a
    // pool of seven, whose sixth thread serves the offboarding loop of a console-enabled instance
    // (step A.7 of docs/AUTH_PLAN.md) and whose seventh the email dispatch loop of an instance
    // with email enabled (docs/EMAIL_PLAN.md Section 7.2; both are disabled here)
    ThreadPoolTaskScheduler scheduler = context.getBean(ThreadPoolTaskScheduler.class);

    // When: one more task
    String loopThread = scheduler.submit(() -> Thread.currentThread().getName()).get(5, SECONDS);

    // Then
    assertThat(context.getBeansOfType(RetentionJob.class)).hasSize(1);
    assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(7);
    Poll.untilEquals(
        Duration.ofSeconds(5),
        Duration.ofMillis(50),
        // A ScheduledThreadPoolExecutor starts a core thread whenever a task is queued while it
        // has fewer than its core size, each periodic re-run included, so the pool fills to its
        // core size and never beyond it
        "scheduler threads started up to the pool's core size",
        7,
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

  @ParameterizedTest(name = "lease {0} with a {1} ms pool wait")
  @CsvSource({
    // the attempt budget alone (3 s + 3 s + 10 s + 5 s = 21 s): every claim would be handed back
    "21s, 2000, PT2S, PT29S",
    // a longer pool wait from spring.datasource.hikari.connection-timeout widens the margin
    "32s, 3000, PT3S, PT33S"
  })
  void givenLeaseBelowAttemptBudgetPlusPreparationMargin_whenContextStarts_thenFailsFast(
      String lease, int connectionTimeoutMs, String poolWait, String minimumLease) {
    // Given: the default transport bounds and the pool wait of the running Hikari pool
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
      "--spring.datasource.hikari.connection-timeout=" + connectionTimeoutMs,
      "--hookrelay.delivery.dispatcher.lease-duration=" + lease
    };
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(HookRelayApplication.class).web(WebApplicationType.NONE);
    AtomicReference<ConfigurableApplicationContext> started = new AtomicReference<>();

    try {
      // When / Then
      assertThatThrownBy(() -> started.set(application.run(arguments)))
          .rootCause()
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("hookrelay.delivery.transport.connect-timeout (PT3S)")
          .hasMessageContaining(
              "spring.datasource.hikari.connection-timeout (" + poolWait + ")) = " + minimumLease)
          .hasMessageContaining(
              "hookrelay.delivery.dispatcher.lease-duration ("
                  + Duration.parse("PT" + lease.toUpperCase())
                  + ")");
      assertThat(started.get()).isNull();
    } finally {
      ConfigurableApplicationContext unexpected = started.get();
      if (unexpected != null) {
        unexpected.close();
      }
    }
  }
}
