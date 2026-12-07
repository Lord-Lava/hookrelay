package com.hookrelay.delivery.application;

import java.util.UUID;

/**
 * The {@link DeliveryMutationListener} while no other implementation exists (the console is
 * disabled): it does nothing, so a replay behaves exactly as it did before step A.6 of {@code
 * docs/AUTH_PLAN.md}.
 */
public final class NoOpDeliveryMutationListener implements DeliveryMutationListener {

  @Override
  public void beforeReplay(UUID projectId) {
    // Nothing to check without the console.
  }

  @Override
  public void onReplayed(UUID projectId, UUID deliveryId, int newCycleNumber) {
    // Nothing to record without the console.
  }
}
