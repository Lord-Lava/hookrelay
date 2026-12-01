package com.hookrelay.delivery.application;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A validated event notification from the broker (ADR-013, ADR-021).
 *
 * <p>Envelope version 1 (the legacy five-field body, or the same body with {@code
 * "schemaVersion":1}) carries the event type and creation time, which fan-out compares with the
 * stored event. Version 2 (the thin body {@code schemaVersion, eventId, projectId, outboxId})
 * carries identity only; {@code eventType} and {@code createdAt} are then null and fan-out reads
 * both from the database.
 */
public record EventNotification(
    int schemaVersion,
    UUID outboxId,
    UUID projectId,
    UUID eventId,
    String eventType,
    Instant createdAt) {

  public static final int VERSION_FULL = 1;
  public static final int VERSION_THIN = 2;

  public EventNotification {
    Objects.requireNonNull(outboxId, "outboxId");
    Objects.requireNonNull(projectId, "projectId");
    Objects.requireNonNull(eventId, "eventId");
    if (schemaVersion == VERSION_FULL) {
      if (eventType == null || createdAt == null) {
        throw new IllegalArgumentException("Envelope version 1 carries event type and time");
      }
    } else if (schemaVersion == VERSION_THIN) {
      if (eventType != null || createdAt != null) {
        throw new IllegalArgumentException("Envelope version 2 carries no event type or time");
      }
    } else {
      throw new IllegalArgumentException("Unsupported envelope version");
    }
  }

  /** Whether the envelope carries event type and creation time to check against the database. */
  public boolean carriesMetadata() {
    return schemaVersion == VERSION_FULL;
  }
}
