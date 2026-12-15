package com.hookrelay.endpoint.application;

import com.hookrelay.common.EventTypes;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.endpoint.api.SubscriptionResponse;
import com.hookrelay.endpoint.application.EndpointMutationListener.EndpointMutation;
import com.hookrelay.endpoint.domain.EndpointSubscription;
import com.hookrelay.endpoint.domain.WebhookEndpoint;
import com.hookrelay.endpoint.repository.EndpointSubscriptionRepository;
import com.hookrelay.endpoint.repository.WebhookEndpointRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EndpointSubscriptionService {

  private final WebhookEndpointRepository endpointRepository;
  private final EndpointSubscriptionRepository subscriptionRepository;
  private final int maxSubscriptionsPerEndpoint;
  private final EndpointMutationListener mutationListener;

  /**
   * @param mutationListener {@code organization}'s console audit when the console is enabled,
   *     otherwise {@link NoOpEndpointMutationListener} (step A.6 of {@code docs/AUTH_PLAN.md})
   */
  public EndpointSubscriptionService(
      WebhookEndpointRepository endpointRepository,
      EndpointSubscriptionRepository subscriptionRepository,
      EndpointProperties properties,
      EndpointMutationListener mutationListener) {
    this.endpointRepository = endpointRepository;
    this.subscriptionRepository = subscriptionRepository;
    this.maxSubscriptionsPerEndpoint = properties.maxSubscriptionsPerEndpoint();
    this.mutationListener = mutationListener;
  }

  /**
   * Creates or idempotently returns an existing subscription for the given endpoint and event type.
   * All operations are scoped to the authenticated project.
   *
   * <p>A new subscription is refused when the endpoint already has {@code
   * hookrelay.endpoints.max-subscriptions-per-endpoint} active ones (audit M-26); soft-deleted
   * subscriptions do not count, and an existing one is still returned at the limit. The count runs
   * after the endpoint row is locked {@code FOR NO KEY UPDATE}, which every subscription create and
   * delete of the endpoint takes first, so concurrent creates cannot both pass it.
   *
   * <p>The mutation listener's {@link EndpointMutationListener#beforeMutation} is the transaction's
   * first statement; {@link EndpointMutationListener#onSubscriptionAdded} follows a new
   * subscription only, never the idempotent return of an existing one.
   *
   * @return the subscription and a flag indicating whether it was newly created
   * @throws SubscriptionCapacityException when the endpoint is at its subscription limit
   */
  @Transactional
  public SubscriptionResult createOrUpdateSubscription(
      UUID projectId, UUID endpointId, String eventType) {
    mutationListener.beforeMutation(projectId, EndpointMutation.SUBSCRIBE);
    validateEventType(eventType);

    // Verify the endpoint exists and belongs to the authenticated project (tenant scope).
    // Returns 404 for both nonexistent endpoints and cross-project access to avoid leaking
    // information about other projects' endpoints.
    WebhookEndpoint endpoint =
        endpointRepository
            .findForUpdateAndProject(endpointId, projectId)
            .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found: " + endpointId));

    // Idempotent: if subscription already exists, return it without creating a duplicate.
    EndpointSubscription existing =
        subscriptionRepository
            .findByEndpointIdAndEventTypeAndProject(endpointId, eventType, projectId)
            .orElse(null);
    if (existing != null) {
      return new SubscriptionResult(toResponse(existing), false);
    }
    if (subscriptionRepository.countByEndpointIdAndProject(endpointId, projectId)
        >= maxSubscriptionsPerEndpoint) {
      throw new SubscriptionCapacityException(maxSubscriptionsPerEndpoint);
    }

    EndpointSubscription subscription =
        new EndpointSubscription(null, endpointId, eventType, null, null);
    EndpointSubscription saved = subscriptionRepository.save(subscription, projectId);
    mutationListener.onSubscriptionAdded(projectId, endpointId, eventType);
    return new SubscriptionResult(toResponse(saved), true);
  }

  /**
   * Removes the endpoint's subscription to {@code eventType}. The mutation listener's {@link
   * EndpointMutationListener#beforeMutation} is the transaction's first statement, {@link
   * EndpointMutationListener#onSubscriptionRemoved} follows the removal.
   *
   * @throws SubscriptionNotFoundException when no active subscription exists
   */
  @Transactional
  public void deleteSubscription(UUID projectId, UUID endpointId, String eventType) {
    mutationListener.beforeMutation(projectId, EndpointMutation.UNSUBSCRIBE);
    validateEventType(eventType);

    // Verify the endpoint exists and belongs to the authenticated project.
    endpointRepository
        .findForUpdateAndProject(endpointId, projectId)
        .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found: " + endpointId));

    // Soft-delete the subscription. Returns 0 rows if no matching active subscription exists,
    // which means either the subscription doesn't exist or it was already soft-deleted.
    int deleted =
        subscriptionRepository.softDeleteByEndpointIdAndEventTypeAndProject(
            endpointId, eventType, projectId);
    if (deleted == 0) {
      throw new SubscriptionNotFoundException(
          "Subscription not found for event type: " + eventType);
    }
    mutationListener.onSubscriptionRemoved(projectId, endpointId, eventType);
  }

  public List<EndpointSubscription> listSubscriptions(
      UUID projectId, UUID endpointId, int page, int size) {
    // Verify the endpoint exists and belongs to the authenticated project.
    endpointRepository
        .findByIdAndProject(endpointId, projectId)
        .orElseThrow(() -> new EndpointNotFoundException("Endpoint not found: " + endpointId));

    if (page < 0 || size < 1 || size > 100) throw new InvalidRequestException("Invalid pagination");
    long offset = (long) page * size;
    return subscriptionRepository.findByEndpointIdAndProjectPaginated(
        endpointId, projectId, offset, size);
  }

  public int countSubscriptions(UUID projectId, UUID endpointId) {
    return subscriptionRepository.countByEndpointIdAndProject(endpointId, projectId);
  }

  private void validateEventType(String eventType) {
    if (eventType == null || eventType.isBlank()) {
      throw new InvalidRequestException("eventType must not be blank");
    }
    if (eventType.length() > EventTypes.MAX_LENGTH) {
      throw new InvalidRequestException(
          "eventType must not exceed " + EventTypes.MAX_LENGTH + " characters");
    }
    if (!eventType.matches(EventTypes.PATTERN)) {
      throw new InvalidRequestException(
          "eventType must be lowercase and contain only letters, numbers, dots, underscores or hyphens");
    }
  }

  private SubscriptionResponse toResponse(EndpointSubscription subscription) {
    return new SubscriptionResponse(
        subscription.id(),
        subscription.endpointId(),
        subscription.eventType(),
        subscription.createdAt());
  }

  /** Holds the result of an idempotent create-or-update subscription operation. */
  public record SubscriptionResult(SubscriptionResponse response, boolean created) {}
}
