package com.hookrelay.config;

import com.hookrelay.delivery.application.DeliveryMutationListener;
import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.endpoint.application.EndpointMutationListener;
import com.hookrelay.endpoint.application.NoOpEndpointMutationListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The no-op endpoint and delivery mutation listeners ({@code docs/AUTH_PLAN.md} step A.6), the
 * defaults while no other implementation exists. Their only other implementation is {@code
 * organization}'s console audit, which {@link ConsoleConfiguration} imports when {@code
 * hookrelay.console.enabled} is true; this configuration exists exactly when it is false or unset,
 * so the context always holds one listener of each type. Keyed on the property rather than on
 * {@code @ConditionalOnMissingBean}, whose outcome depends on the order in which configuration
 * classes are processed outside auto-configuration.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty(
    name = "hookrelay.console.enabled",
    havingValue = false,
    matchIfMissing = true)
public class MutationListenerDefaults {

  @Bean
  EndpointMutationListener noOpEndpointMutationListener() {
    return new NoOpEndpointMutationListener();
  }

  @Bean
  DeliveryMutationListener noOpDeliveryMutationListener() {
    return new NoOpDeliveryMutationListener();
  }
}
