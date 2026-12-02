package com.hookrelay.delivery.application;

import com.hookrelay.delivery.domain.DeliveryPolicy;

/**
 * The single source of the limits persisted with every new delivery cycle (ADR-018): policy
 * version, attempts per cycle ({@code schedule.size() + 1}) and cycle horizon, all from {@link
 * RetryPolicyProperties}. Fan-out reads it for cycle 0 and replay for later cycles; it exists
 * whether or not the dispatcher is enabled.
 *
 * <p>A persisted cycle keeps the limits it was created with: changing the configuration affects new
 * cycles only.
 */
public class DeliveryPolicyProvider {

  private final DeliveryPolicy current;

  public DeliveryPolicyProvider(RetryPolicyProperties properties) {
    this.current =
        new DeliveryPolicy(
            properties.policyVersion(), properties.maxAttempts(), properties.cycleHorizon());
  }

  /** The policy for a cycle that starts now. */
  public DeliveryPolicy current() {
    return current;
  }
}
