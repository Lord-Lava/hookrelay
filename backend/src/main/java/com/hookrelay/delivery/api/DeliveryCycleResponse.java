package com.hookrelay.delivery.api;

import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * One cycle of a delivery (ADR-023): cycle 0 is the fan-out, each replay opens the next. The replay
 * key, its fingerprint, the acting API key and the replay reason are not shown. {@code
 * terminalStatus} and {@code terminalAt} are omitted while the cycle is open.
 */
public record DeliveryCycleResponse(
    UUID deliveryId,
    int cycleNumber,
    Instant startedAt,
    Instant deadline,
    String policyVersion,
    int maxAttempts,
    DeliveryStatus terminalStatus,
    Instant terminalAt) {

  static DeliveryCycleResponse from(DeliveryCycle cycle) {
    return new DeliveryCycleResponse(
        cycle.deliveryId(),
        cycle.number(),
        cycle.startedAt(),
        cycle.deadline(),
        cycle.policyVersion(),
        cycle.maxAttempts(),
        cycle.terminalStatus(),
        cycle.terminalAt());
  }
}
