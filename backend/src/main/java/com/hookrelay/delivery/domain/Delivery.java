package com.hookrelay.delivery.domain;

import java.time.Instant;
import java.util.UUID;
import lombok.Builder;

/**
 * Internal persistence model; never expose it as an API DTO. The read API's {@code
 * DeliveryResponse} shows {@code destinationUrl}, the URL of the current cycle (ruling X-18), but
 * never the lease fields {@code leaseOwner}, {@code leaseToken} and {@code leaseExpiresAt}.
 */
@Builder
public record Delivery(
    UUID id,
    UUID projectId,
    UUID eventId,
    UUID endpointId,
    String destinationUrl,
    DeliveryStatus status,
    int attemptCount,
    int cycleNumber,
    int cycleAttemptCount,
    Instant nextAttemptAt,
    String leaseOwner,
    UUID leaseToken,
    Instant leaseExpiresAt,
    Instant cycleStartedAt,
    Instant cycleDeadline,
    String policyVersion,
    int maxAttempts,
    Instant terminalAt,
    String lastErrorCode,
    Instant createdAt,
    Instant updatedAt) {
  @Override
  public String toString() {
    return "Delivery[id=" + id + ", status=" + status + "]";
  }
}
