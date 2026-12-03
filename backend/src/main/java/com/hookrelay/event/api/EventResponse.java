package com.hookrelay.event.api;

import com.hookrelay.event.application.EventQueryService.StoredEvent;
import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * One accepted event (ADR-023): the only read response that carries event data. {@code data} is the
 * stored canonical object, the same {@code data} the delivered webhook body carries; {@code
 * idempotencyKey} is omitted when the event was sent without one. The request fingerprint is never
 * shown.
 */
public record EventResponse(
    UUID id,
    UUID projectId,
    String eventType,
    String idempotencyKey,
    JsonNode data,
    Instant createdAt) {

  static EventResponse from(StoredEvent event) {
    return new EventResponse(
        event.id(),
        event.projectId(),
        event.eventType(),
        event.idempotencyKey(),
        event.data(),
        event.createdAt());
  }

  /** Never renders the event data, which may hold customer payload. */
  @Override
  public String toString() {
    return "EventResponse[id=" + id + "]";
  }
}
