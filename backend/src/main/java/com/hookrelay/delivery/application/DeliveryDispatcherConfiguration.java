package com.hookrelay.delivery.application;

import com.hookrelay.delivery.signing.HmacSha256WebhookSigner;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.security.SigningSecretService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Configuration for the delivery dispatcher, active only when {@code
 * hookrelay.delivery.dispatcher.enabled=true}.
 *
 * <p>{@code DeliveryStore}, {@code DeliveryDispatcher}, {@code DeliveryWorker} and {@code
 * DispatchControlService} are component-scanned (each has exactly one bean definition); this class
 * only adds the beans that have no stereotype: the {@link WebhookSigner} (kept framework-free so it
 * can be constructed directly) and the {@link DeliveryDispatcherStartupValidator}, which aborts
 * startup when no signing encryption key is configured. Scheduling is enabled once on {@code
 * HookRelayApplication}.
 */
@Configuration
@EnableConfigurationProperties(DeliveryDispatcherProperties.class)
@EnableTransactionManagement
@ConditionalOnProperty(name = "hookrelay.delivery.dispatcher.enabled", havingValue = "true")
public class DeliveryDispatcherConfiguration {

  @Bean
  public WebhookSigner webhookSigner() {
    return new HmacSha256WebhookSigner();
  }

  @Bean
  public DeliveryDispatcherStartupValidator deliveryDispatcherStartupValidator(
      SigningSecretService signingSecretService) {
    return new DeliveryDispatcherStartupValidator(signingSecretService);
  }
}
