package com.hookrelay.endpoint.application;

import java.util.UUID;

/**
 * What an endpoint mutation needs from the delivery engine, declared here so that the {@code
 * endpoint} package does not depend on {@code delivery} (AGENTS.md section 6, ruling X-09). The
 * delivery package implements it.
 *
 * <p>Every method joins the caller's transaction and throws {@link IllegalStateException} when none
 * is active (audit L-23): the lock and the rows they change must commit or roll back together with
 * the endpoint update. Callers keep the canonical lock order (ADR-017): {@link
 * #lockDispatchControl} before the {@code endpoints} row, {@link #retargetNonTerminalDeliveries}
 * and {@link #cancelQueuedDeliveries} after it.
 */
public interface EndpointDeliveryHooks {

  /**
   * Locks the endpoint's {@code endpoint_dispatch_controls} row {@code FOR UPDATE} until the
   * caller's transaction ends, creating the row first when it is missing. While the row is held, no
   * claim takes the endpoint's deliveries (claims skip a held row). Takes no lock when the endpoint
   * does not exist in {@code projectId}.
   */
  void lockDispatchControl(UUID projectId, UUID endpointId);

  /**
   * Points the endpoint's non-terminal deliveries ({@code PENDING}, {@code RETRY_SCHEDULED} and
   * {@code IN_PROGRESS}) at {@code canonicalUrl}, in bounded batches that skip rows another
   * transaction holds. Status, lease, budget and attempt columns are never touched. Rows skipped or
   * beyond the per-call bound are retargeted later by the delivery engine's reconciliation
   * (ADR-019).
   *
   * @return the number of deliveries retargeted by this call
   */
  int retargetNonTerminalDeliveries(UUID projectId, UUID endpointId, String canonicalUrl);

  /**
   * Cancels the queued deliveries ({@code PENDING} and {@code RETRY_SCHEDULED}) of an endpoint that
   * the caller's transaction has soft-deleted, with the reason {@code ENDPOINT_DELETED} and their
   * current cycles closed, in bounded batches that skip rows another transaction holds. An {@code
   * IN_PROGRESS} delivery and its {@code STARTED} attempt are never touched: the attempt records
   * its real result, after which the delivery ends {@code DELIVERED} or {@code CANCELLED}. Rows
   * skipped or beyond the per-call bound are cancelled later by the delivery engine's
   * deleted-endpoint sweep (ADR-019).
   *
   * @return the number of deliveries cancelled by this call
   */
  int cancelQueuedDeliveries(UUID projectId, UUID endpointId);
}
