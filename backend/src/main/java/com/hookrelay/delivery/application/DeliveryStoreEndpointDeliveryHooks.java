package com.hookrelay.delivery.application;

import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.endpoint.application.EndpointDeliveryHooks;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The delivery engine's side of an endpoint mutation (ADR-019), backed by {@link DeliveryStore}.
 * Unconditional, like the store: endpoint URL changes retarget and deletions cancel queued work
 * whether or not this instance runs the dispatcher. Every operation joins the caller's transaction
 * and refuses to run without one (audit L-23).
 */
@Component
public class DeliveryStoreEndpointDeliveryHooks implements EndpointDeliveryHooks {

  private final DeliveryStore deliveryStore;
  private final int maxCancelBatches;

  /** The production hooks: one deletion runs at most {@value DeliveryStore#MAX_CANCEL_BATCHES}. */
  @Autowired
  public DeliveryStoreEndpointDeliveryHooks(DeliveryStore deliveryStore) {
    this(deliveryStore, DeliveryStore.MAX_CANCEL_BATCHES);
  }

  /**
   * Hooks whose deletions run at most {@code maxCancelBatches} cancellation statements, so that a
   * test can prove the deleted-endpoint sweep cancels what a deletion leaves.
   *
   * @param maxCancelBatches 1 to {@value DeliveryStore#MAX_CANCEL_BATCHES}
   */
  public DeliveryStoreEndpointDeliveryHooks(DeliveryStore deliveryStore, int maxCancelBatches) {
    if (maxCancelBatches < 1 || maxCancelBatches > DeliveryStore.MAX_CANCEL_BATCHES)
      throw new IllegalArgumentException("Invalid cancellation bound");
    this.deliveryStore = deliveryStore;
    this.maxCancelBatches = maxCancelBatches;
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

  @Override
  public int cancelQueuedDeliveries(UUID projectId, UUID endpointId) {
    requireActiveTransaction();
    return deliveryStore
        .cancelQueuedDeliveriesForEndpoint(
            projectId, endpointId, DeliveryErrorCodes.ENDPOINT_DELETED, maxCancelBatches)
        .rows();
  }

  private static void requireActiveTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Endpoint delivery hooks must run inside the endpoint mutation's transaction");
    }
  }
}
