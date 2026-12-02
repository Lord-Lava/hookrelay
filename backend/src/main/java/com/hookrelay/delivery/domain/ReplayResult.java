package com.hookrelay.delivery.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * The outcome of a replay request (ADR-020).
 *
 * @param deliveryId the replayed delivery
 * @param cycleNumber the cycle the replay opened: the new cycle, or for an idempotent repeat the
 *     cycle the first request opened
 * @param replayed {@code true} when this request opened the cycle, {@code false} for an idempotent
 *     repeat of an earlier request with the same key and fingerprint
 * @param replayedAt the persisted start of that cycle ({@code delivery_cycles.started_at})
 */
public record ReplayResult(
    UUID deliveryId, int cycleNumber, boolean replayed, Instant replayedAt) {}
