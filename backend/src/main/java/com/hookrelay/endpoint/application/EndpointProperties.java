package com.hookrelay.endpoint.application;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Endpoint limits ({@code hookrelay.endpoints.*}; audit M-26). A null value takes the default
 * shown; an invalid value or an unknown key under the prefix fails startup.
 *
 * @param maxSubscriptionsPerEndpoint most active (not soft-deleted) subscriptions one endpoint may
 *     have (default 100, approved 2026-12-02), 1 to {@value #MAX_SUBSCRIPTIONS_PER_ENDPOINT}; one
 *     more is refused with {@code 409}
 */
@ConfigurationProperties(prefix = "hookrelay.endpoints", ignoreUnknownFields = false)
public record EndpointProperties(Integer maxSubscriptionsPerEndpoint) {

  /** Largest {@code max-subscriptions-per-endpoint}. */
  public static final int MAX_SUBSCRIPTIONS_PER_ENDPOINT = 1000;

  public EndpointProperties {
    maxSubscriptionsPerEndpoint =
        maxSubscriptionsPerEndpoint == null ? 100 : maxSubscriptionsPerEndpoint;
    if (maxSubscriptionsPerEndpoint < 1
        || maxSubscriptionsPerEndpoint > MAX_SUBSCRIPTIONS_PER_ENDPOINT) {
      throw new IllegalArgumentException(
          "hookrelay.endpoints.max-subscriptions-per-endpoint must be from 1 to "
              + MAX_SUBSCRIPTIONS_PER_ENDPOINT);
    }
  }

  /** The defaults of every setting. */
  public static EndpointProperties defaults() {
    return new EndpointProperties(null);
  }
}
