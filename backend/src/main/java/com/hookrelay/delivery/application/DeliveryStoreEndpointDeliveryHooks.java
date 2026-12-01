package com.hookrelay.delivery.application;

import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.endpoint.application.EndpointDeliveryHooks;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The delivery engine's side of an endpoint mutation (ADR-019), backed by {@link DeliveryStore}.
 * Unconditional, like the store: endpoint URL changes retarget queued work whether or not this
 * instance runs the dispatcher. Both operations join the caller's transaction and refuse to run
 * without one (audit L-23).
 */
@Component
public class DeliveryStoreEndpointDeliveryHooks implements EndpointDeliveryHooks {

  private final DeliveryStore deliveryStore;

  public DeliveryStoreEndpointDeliveryHooks(DeliveryStore deliveryStore) {
    this.deliveryStore = deliveryStore;
  }

  @Override
  public void lockDispatchControl(UUID projectId, UUID endpointId) {
    requireActiveTransaction();
    deliveryStore.lockEndpointDispatchControl(projectId, endpointId);
  }

  @Override
  public int retargetNonTerminalDeliveries(UUID projectId, UUID endpointId, String canonicalUrl) {
    requireActiveTransaction();
    return deliveryStore.retargetNonTerminalDeliveries(projectId, endpointId, canonicalUrl).rows();
  }

  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Endpoint delivery hooks must run inside the endpoint mutation's transaction");
    }
  }
}
