package com.hookrelay.endpoint.application;

import java.util.UUID;

/**
 * What an endpoint or subscription mutation tells the console ({@code docs/AUTH_PLAN.md} step A.6,
 * Section 5.11), declared here so that {@code endpoint} does not depend on {@code organization},
 * which implements it (the dependency-inversion pattern of {@link EndpointDeliveryHooks}, ruling
 * X-09). Without the console the bean is {@link NoOpEndpointMutationListener}.
 *
 * <p>{@link EndpointService} and {@link EndpointSubscriptionService} call {@link #beforeMutation}
 * as the first statement inside the mutation's transaction, before any of its locks and never
 * around the DNS resolution that runs before the transaction (ADR-008), and the matching {@code
 * on...} method after the row change in the same transaction, only when a row changed: an
 * idempotent no-op (enabling an enabled endpoint, disabling a disabled one, subscribing an existing
 * subscription) calls none, and a patch that changes nothing runs no transaction at all. Every
 * method joins the caller's transaction, so what an implementation locks or writes commits or rolls
 * back with the mutation. An implementation acts only for a console request; a machine request (an
 * API key) changes nothing beyond what it did before.
 */
public interface EndpointMutationListener {

  /** The kind of a mutation, the argument of {@link #beforeMutation}. */
  enum EndpointMutation {
    CREATE,
    UPDATE,
    ENABLE,
    DISABLE,
    DELETE,
    ROTATE_SECRET,
    SUBSCRIBE,
    UNSUBSCRIBE
  }

  /**
   * The first statement of a mutation of {@code projectId}'s endpoints, inside its transaction.
   *
   * @throws RuntimeException to refuse the mutation, which then rolls back with nothing changed
   */
  void beforeMutation(UUID projectId, EndpointMutation kind);

  /** The endpoint was created. */
  void onEndpointCreated(UUID projectId, UUID endpointId);

  /**
   * The endpoint's URL or description was updated; a patch that flips the enabled flag calls {@link
   * #onEndpointEnabled} or {@link #onEndpointDisabled} for it as well.
   */
  void onEndpointUpdated(UUID projectId, UUID endpointId);

  /** A disabled endpoint was enabled. */
  void onEndpointEnabled(UUID projectId, UUID endpointId);

  /** An enabled endpoint was disabled. */
  void onEndpointDisabled(UUID projectId, UUID endpointId);

  /** The endpoint was soft-deleted. */
  void onEndpointDeleted(UUID projectId, UUID endpointId);

  /**
   * The endpoint's signing secret was rotated, by a console or a machine request.
   *
   * @param endpointUrl the endpoint's stored URL, for the rotation notification of {@code
   *     docs/EMAIL_PLAN.md} Section 8.5, which renders its host only (no path, query or user
   *     information, which can carry secrets); a listener parses it inside its own failure
   *     handling, so an unparsable stored URL never fails the rotation (features review L1)
   */
  void onSecretRotated(UUID projectId, UUID endpointId, String endpointUrl);

  /** A new subscription of the endpoint to {@code eventType}, a validated event type. */
  void onSubscriptionAdded(UUID projectId, UUID endpointId, String eventType);

  /** The endpoint's subscription to {@code eventType}, a validated event type, was removed. */
  void onSubscriptionRemoved(UUID projectId, UUID endpointId, String eventType);
}
