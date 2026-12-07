package com.hookrelay.delivery.application;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.SequencePosition;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.repository.DeliveryQueryRepository;
import com.hookrelay.event.application.EventNotFoundException;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * The delivery read API's use cases (ADR-023): validates page sizes and cursors, decides {@code
 * 404}s and builds keyset pages. Every request value is validated before the first statement runs,
 * so an invalid request is a {@code 400} whatever exists.
 *
 * <p>Not-found semantics: a delivery or event that does not exist in the authenticated project is a
 * {@code 404} with a fixed detail, never an empty list, so another project's id cannot be told from
 * an unknown one. A delivery list filtered by another project's endpoint or event id is an empty
 * page, because the filter only narrows the caller's own rows.
 *
 * <p>The existence check and the page read are two statements with two snapshots, and the retention
 * job may delete the event with its deliveries, attempts and cycles in between. An empty page is
 * therefore confirmed by a second existence check, so a resource deleted before the page was read
 * is a {@code 404}, not an empty page. A page with rows needs no second check: the foreign keys
 * from deliveries to events and from attempts and cycles to deliveries mean the parent existed in
 * the page's snapshot. Neither path opens a transaction or takes a lock (ADR-023).
 */
@Service
public class DeliveryQueryService {

  /** Largest page any list returns ({@code limit} maximum; {@code docs/openapi.yaml} agrees). */
  public static final int MAX_LIMIT = 100;

  /** Page size of a delivery list without {@code limit}. */
  public static final int DEFAULT_DELIVERY_LIMIT = 20;

  /** Page size of an attempt or cycle list without {@code limit}. */
  public static final int DEFAULT_HISTORY_LIMIT = 50;

  static final String LIMIT_DETAIL = "limit must be between 1 and " + MAX_LIMIT;

  private final DeliveryQueryRepository repository;

  public DeliveryQueryService(DeliveryQueryRepository repository) {
    this.repository = repository;
  }

  /** A keyset page: at most {@code limit} items, and the cursor of the next page or null. */
  public record Page<T>(List<T> items, int limit, String nextCursor) {
    public Page {
      items = List.copyOf(items);
    }
  }

  /**
   * @throws DeliveryNotFoundException when the project has no delivery with this id
   */
  public Delivery delivery(UUID projectId, UUID deliveryId) {
    return repository.find(projectId, deliveryId).orElseThrow(DeliveryNotFoundException::new);
  }

  /** The project's deliveries matching {@code filter}, newest first. */
  public Page<Delivery> deliveries(
      UUID projectId, DeliveryFilter filter, Integer limit, String cursor) {
    return deliveryPage(projectId, filter, limit, cursor, () -> {});
  }

  /**
   * The deliveries of one event of the project, newest first; the same page and cursor as {@link
   * #deliveries} with {@code eventId} as the event filter.
   *
   * @throws EventNotFoundException when the project has no event with this id
   */
  public Page<Delivery> eventDeliveries(
      UUID projectId, UUID eventId, String status, Integer limit, String cursor) {
    DeliveryFilter filter = DeliveryFilter.parse(status, null, eventId, null, null);
    return deliveryPage(
        projectId,
        filter,
        limit,
        cursor,
        () -> {
          if (!repository.eventExists(projectId, eventId)) {
            throw new EventNotFoundException();
          }
        });
  }

  /**
   * A delivery's attempts across all its cycles, by ascending attempt number.
   *
   * @throws DeliveryNotFoundException when the project has no delivery with this id
   */
  public Page<DeliveryAttempt> attempts(
      UUID projectId, UUID deliveryId, Integer limit, String cursor) {
    int size = limit(limit, DEFAULT_HISTORY_LIMIT);
    String scope = KeysetCursor.scope("attempts", projectId, deliveryId);
    Integer after = cursor == null ? null : KeysetCursor.decodeSequence(cursor, scope).number();
    Runnable existence = () -> requireDelivery(projectId, deliveryId);
    existence.run();
    return page(
        confirmedIfEmpty(
            repository.attemptsAfter(projectId, deliveryId, after, size + 1), existence),
        size,
        last -> KeysetCursor.encode(new SequencePosition(last.attemptNumber()), scope));
  }

  /**
   * A delivery's cycles by ascending cycle number.
   *
   * @throws DeliveryNotFoundException when the project has no delivery with this id
   */
  public Page<DeliveryCycle> cycles(UUID projectId, UUID deliveryId, Integer limit, String cursor) {
    int size = limit(limit, DEFAULT_HISTORY_LIMIT);
    String scope = KeysetCursor.scope("cycles", projectId, deliveryId);
    Integer after = cursor == null ? null : KeysetCursor.decodeSequence(cursor, scope).number();
    Runnable existence = () -> requireDelivery(projectId, deliveryId);
    existence.run();
    return page(
        confirmedIfEmpty(repository.cyclesAfter(projectId, deliveryId, after, size + 1), existence),
        size,
        last -> KeysetCursor.encode(new SequencePosition(last.number()), scope));
  }

  /**
   * Validates the page size and the cursor, runs {@code existenceCheck} (a {@code 404}), then reads
   * one page of deliveries; an empty page runs {@code existenceCheck} again.
   */
  private Page<Delivery> deliveryPage(
      UUID projectId,
      DeliveryFilter filter,
      Integer limit,
      String cursor,
      Runnable existenceCheck) {
    int size = limit(limit, DEFAULT_DELIVERY_LIMIT);
    String scope = deliveryScope(projectId, filter);
    TimeIdPosition after = cursor == null ? null : KeysetCursor.decodeTimeId(cursor, scope);
    existenceCheck.run();
    return page(
        confirmedIfEmpty(repository.page(projectId, filter, after, size + 1), existenceCheck),
        size,
        last -> KeysetCursor.encode(new TimeIdPosition(last.createdAt(), last.id()), scope));
  }

  /**
   * {@code rows}, after re-running {@code existenceCheck} when they are empty: the parent may have
   * been deleted between the first check and the page read (see the class description).
   */
  private static <T> List<T> confirmedIfEmpty(List<T> rows, Runnable existenceCheck) {
    if (rows.isEmpty()) {
      existenceCheck.run();
    }
    return rows;
  }

  private void requireDelivery(UUID projectId, UUID deliveryId) {
    if (!repository.exists(projectId, deliveryId)) {
      throw new DeliveryNotFoundException();
    }
  }

  /** The page size {@code limit} asks for, or {@code fallback} when it is absent. */
  static int limit(Integer limit, int fallback) {
    if (limit == null) {
      return fallback;
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new InvalidRequestException(LIMIT_DETAIL);
    }
    return limit;
  }

  /** The scope a delivery cursor is bound to: the project and every filter value. */
  private static String deliveryScope(UUID projectId, DeliveryFilter filter) {
    return KeysetCursor.scope(
        "deliveries",
        projectId,
        filter.status(),
        filter.endpointId(),
        filter.eventId(),
        filter.createdAfter(),
        filter.createdBefore());
  }

  /**
   * The first {@code limit} of {@code rows} (fetched with one look-ahead row) and, when the
   * look-ahead row exists, the cursor of the last row returned.
   */
  private static <T> Page<T> page(List<T> rows, int limit, Function<T, String> cursorOf) {
    if (rows.size() <= limit) {
      return new Page<>(rows, limit, null);
    }
    List<T> items = rows.subList(0, limit);
    return new Page<>(items, limit, cursorOf.apply(items.getLast()));
  }
}
