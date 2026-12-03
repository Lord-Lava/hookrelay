package com.hookrelay.delivery.application;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The validated filters of a delivery list (ADR-023); every value is optional. {@code createdAfter}
 * is inclusive and {@code createdBefore} exclusive. The project is never part of a filter: it comes
 * from the authenticated request and is bound separately in every statement.
 *
 * @param status deliveries in this status only; {@code DEAD_LETTERED} is the dead-letter view
 * @param endpointId deliveries of this endpoint only
 * @param eventId deliveries of this event only
 * @param createdAfter deliveries created at or after this instant
 * @param createdBefore deliveries created before this instant
 */
public record DeliveryFilter(
    DeliveryStatus status,
    UUID endpointId,
    UUID eventId,
    Instant createdAfter,
    Instant createdBefore) {

  /**
   * The earliest instant a time filter accepts (PostgreSQL's {@code timestamptz} reaches further).
   */
  static final Instant MIN_INSTANT = Instant.parse("0001-01-01T00:00:00Z");

  /** The latest instant a time filter accepts. */
  static final Instant MAX_INSTANT = Instant.parse("9999-12-31T23:59:59.999999Z");

  static final String STATUS_DETAIL =
      "status must be one of "
          + Arrays.stream(DeliveryStatus.values())
              .map(DeliveryStatus::name)
              .collect(Collectors.joining(", "));

  static final String RANGE_DETAIL = "createdAfter must be earlier than createdBefore";

  public DeliveryFilter {
    if (createdAfter != null && createdBefore != null && !createdAfter.isBefore(createdBefore)) {
      throw new InvalidRequestException(RANGE_DETAIL);
    }
  }

  /**
   * Parses the query parameters of a delivery list.
   *
   * @throws InvalidRequestException for an unknown status, an instant that is not ISO-8601 or lies
   *     outside the years 1 to 9999, or a {@code createdAfter} not earlier than {@code
   *     createdBefore}
   */
  public static DeliveryFilter parse(
      String status, UUID endpointId, UUID eventId, String createdAfter, String createdBefore) {
    return new DeliveryFilter(
        status(status),
        endpointId,
        eventId,
        instant("createdAfter", createdAfter),
        instant("createdBefore", createdBefore));
  }

  /** The status named exactly {@code value} (case-sensitive), or {@code null} for no value. */
  static DeliveryStatus status(String value) {
    if (value == null) {
      return null;
    }
    for (DeliveryStatus status : DeliveryStatus.values()) {
      if (status.name().equals(value)) {
        return status;
      }
    }
    throw new InvalidRequestException(STATUS_DETAIL);
  }

  /** {@code value} as an ISO-8601 instant, or {@code null} for no value. */
  static Instant instant(String name, String value) {
    if (value == null) {
      return null;
    }
    String detail =
        name
            + " must be an ISO-8601 instant between 0001-01-01T00:00:00Z and"
            + " 9999-12-31T23:59:59.999999Z, for example 2026-12-01T00:00:00Z";
    Instant instant;
    try {
      instant = Instant.parse(value);
    } catch (DateTimeParseException exception) {
      throw new InvalidRequestException(detail);
    }
    if (instant.isBefore(MIN_INSTANT) || instant.isAfter(MAX_INSTANT)) {
      throw new InvalidRequestException(detail);
    }
    return instant;
  }
}
