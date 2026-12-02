package com.hookrelay.delivery.api;

import com.hookrelay.delivery.domain.ReplayResult;
import java.time.Instant;
import java.util.UUID;

/**
 * Response of {@code POST /v1/deliveries/{deliveryId}/replay}: {@code 202} with {@code replayed =
 * true} when this request opened the cycle, {@code 200} with {@code replayed = false} for an
 * idempotent repeat.
 *
 * @param cycleNumber the cycle the replay opened
 * @param replayedAt the persisted start of that cycle, identical for every repeat
 */
public record ReplayResponse(
    UUID deliveryId, int cycleNumber, boolean replayed, Instant replayedAt) {

  static ReplayResponse from(ReplayResult result) {
    return new ReplayResponse(
        result.deliveryId(), result.cycleNumber(), result.replayed(), result.replayedAt());
  }
}
