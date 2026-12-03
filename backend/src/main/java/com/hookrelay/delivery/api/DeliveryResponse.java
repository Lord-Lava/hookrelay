package com.hookrelay.delivery.api;

import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.time.Instant;
import java.util.UUID;
import lombok.Builder;

/**
 * One delivery as the read API shows it (ADR-023). {@code destinationUrl} is the URL the delivery's
 * current cycle is sent to (ruling X-18): an endpoint URL change retargets queued deliveries and a
 * replay takes the endpoint's URL at that moment (ADR-019, ADR-020). The lease columns are
 * deliberately absent; nullable values are omitted from the JSON when absent.
 */
@Builder
public record DeliveryResponse(
    UUID id,
    UUID projectId,
    UUID eventId,
    UUID endpointId,
    String destinationUrl,
    DeliveryStatus status,
    int attemptCount,
    int cycleNumber,
    int cycleAttemptCount,
    int maxAttempts,
    String policyVersion,
    Instant cycleStartedAt,
    Instant cycleDeadline,
    Instant nextAttemptAt,
    String lastErrorCode,
    Instant terminalAt,
    Instant createdAt,
    Instant updatedAt) {

  static DeliveryResponse from(Delivery delivery) {
    return DeliveryResponse.builder()
        .id(delivery.id())
        .projectId(delivery.projectId())
        .eventId(delivery.eventId())
        .endpointId(delivery.endpointId())
        .destinationUrl(delivery.destinationUrl())
        .status(delivery.status())
        .attemptCount(delivery.attemptCount())
        .cycleNumber(delivery.cycleNumber())
        .cycleAttemptCount(delivery.cycleAttemptCount())
        .maxAttempts(delivery.maxAttempts())
        .policyVersion(delivery.policyVersion())
        .cycleStartedAt(delivery.cycleStartedAt())
        .cycleDeadline(delivery.cycleDeadline())
        .nextAttemptAt(delivery.nextAttemptAt())
        .lastErrorCode(delivery.lastErrorCode())
        .terminalAt(delivery.terminalAt())
        .createdAt(delivery.createdAt())
        .updatedAt(delivery.updatedAt())
        .build();
  }
}
