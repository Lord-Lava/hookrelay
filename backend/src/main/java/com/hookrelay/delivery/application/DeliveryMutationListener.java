package com.hookrelay.delivery.application;

import java.util.UUID;

/**
 * What a replay tells the console ({@code docs/AUTH_PLAN.md} step A.6, Section 5.11), declared here
 * so that {@code delivery} does not depend on {@code organization}, which implements it. Without
 * the console the bean is {@link NoOpDeliveryMutationListener}.
 *
 * <p>{@code DeliveryStore.replay} calls {@link #beforeReplay} as the first statement inside the
 * replay's transaction, before the endpoint and delivery locks, and {@link #onReplayed} after the
 * replay's own audit row, only when a new cycle was opened: an idempotent repeat (ADR-020) calls
 * neither {@link #onReplayed} nor writes anything else. Both join the replay's transaction. An
 * implementation acts only for a console request; a machine replay changes nothing beyond what it
 * did before.
 */
public interface DeliveryMutationListener {

  /**
   * The first statement of a replay of a delivery of {@code projectId}, inside its transaction.
   *
   * @throws RuntimeException to refuse the replay, which then rolls back with nothing changed
   */
  void beforeReplay(UUID projectId);

  /** The replay opened cycle {@code newCycleNumber} of {@code deliveryId}. */
  void onReplayed(UUID projectId, UUID deliveryId, int newCycleNumber);
}
