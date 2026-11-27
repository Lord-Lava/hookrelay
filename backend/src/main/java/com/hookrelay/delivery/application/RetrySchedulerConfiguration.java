package com.hookrelay.delivery.application;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The retry policy beans (ADR-018), unconditional: fan-out and replay need the {@link
 * DeliveryPolicyProvider} even when the dispatcher is disabled. Both beans read the validated
 * {@link RetryPolicyProperties}, so an invalid {@code hookrelay.delivery.retry} block aborts
 * startup.
 */
@Configuration
@EnableConfigurationProperties(RetryPolicyProperties.class)
public class RetrySchedulerConfiguration {

  @Bean
  public RetryScheduler retryScheduler(RetryPolicyProperties properties) {
    return new RetryScheduler(properties);
  }

  @Bean
  public DeliveryPolicyProvider deliveryPolicyProvider(RetryPolicyProperties properties) {
    return new DeliveryPolicyProvider(properties);
  }
}
