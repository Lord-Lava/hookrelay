package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link DeliveryFilter}: parsing of the delivery list's query parameters.
 * Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryFilterTest {

  // ==================== PARSING TESTS ====================

  @Test
  void givenNoValues_whenParsed_thenEveryFilterAbsent() {
    // When
    DeliveryFilter filter = DeliveryFilter.parse(null, null, null, null, null);

    // Then
    assertThat(filter).isEqualTo(new DeliveryFilter(null, null, null, null, null));
  }

  @ParameterizedTest
  @EnumSource(DeliveryStatus.class)
  void givenStatusName_whenParsed_thenFilterHoldsThatStatus(DeliveryStatus status) {
    // When
    DeliveryFilter filter = DeliveryFilter.parse(status.name(), null, null, null, null);

    // Then
    assertThat(filter.status()).isEqualTo(status);
  }

  @Test
  void givenEveryValue_whenParsed_thenFilterHoldsThem() {
    // Given
    UUID endpoint = UUID.randomUUID();
    UUID event = UUID.randomUUID();

    // When
    DeliveryFilter filter =
        DeliveryFilter.parse(
            "DEAD_LETTERED", endpoint, event, "2026-12-01T00:00:00Z", "2026-12-02T01:30:00+01:00");

    // Then
    assertThat(filter.status()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(filter.endpointId()).isEqualTo(endpoint);
    assertThat(filter.eventId()).isEqualTo(event);
    assertThat(filter.createdAfter()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
    assertThat(filter.createdBefore()).isEqualTo(Instant.parse("2026-12-02T00:30:00Z"));
  }

  // ==================== VALIDATION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"BOGUS", "dead_lettered", "", " PENDING", "PENDING,DELIVERED"})
  void givenUnknownStatus_whenParsed_thenInvalidRequestListingTheStatuses(String status) {
    // When / Then
    assertThatThrownBy(() -> DeliveryFilter.parse(status, null, null, null, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage(
            "status must be one of PENDING, IN_PROGRESS, RETRY_SCHEDULED, DELIVERED,"
                + " DEAD_LETTERED, CANCELLED");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "yesterday",
        "",
        "2025-07-04",
        "2026-13-01T00:00:00Z",
        "1764547200",
        "+10000-01-01T00:00:00Z",
        "-0001-01-01T00:00:00Z"
      })
  void givenInvalidInstant_whenParsed_thenInvalidRequestNamingTheParameter(String instant) {
    // When / Then
    assertThatThrownBy(() -> DeliveryFilter.parse(null, null, null, instant, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessageStartingWith("createdAfter must be an ISO-8601 instant")
        .hasMessageNotContaining(instant.isEmpty() ? "\u0000" : instant);
    assertThatThrownBy(() -> DeliveryFilter.parse(null, null, null, null, instant))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessageStartingWith("createdBefore must be an ISO-8601 instant");
  }

  @ParameterizedTest
  @CsvSource({
    "2026-12-01T00:00:00Z, 2026-12-01T00:00:00Z",
    "2026-12-02T00:00:00Z, 2026-12-01T00:00:00Z"
  })
  void givenCreatedAfterNotBeforeCreatedBefore_whenParsed_thenInvalidRequest(
      String createdAfter, String createdBefore) {
    // When / Then
    assertThatThrownBy(() -> DeliveryFilter.parse(null, null, null, createdAfter, createdBefore))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage("createdAfter must be earlier than createdBefore");
  }

  @Test
  void givenBoundaryInstants_whenParsed_thenAccepted() {
    // When
    DeliveryFilter filter =
        DeliveryFilter.parse(
            null, null, null, "0001-01-01T00:00:00Z", "9999-12-31T23:59:59.999999Z");

    // Then
    assertThat(filter.createdAfter()).isEqualTo(DeliveryFilter.MIN_INSTANT);
    assertThat(filter.createdBefore()).isEqualTo(DeliveryFilter.MAX_INSTANT);
  }
}
