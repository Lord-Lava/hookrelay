package com.hookrelay.config;

import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.outbox.OutboxProperties;
import com.hookrelay.retention.RetentionJob;
import com.hookrelay.retention.RetentionProperties;
import com.hookrelay.retention.RetentionStore;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds and validates {@code hookrelay.retention.*} in every context, also when the job is
 * disabled, so an invalid retention setting always fails startup; creates the {@link RetentionJob}
 * only when {@code hookrelay.retention.enabled=true}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RetentionProperties.class)
public class RetentionConfiguration {

  /**
   * The retention job. One scheduler thread per scheduled loop (ADR-017): startup fails when {@code
   * spring.task.scheduling.pool.size} is below the loops this instance runs, so a long purge never
   * delays the outbox publisher or the dispatcher.
   */
  @Bean
  @ConditionalOnProperty(prefix = "hookrelay.retention", name = "enabled", havingValue = "true")
  RetentionJob retentionJob(
      RetentionStore store,
      RetentionProperties properties,
      MeterRegistry meterRegistry,
      TaskSchedulingProperties scheduling,
      OutboxProperties outbox,
      ObjectProvider<DeliveryDispatcherProperties> dispatcher,
      ObjectProvider<ConsoleProperties> console) {
    DeliveryDispatcherProperties dispatcherProperties = dispatcher.getIfAvailable();
    ConsoleProperties consoleProperties = console.getIfAvailable();
    SchedulerLoops.require(
        scheduling.getPool().getSize(),
        true,
        outbox.enabled(),
        dispatcherProperties != null && dispatcherProperties.enabled(),
        consoleProperties != null && consoleProperties.enabled());
    return new RetentionJob(store, properties, meterRegistry);
  }

  /**
   * Fails when {@code poolSize} is below the retention loop plus the outbox publisher's loop (when
   * enabled) plus the dispatcher's {@value SchedulerLoops#DISPATCHER_LOOPS} loops (when enabled);
   * the job's bean adds the offboarding loop of a console-enabled instance ({@link
   * SchedulerLoops}).
   */
  static void requireSchedulerThreads(
      int poolSize, boolean outboxEnabled, boolean dispatcherEnabled) {
    SchedulerLoops.require(poolSize, true, outboxEnabled, dispatcherEnabled, false);
  }
}
