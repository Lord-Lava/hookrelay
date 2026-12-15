package com.hookrelay.delivery.execution;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Checks the execution invariants against PostgreSQL every {@value #INTERVAL_MILLIS} ms (or a
 * caller-chosen interval) on its own thread while a scenario runs, and once more when it is closed
 * (remediation step R3.5).
 *
 * <ul>
 *   <li>INV-1 per-endpoint exclusion: no endpoint has more than one {@code IN_PROGRESS} delivery.
 *   <li>INV-2 bounded in-flight: {@code IN_PROGRESS} rows per {@code lease_owner} never exceed that
 *       instance's worker pool, and no row is leased by an owner the scenario did not register.
 *   <li>INV-3 single started attempt: no delivery has two {@code STARTED} attempts.
 *   <li>INV-4 precondition: the V10 shape constraints ({@code ck_delivery_lease}, {@code
 *       ck_delivery_due}, {@code ck_delivery_terminal}) and V11's {@code uq_attempt_started} are
 *       present and validated, so a violation can only surface as an exception in the engine; the
 *       scenario fails if one is logged or raised ({@link ExecutionInvariants}).
 *   <li>INV-5 attempt accounting: every delivery's {@code attempt_count} equals its number of
 *       attempt rows, and {@code cycle_attempt_count <= max_attempts}.
 * </ul>
 *
 * <p>Each check is one statement, so it reads one committed snapshot. The first violation is kept
 * and sampling stops; {@link #close()} rethrows it as an {@link AssertionError}. The sampler also
 * keeps the largest {@code IN_PROGRESS} count per owner and the largest number of rows carrying
 * {@code WORKER_SATURATED} for the scenario summary.
 */
final class InvariantSampler implements AutoCloseable {

  private static final long INTERVAL_MILLIS = 20;
  private static final Duration JOIN_BOUND = Duration.ofSeconds(10);

  private static final String INV1_ENDPOINT_EXCLUSION =
      """
      SELECT project_id::text || '/' || endpoint_id::text || ' has ' || count(*)
      FROM deliveries WHERE status = 'IN_PROGRESS'
      GROUP BY project_id, endpoint_id HAVING count(*) > 1
      """;

  private static final String INV2_IN_FLIGHT_PER_OWNER =
      """
      SELECT lease_owner, count(*) AS in_flight
      FROM deliveries WHERE status = 'IN_PROGRESS'
      GROUP BY lease_owner
      """;

  private static final String INV3_SINGLE_STARTED_ATTEMPT =
      """
      SELECT delivery_id::text || ' has ' || count(*)
      FROM delivery_attempts WHERE outcome = 'STARTED'
      GROUP BY project_id, delivery_id HAVING count(*) > 1
      """;

  private static final String INV4_CONSTRAINTS_PRESENT =
      """
      SELECT
        (SELECT count(*) FROM pg_constraint c
          JOIN pg_namespace n ON n.oid = c.connamespace
          WHERE n.nspname = current_schema() AND c.convalidated
            AND c.conname IN ('ck_delivery_lease', 'ck_delivery_due', 'ck_delivery_terminal'))
        + (SELECT count(*) FROM pg_indexes
          WHERE schemaname = current_schema() AND indexname = 'uq_attempt_started')
      """;

  private static final String INV5_ATTEMPT_ACCOUNTING =
      """
      SELECT d.id::text || ' attempt_count=' || d.attempt_count || ' attempts=' || count(a.id)
             || ' cycle_attempt_count=' || d.cycle_attempt_count || ' max=' || d.max_attempts
      FROM deliveries d
      LEFT JOIN delivery_attempts a ON a.project_id = d.project_id AND a.delivery_id = d.id
      GROUP BY d.project_id, d.id, d.attempt_count, d.cycle_attempt_count, d.max_attempts
      HAVING d.attempt_count <> count(a.id) OR d.cycle_attempt_count > d.max_attempts
      """;

  private static final String WORKER_SATURATED_ROWS =
      "SELECT count(*) FROM deliveries WHERE last_error_code = 'WORKER_SATURATED'";

  private final JdbcTemplate jdbc;
  private final Map<String, Integer> poolByOwner;
  private final long intervalMillis;
  private final Map<String, Integer> maxInFlightByOwner = new ConcurrentHashMap<>();
  private final AtomicInteger samples = new AtomicInteger();
  private final AtomicInteger maxWorkerSaturatedRows = new AtomicInteger();
  private final AtomicReference<String> violation = new AtomicReference<>();
  private final CountDownLatch stopped = new CountDownLatch(1);
  private final Thread thread;

  private InvariantSampler(JdbcTemplate jdbc, Map<String, Integer> poolByOwner, Duration interval) {
    if (interval.isNegative() || interval.isZero()) {
      throw new IllegalArgumentException("Sampling interval must be positive");
    }
    this.jdbc = jdbc;
    this.poolByOwner = Map.copyOf(poolByOwner);
    this.intervalMillis = interval.toMillis();
    Integer present = jdbc.queryForObject(INV4_CONSTRAINTS_PRESENT, Integer.class);
    if (present == null || present != 4) {
      throw new AssertionError(
          "INV-4 precondition: expected the 3 validated V10 constraints and uq_attempt_started,"
              + " found "
              + present);
    }
    this.thread = Thread.ofPlatform().daemon().name("invariant-sampler").start(this::run);
  }

  /**
   * Starts sampling.
   *
   * @param jdbc a connection source independent of every engine instance
   * @param poolByOwner each registered lease owner (instance id) and its worker pool size
   */
  static InvariantSampler start(JdbcTemplate jdbc, Map<String, Integer> poolByOwner) {
    return start(jdbc, poolByOwner, Duration.ofMillis(INTERVAL_MILLIS));
  }

  /**
   * Starts sampling every {@code interval} instead of every {@value #INTERVAL_MILLIS} ms. The R5.4
   * capacity benchmarks use a coarser interval so the sampler's own queries do not load the
   * database they measure; the invariants checked are the same, and {@link #close()} still checks
   * the end state.
   */
  static InvariantSampler start(
      JdbcTemplate jdbc, Map<String, Integer> poolByOwner, Duration interval) {
    return new InvariantSampler(jdbc, poolByOwner, interval);
  }

  /**
   * Largest {@code IN_PROGRESS} count observed for {@code owner}, 0 if never seen; fails with the
   * first violation if sampling has stopped at one.
   */
  int maxInFlight(String owner) {
    requireNoViolation();
    return maxInFlightByOwner.getOrDefault(owner, 0);
  }

  /** Largest number of rows observed with {@code last_error_code = 'WORKER_SATURATED'}. */
  int maxWorkerSaturatedRows() {
    requireNoViolation();
    return maxWorkerSaturatedRows.get();
  }

  int samples() {
    return samples.get();
  }

  /** One line for the scenario summary. */
  String summary() {
    return "samples="
        + samples()
        + " maxInFlight="
        + new HashMap<>(maxInFlightByOwner)
        + " maxWorkerSaturatedRows="
        + maxWorkerSaturatedRows.get()
        + " violation="
        + violation.get();
  }

  /** Stops sampling, checks the end state once more and fails on the first violation. */
  @Override
  public void close() {
    stopped.countDown();
    try {
      thread.join(JOIN_BOUND);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    if (violation.get() == null) {
      sample();
    }
    String first = violation.get();
    if (first != null) {
      throw new AssertionError("Execution invariant violated: " + first);
    }
  }

  /**
   * Sampling stops at the first violation, so a maximum read after one is incomplete: fail with the
   * violation instead of letting a scenario fail later on a smaller count without its reason.
   */
  private void requireNoViolation() {
    String first = violation.get();
    if (first != null) {
      throw new AssertionError("Execution invariant violated: " + first + " (" + summary() + ")");
    }
  }

  private void run() {
    try {
      do {
        sample();
      } while (violation.get() == null && !stopped.await(intervalMillis, TimeUnit.MILLISECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void sample() {
    try {
      firstRow("INV-1 endpoint with several IN_PROGRESS deliveries: ", INV1_ENDPOINT_EXCLUSION);
      inFlightPerOwner();
      firstRow("INV-3 delivery with several STARTED attempts: ", INV3_SINGLE_STARTED_ATTEMPT);
      firstRow("INV-5 attempt accounting: ", INV5_ATTEMPT_ACCOUNTING);
      Integer saturated = jdbc.queryForObject(WORKER_SATURATED_ROWS, Integer.class);
      maxWorkerSaturatedRows.accumulateAndGet(saturated == null ? 0 : saturated, Math::max);
      samples.incrementAndGet();
    } catch (RuntimeException failure) {
      violation.compareAndSet(null, "sampler query failed: " + failure);
    }
  }

  private void firstRow(String label, String sql) {
    List<String> rows = jdbc.queryForList(sql, String.class);
    if (!rows.isEmpty()) {
      violation.compareAndSet(null, label + rows.getFirst());
    }
  }

  private void inFlightPerOwner() {
    jdbc.query(
        INV2_IN_FLIGHT_PER_OWNER,
        rs -> {
          String owner = rs.getString("lease_owner");
          int inFlight = rs.getInt("in_flight");
          maxInFlightByOwner.merge(owner, inFlight, Math::max);
          Integer pool = poolByOwner.get(owner);
          if (pool == null) {
            violation.compareAndSet(
                null, "INV-2 " + inFlight + " IN_PROGRESS row(s) leased by unknown owner " + owner);
          } else if (inFlight > pool) {
            violation.compareAndSet(
                null, "INV-2 " + owner + " has " + inFlight + " IN_PROGRESS rows, pool " + pool);
          }
        });
  }
}
