package com.hookrelay.delivery.repository;

import com.hookrelay.delivery.application.DeliveryFilter;
import com.hookrelay.delivery.application.DeliveryQueryService;
import com.hookrelay.delivery.application.KeysetCursor.DeliveryPosition;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Read-only queries of the delivery read API (ADR-023): no method writes, locks a row or opens a
 * transaction, so the public API never takes part in the lock order of {@link DeliveryStore}.
 *
 * <p>Tenant isolation: every statement starts with {@code WHERE project_id = ?} and binds the
 * authenticated project as its first parameter; no row is ever read by its id alone. Statements are
 * fixed text: a delivery page appends only the fragments below, chosen by which filters are
 * present, and every request value is a bound parameter.
 *
 * <p>Keyset pages fetch {@code limit + 1} rows so the caller can tell whether a next page exists;
 * nothing counts rows. A delivery page is ordered {@code created_at DESC, id DESC} and continues
 * after a position with the row comparison {@code (created_at, id) < (?, ?)}, which the B-tree
 * indexes {@code idx_deliveries_project_created}, {@code idx_deliveries_endpoint_history} (V25) and
 * {@code idx_deliveries_history} (V11) serve in index order. Attempts and cycles are ordered by
 * their number, through {@code idx_attempts_project_delivery} and the cycles' primary key.
 */
@Repository
public class DeliveryQueryRepository {

  /** Most rows one page statement fetches: the largest page plus the look-ahead row. */
  static final int MAX_FETCH = DeliveryQueryService.MAX_LIMIT + 1;

  static final String FIND = "SELECT * FROM deliveries WHERE project_id = ? AND id = ?";

  static final String EXISTS =
      "SELECT EXISTS (SELECT 1 FROM deliveries WHERE project_id = ? AND id = ?)";

  static final String EVENT_EXISTS =
      "SELECT EXISTS (SELECT 1 FROM events WHERE project_id = ? AND id = ?)";

  private static final String PAGE = "SELECT * FROM deliveries WHERE project_id = ?";
  private static final String WITH_STATUS = " AND status = ?";
  private static final String WITH_ENDPOINT = " AND endpoint_id = ?";
  private static final String WITH_EVENT = " AND event_id = ?";
  private static final String CREATED_AT_OR_AFTER = " AND created_at >= ?";
  private static final String CREATED_BEFORE = " AND created_at < ?";
  private static final String AFTER_POSITION = " AND (created_at, id) < (?, ?)";
  private static final String PAGE_ORDER = " ORDER BY created_at DESC, id DESC LIMIT ?";

  private static final String ATTEMPTS =
      "SELECT * FROM delivery_attempts WHERE project_id = ? AND delivery_id = ?";
  private static final String AFTER_ATTEMPT = " AND attempt_number > ?";
  private static final String ATTEMPT_ORDER = " ORDER BY attempt_number LIMIT ?";

  private static final String CYCLES =
      "SELECT * FROM delivery_cycles WHERE project_id = ? AND delivery_id = ?";
  private static final String AFTER_CYCLE = " AND cycle_number > ?";
  private static final String CYCLE_ORDER = " ORDER BY cycle_number LIMIT ?";

  private final JdbcTemplate jdbc;

  public DeliveryQueryRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Delivery> find(UUID projectId, UUID id) {
    return jdbc.query(FIND, (rs, row) -> DeliveryRowMappers.delivery(rs), projectId, id).stream()
        .findFirst();
  }

  public boolean exists(UUID projectId, UUID id) {
    return Boolean.TRUE.equals(jdbc.queryForObject(EXISTS, Boolean.class, projectId, id));
  }

  public boolean eventExists(UUID projectId, UUID eventId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(EVENT_EXISTS, Boolean.class, projectId, eventId));
  }

  /**
   * One keyset page of the project's deliveries matching {@code filter}, newest first.
   *
   * @param after the position of the previous page's last row, or {@code null} for the first page
   * @param fetch rows to fetch: the page size plus one look-ahead row
   */
  public List<Delivery> page(
      UUID projectId, DeliveryFilter filter, DeliveryPosition after, int fetch) {
    checkFetch(fetch);
    List<Object> arguments = new ArrayList<>();
    arguments.add(projectId);
    if (filter.status() != null) arguments.add(filter.status().name());
    if (filter.endpointId() != null) arguments.add(filter.endpointId());
    if (filter.eventId() != null) arguments.add(filter.eventId());
    if (filter.createdAfter() != null) arguments.add(timeBound(filter.createdAfter()));
    if (filter.createdBefore() != null) arguments.add(timeBound(filter.createdBefore()));
    if (after != null) {
      arguments.add(utc(after.createdAt()));
      arguments.add(after.id());
    }
    arguments.add(fetch);
    return jdbc.query(
        pageSql(filter, after != null),
        (rs, row) -> DeliveryRowMappers.delivery(rs),
        arguments.toArray());
  }

  /**
   * The statement {@link #page} runs: the fixed prefix and one fixed fragment per present filter,
   * in the order of its parameters.
   */
  static String pageSql(DeliveryFilter filter, boolean afterPosition) {
    StringBuilder sql = new StringBuilder(PAGE);
    if (filter.status() != null) sql.append(WITH_STATUS);
    if (filter.endpointId() != null) sql.append(WITH_ENDPOINT);
    if (filter.eventId() != null) sql.append(WITH_EVENT);
    if (filter.createdAfter() != null) sql.append(CREATED_AT_OR_AFTER);
    if (filter.createdBefore() != null) sql.append(CREATED_BEFORE);
    if (afterPosition) sql.append(AFTER_POSITION);
    return sql.append(PAGE_ORDER).toString();
  }

  /**
   * One page of a delivery's attempts across all its cycles, by ascending attempt number.
   *
   * @param afterAttemptNumber the previous page's last attempt number, or {@code null}
   */
  public List<DeliveryAttempt> attemptsAfter(
      UUID projectId, UUID deliveryId, Integer afterAttemptNumber, int fetch) {
    checkFetch(fetch);
    if (afterAttemptNumber == null) {
      return jdbc.query(
          attemptsSql(false),
          (rs, row) -> DeliveryRowMappers.attempt(rs),
          projectId,
          deliveryId,
          fetch);
    }
    return jdbc.query(
        attemptsSql(true),
        (rs, row) -> DeliveryRowMappers.attempt(rs),
        projectId,
        deliveryId,
        afterAttemptNumber,
        fetch);
  }

  /** The statement {@link #attemptsAfter} runs, with or without a previous attempt number. */
  static String attemptsSql(boolean afterAttempt) {
    return ATTEMPTS + (afterAttempt ? AFTER_ATTEMPT : "") + ATTEMPT_ORDER;
  }

  /**
   * One page of a delivery's cycles by ascending cycle number (cycle 0 is the fan-out).
   *
   * @param afterCycleNumber the previous page's last cycle number, or {@code null}
   */
  public List<DeliveryCycle> cyclesAfter(
      UUID projectId, UUID deliveryId, Integer afterCycleNumber, int fetch) {
    checkFetch(fetch);
    if (afterCycleNumber == null) {
      return jdbc.query(
          cyclesSql(false),
          (rs, row) -> DeliveryRowMappers.cycle(rs),
          projectId,
          deliveryId,
          fetch);
    }
    return jdbc.query(
        cyclesSql(true),
        (rs, row) -> DeliveryRowMappers.cycle(rs),
        projectId,
        deliveryId,
        afterCycleNumber,
        fetch);
  }

  /** The statement {@link #cyclesAfter} runs, with or without a previous cycle number. */
  static String cyclesSql(boolean afterCycle) {
    return CYCLES + (afterCycle ? AFTER_CYCLE : "") + CYCLE_ORDER;
  }

  /**
   * An instant as a {@code timestamptz} parameter (UTC offset). Used for a keyset position, which
   * is always a stored {@code created_at} and therefore a whole microsecond.
   */
  private static OffsetDateTime utc(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC);
  }

  /**
   * A {@code createdAfter} or {@code createdBefore} bound as a {@code timestamptz} parameter,
   * raised to the next whole microsecond when it has finer digits.
   *
   * <p>{@code created_at} holds whole microseconds and pgJDBC rounds a parameter to the nearest
   * one, which would turn {@code createdAfter = B + 400 ns} into {@code B} and admit the row at
   * {@code B}. For a whole-microsecond {@code x}, {@code x >= t} holds exactly when {@code x >=
   * ceil(t)} and {@code x < t} exactly when {@code x < ceil(t)}, so the ceiling keeps both the
   * inclusive and the exclusive bound exact. The filter accepts instants up to {@code
   * 9999-12-31T23:59:59.999999Z} only, so the ceiling never overflows.
   */
  static OffsetDateTime timeBound(Instant instant) {
    Instant micros = instant.truncatedTo(ChronoUnit.MICROS);
    return utc(micros.equals(instant) ? micros : micros.plus(1, ChronoUnit.MICROS));
  }

  private static void checkFetch(int fetch) {
    if (fetch < 2 || fetch > MAX_FETCH) {
      throw new IllegalArgumentException("A page fetches between 2 and " + MAX_FETCH + " rows");
    }
  }
}
