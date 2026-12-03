package com.hookrelay.delivery.api;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import java.time.Instant;
import java.util.UUID;
import lombok.Builder;

/**
 * One attempt of a delivery (ADR-023). The lease token and the error category are internal and
 * absent; no response body is ever stored. {@code httpStatus}, {@code errorCode}, {@code
 * durationMs} and {@code completedAt} are omitted when absent (an attempt still in flight has
 * none).
 */
@Builder
public record DeliveryAttemptResponse(
    UUID id,
    UUID deliveryId,
    int attemptNumber,
    int cycleNumber,
    AttemptOutcome outcome,
    Integer httpStatus,
    String errorCode,
    Long durationMs,
    Instant startedAt,
    Instant completedAt) {

  static DeliveryAttemptResponse from(DeliveryAttempt attempt) {
    return DeliveryAttemptResponse.builder()
        .id(attempt.id())
        .deliveryId(attempt.deliveryId())
        .attemptNumber(attempt.attemptNumber())
        .cycleNumber(attempt.cycleNumber())
        .outcome(attempt.outcome())
        .httpStatus(attempt.httpStatus())
        .errorCode(attempt.errorCode())
        .durationMs(attempt.durationMs())
        .startedAt(attempt.startedAt())
        .completedAt(attempt.completedAt())
        .build();
  }
}
