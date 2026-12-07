package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.pagination.InvalidCursorException;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.delivery.application.DeliveryQueryService.Page;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.repository.DeliveryQueryRepository;
import com.hookrelay.event.application.EventNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link DeliveryQueryService}: page sizes, the look-ahead row, cursor
 * continuation and the order of validation and not-found decisions. The SQL itself is proven
 * against PostgreSQL by {@code DeliveryQueryRepositoryIntegrationTest}. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryQueryServiceTest {

  private static final UUID PROJECT = UUID.randomUUID();
  private static final UUID DELIVERY = UUID.randomUUID();
  private static final DeliveryFilter NO_FILTER = new DeliveryFilter(null, null, null, null, null);

  @Mock private DeliveryQueryRepository repository;

  @InjectMocks private DeliveryQueryService service;

  // ==================== PAGE SIZE TESTS ====================

  @Test
  void givenNoLimit_whenListingDeliveries_thenTwentyRowsAndOneLookAheadFetched() {
    // Given
    when(repository.page(PROJECT, NO_FILTER, null, 21)).thenReturn(deliveries(3));

    // When
    Page<Delivery> page = service.deliveries(PROJECT, NO_FILTER, null, null);

    // Then
    assertThat(page.limit()).isEqualTo(20);
    assertThat(page.items()).hasSize(3);
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void givenNoLimit_whenListingAttemptsAndCycles_thenFiftyRowsAndOneLookAheadFetched() {
    // Given
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(true);
    when(repository.attemptsAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of());
    when(repository.cyclesAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of());

    // When
    Page<DeliveryAttempt> attempts = service.attempts(PROJECT, DELIVERY, null, null);
    Page<DeliveryCycle> cycles = service.cycles(PROJECT, DELIVERY, null, null);

    // Then
    assertThat(attempts.limit()).isEqualTo(50);
    assertThat(cycles.limit()).isEqualTo(50);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 101, Integer.MAX_VALUE})
  void givenLimitOutsideOneToHundred_whenListing_thenInvalidRequestBeforeAnyRead(int limit) {
    // When / Then
    assertThatThrownBy(() -> service.deliveries(PROJECT, NO_FILTER, limit, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage("limit must be between 1 and 100");
    assertThatThrownBy(() -> service.attempts(PROJECT, DELIVERY, limit, null))
        .isInstanceOf(InvalidRequestException.class);
    assertThatThrownBy(() -> service.cycles(PROJECT, DELIVERY, limit, null))
        .isInstanceOf(InvalidRequestException.class);
    assertThatThrownBy(() -> service.eventDeliveries(PROJECT, UUID.randomUUID(), null, limit, null))
        .isInstanceOf(InvalidRequestException.class);
    verifyNoInteractions(repository);
  }

  @Test
  void givenLimitOfHundred_whenListing_thenHundredAndOneFetched() {
    // Given
    when(repository.page(PROJECT, NO_FILTER, null, 101)).thenReturn(deliveries(101));

    // When
    Page<Delivery> page = service.deliveries(PROJECT, NO_FILTER, 100, null);

    // Then: never more than the limit
    assertThat(page.items()).hasSize(100);
    assertThat(page.nextCursor()).isNotNull();
  }

  // ==================== CURSOR TESTS ====================

  @Test
  void givenLookAheadRow_whenListing_thenCursorContinuesAfterLastReturnedRow() {
    // Given: three rows for a page of two
    List<Delivery> rows = deliveries(3);
    when(repository.page(PROJECT, NO_FILTER, null, 3)).thenReturn(rows);
    when(repository.page(
            eq(PROJECT),
            eq(NO_FILTER),
            eq(new TimeIdPosition(rows.get(1).createdAt(), rows.get(1).id())),
            eq(3)))
        .thenReturn(rows.subList(2, 3));

    // When
    Page<Delivery> first = service.deliveries(PROJECT, NO_FILTER, 2, null);
    Page<Delivery> second = service.deliveries(PROJECT, NO_FILTER, 2, first.nextCursor());

    // Then
    assertThat(first.items()).containsExactly(rows.get(0), rows.get(1));
    assertThat(second.items()).containsExactly(rows.get(2));
    assertThat(second.nextCursor()).isNull();
  }

  @Test
  void givenCursorOfOtherFilter_whenListing_thenInvalidCursorBeforeAnyRead() {
    // Given: a cursor issued for the unfiltered list
    List<Delivery> rows = deliveries(3);
    when(repository.page(PROJECT, NO_FILTER, null, 3)).thenReturn(rows);
    String cursor = service.deliveries(PROJECT, NO_FILTER, 2, null).nextCursor();
    DeliveryFilter deadLetters =
        new DeliveryFilter(DeliveryStatus.DEAD_LETTERED, null, null, null, null);

    // When / Then
    assertThatThrownBy(() -> service.deliveries(PROJECT, deadLetters, 2, cursor))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() -> service.deliveries(UUID.randomUUID(), NO_FILTER, 2, cursor))
        .isInstanceOf(InvalidCursorException.class);
    verify(repository, never()).page(any(), eq(deadLetters), any(), anyInt());
  }

  @Test
  void givenAttemptsPageWithMore_whenContinuing_thenNextReadStartsAfterLastAttemptNumber() {
    // Given
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(true);
    when(repository.attemptsAfter(PROJECT, DELIVERY, null, 3))
        .thenReturn(List.of(attempt(1), attempt(2), attempt(3)));
    when(repository.attemptsAfter(PROJECT, DELIVERY, 2, 3)).thenReturn(List.of(attempt(3)));

    // When
    Page<DeliveryAttempt> first = service.attempts(PROJECT, DELIVERY, 2, null);
    Page<DeliveryAttempt> second = service.attempts(PROJECT, DELIVERY, 2, first.nextCursor());

    // Then
    assertThat(first.items()).extracting(DeliveryAttempt::attemptNumber).containsExactly(1, 2);
    assertThat(second.items()).extracting(DeliveryAttempt::attemptNumber).containsExactly(3);
    assertThat(second.nextCursor()).isNull();
  }

  @Test
  void givenAttemptsCursor_whenListingCycles_thenInvalidCursor() {
    // Given
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(true);
    when(repository.attemptsAfter(PROJECT, DELIVERY, null, 2))
        .thenReturn(List.of(attempt(1), attempt(2)));
    String attemptsCursor = service.attempts(PROJECT, DELIVERY, 1, null).nextCursor();

    // When / Then
    assertThatThrownBy(() -> service.cycles(PROJECT, DELIVERY, 1, attemptsCursor))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() -> service.attempts(PROJECT, UUID.randomUUID(), 1, attemptsCursor))
        .isInstanceOf(InvalidCursorException.class);
  }

  // ==================== NOT FOUND TESTS ====================

  @Test
  void givenUnknownDelivery_whenGettingIt_thenDeliveryNotFound() {
    // Given
    when(repository.find(PROJECT, DELIVERY)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.delivery(PROJECT, DELIVERY))
        .isInstanceOf(DeliveryNotFoundException.class)
        .hasMessage("Delivery not found");
  }

  @Test
  void givenUnknownDelivery_whenListingAttemptsOrCycles_thenDeliveryNotFoundAndNoListRead() {
    // Given
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> service.attempts(PROJECT, DELIVERY, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThatThrownBy(() -> service.cycles(PROJECT, DELIVERY, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
    verify(repository, never()).attemptsAfter(any(), any(), any(), anyInt());
    verify(repository, never()).cyclesAfter(any(), any(), any(), anyInt());
  }

  @Test
  void givenUnknownEvent_whenListingEventDeliveries_thenEventNotFoundAndNoPageRead() {
    // Given
    UUID event = UUID.randomUUID();
    when(repository.eventExists(PROJECT, event)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> service.eventDeliveries(PROJECT, event, "PENDING", null, null))
        .isInstanceOf(EventNotFoundException.class)
        .hasMessage("Event not found");
    verify(repository, never()).page(any(), any(), any(), anyInt());
  }

  @Test
  void givenKnownEvent_whenListingEventDeliveries_thenEventIsTheFilter() {
    // Given
    UUID event = UUID.randomUUID();
    DeliveryFilter filter = new DeliveryFilter(DeliveryStatus.PENDING, null, event, null, null);
    when(repository.eventExists(PROJECT, event)).thenReturn(true);
    when(repository.page(eq(PROJECT), eq(filter), isNull(), eq(21))).thenReturn(deliveries(1));

    // When
    Page<Delivery> page = service.eventDeliveries(PROJECT, event, "PENDING", null, null);

    // Then
    assertThat(page.items()).hasSize(1);
  }

  // ==================== RETENTION RACE TESTS (CodeRabbit PR #35, M7) ====================

  @Test
  void givenEventDeletedBetweenCheckAndPageRead_whenListingEventDeliveries_thenEventNotFound() {
    // Given: the event exists for the first check; retention deletes it with its deliveries
    // before the page is read
    UUID event = UUID.randomUUID();
    when(repository.eventExists(PROJECT, event)).thenReturn(true, false);
    when(repository.page(eq(PROJECT), any(), isNull(), eq(21))).thenReturn(List.of());

    // When / Then: a 404, never an empty page for an event that no longer exists
    assertThatThrownBy(() -> service.eventDeliveries(PROJECT, event, null, null, null))
        .isInstanceOf(EventNotFoundException.class);
  }

  @Test
  void givenDeliveryDeletedBetweenCheckAndPageRead_whenListingAttemptsOrCycles_thenNotFound() {
    // Given: the delivery exists for each first check and is gone when the empty page is checked
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(true, false, true, false);
    when(repository.attemptsAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of());
    when(repository.cyclesAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of());

    // When / Then
    assertThatThrownBy(() -> service.attempts(PROJECT, DELIVERY, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThatThrownBy(() -> service.cycles(PROJECT, DELIVERY, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
  }

  @Test
  void givenExistingEventWithoutDeliveries_whenListingEventDeliveries_thenEmptyPageAfterRecheck() {
    // Given
    UUID event = UUID.randomUUID();
    when(repository.eventExists(PROJECT, event)).thenReturn(true);
    when(repository.page(eq(PROJECT), any(), isNull(), eq(21))).thenReturn(List.of());

    // When
    Page<Delivery> page = service.eventDeliveries(PROJECT, event, null, null, null);

    // Then: the empty page is confirmed by a second existence check
    assertThat(page.items()).isEmpty();
    verify(repository, times(2)).eventExists(PROJECT, event);
  }

  @Test
  void givenNonEmptyPage_whenListingEventDeliveriesAttemptsAndCycles_thenExistenceCheckedOnce() {
    // Given: rows prove the parent existed in the page's snapshot (foreign keys)
    UUID event = UUID.randomUUID();
    when(repository.eventExists(PROJECT, event)).thenReturn(true);
    when(repository.page(eq(PROJECT), any(), isNull(), eq(21))).thenReturn(deliveries(1));
    when(repository.exists(PROJECT, DELIVERY)).thenReturn(true);
    when(repository.attemptsAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of(attempt(1)));
    when(repository.cyclesAfter(PROJECT, DELIVERY, null, 51)).thenReturn(List.of(cycle(0)));

    // When
    service.eventDeliveries(PROJECT, event, null, null, null);
    service.attempts(PROJECT, DELIVERY, null, null);
    service.cycles(PROJECT, DELIVERY, null, null);

    // Then
    verify(repository, times(1)).eventExists(PROJECT, event);
    verify(repository, times(2)).exists(PROJECT, DELIVERY);
  }

  @Test
  void givenInvalidStatus_whenListingEventDeliveries_thenInvalidRequestBeforeExistenceCheck() {
    // When / Then
    assertThatThrownBy(
            () -> service.eventDeliveries(PROJECT, UUID.randomUUID(), "BOGUS", null, null))
        .isInstanceOf(InvalidRequestException.class);
    verifyNoInteractions(repository);
  }

  // ==================== HELPERS ====================

  /** {@code count} deliveries of the project, newest first, one millisecond apart. */
  private static List<Delivery> deliveries(int count) {
    Instant newest = Instant.parse("2026-12-01T12:00:00Z");
    return IntStream.range(0, count)
        .mapToObj(index ->
            Delivery.builder()
                .id(UUID.randomUUID())
                .projectId(PROJECT)
                .status(DeliveryStatus.PENDING)
                .createdAt(newest.minusMillis(index))
                .build())
        .toList();
  }

  private static DeliveryAttempt attempt(int number) {
    return DeliveryAttempt.builder()
        .id(UUID.randomUUID())
        .projectId(PROJECT)
        .deliveryId(DELIVERY)
        .attemptNumber(number)
        .outcome(AttemptOutcome.RETRYABLE_FAILURE)
        .build();
  }

  private static DeliveryCycle cycle(int number) {
    return DeliveryCycle.builder().deliveryId(DELIVERY).number(number).build();
  }
}
