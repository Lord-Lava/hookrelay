package com.hookrelay.delivery.application;

import com.hookrelay.auth.Actor;
import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryPolicy;
import com.hookrelay.delivery.domain.ReplayResult;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.endpoint.application.EndpointNotFoundException;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manual replay of a dead-lettered delivery (ADR-020): opens a new cycle with the current retry
 * policy and the endpoint's current URL, keeping every earlier cycle and attempt. The dispatcher
 * claims the delivery like any other due work; this service makes no network call.
 *
 * <p>Order of a request: read-only preflight outside the write transaction (the delivery exists in
 * the project, its endpoint is not deleted and is enabled, its signing secret decrypts); then the
 * project's replay quota; then one transaction in {@link DeliveryStore#replay} that decides between
 * a new cycle, an idempotent repeat and a key conflict under the delivery row lock.
 *
 * <p>The request fingerprint is the SHA-256 of {@code "replay\n" + projectId + "\n" + deliveryId +
 * "\n" + reason} over the effective reason, so the same {@code Idempotency-Key} with the same
 * reason is a repeat and with another reason a conflict.
 */
@Service
public class DeliveryReplayService {

  private final DeliveryStore deliveryStore;
  private final EndpointService endpointService;
  private final ReplayAdmissionLimiter replayLimiter;
  private final DeliveryPolicyProvider policyProvider;
  private final TransactionTemplate transactions;

  public DeliveryReplayService(
      DeliveryStore deliveryStore,
      EndpointService endpointService,
      ReplayAdmissionLimiter replayLimiter,
      DeliveryPolicyProvider policyProvider,
      TransactionTemplate transactions) {
    this.deliveryStore = deliveryStore;
    this.endpointService = endpointService;
    this.replayLimiter = replayLimiter;
    this.policyProvider = policyProvider;
    this.transactions = transactions;
  }

  /**
   * Replays {@code deliveryId} of {@code projectId}.
   *
   * @param actor who replays (the request's API key or console user), recorded on the cycle and the
   *     audit row
   * @param replayKey the validated {@code Idempotency-Key}
   * @param reason the effective reason (the client's, or the default when it sent none)
   * @return the new cycle ({@code replayed = true}) or, for an idempotent repeat, the cycle the
   *     first request opened ({@code replayed = false})
   * @throws DeliveryNotFoundException unknown delivery, other project's delivery, deleted endpoint
   * @throws EndpointDisabledException the endpoint is disabled
   * @throws InvalidDeliveryStateException not dead-lettered, retention expired, URL too long
   * @throws ReplayKeyConflictException the key was used for this delivery with another reason
   * @throws ReplayRateLimitedException the project's replay quota is used for this window
   */
  public ReplayResult replay(
      UUID projectId, UUID deliveryId, Actor actor, String replayKey, String reason) {
    Objects.requireNonNull(projectId, "projectId");
    Objects.requireNonNull(deliveryId, "deliveryId");
    Objects.requireNonNull(actor, "actor");
    Objects.requireNonNull(replayKey, "replayKey");
    Objects.requireNonNull(reason, "reason");
    preflight(projectId, deliveryId);
    int retryAfter = replayLimiter.acquire(projectId);
    if (retryAfter > 0) throw new ReplayRateLimitedException(retryAfter);
    String fingerprint = fingerprint(projectId, deliveryId, reason);
    DeliveryPolicy policy = policyProvider.current();
    try {
      return transactions.execute(tx ->
          deliveryStore.replay(
              projectId, deliveryId, actor, replayKey, fingerprint, reason, policy));
    } catch (DataIntegrityViolationException violation) {
      // Unreachable while the key lookup runs under the delivery row lock; kept for a path that
      // bypassed it. The transaction has rolled back, so this is a fresh statement.
      return deliveryStore
          .findReplay(projectId, deliveryId, replayKey, fingerprint)
          .orElseThrow(() -> violation);
    }
  }

  /** The request fingerprint of a replay, 64 lowercase hex characters. */
  static String fingerprint(UUID projectId, UUID deliveryId, String reason) {
    return ApiKeyAuthService.sha256("replay\n" + projectId + "\n" + deliveryId + "\n" + reason);
  }

  /**
   * Read-only eligibility checks before any write and before the quota is charged. The signing
   * secret is decrypted here, outside the database transaction, and discarded: a replay must not
   * queue work that the worker could not sign. The endpoint is read twice (the row, then its
   * secret) without a lock, so a deletion can commit between the reads; either read finding the
   * endpoint gone answers "delivery not found", the documented 404.
   */
  private void preflight(UUID projectId, UUID deliveryId) {
    Delivery delivery =
        deliveryStore.find(projectId, deliveryId).orElseThrow(DeliveryNotFoundException::new);
    try {
      WebhookEndpoint endpoint = endpointService.getEndpoint(delivery.endpointId(), projectId);
      if (!endpoint.enabled()) throw new EndpointDisabledException();
      endpointService.getSigningSecret(delivery.endpointId(), projectId);
    } catch (EndpointNotFoundException deleted) {
      throw new DeliveryNotFoundException();
    }
  }
}
