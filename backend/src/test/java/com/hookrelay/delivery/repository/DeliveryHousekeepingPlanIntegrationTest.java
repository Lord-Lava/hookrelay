package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.support.SqlArrayValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EXPLAIN gates for the horizon-expiry batch (remediation step R3.3, audit M-31) and the endpoint
 * reconciliation batch (remediation step R4.2, ADR-019).
 *
 * <p>Seeds 20,000 queued deliveries whose cycle deadline lies in the future, so a tick finds
 * nothing to expire, and runs {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} of {@link
 * DeliveryStore#EXPIRE_HORIZONS} as a prepared statement with a custom and a generic plan. The
 * selection must bound its scan with the deadline as an index condition on {@code
 * idx_deliveries_cycle_deadline}; no node may discard the queued rows one by one. With {@code
 * clock_timestamp()} in the selection (a volatile function, never an index condition) PostgreSQL
 * 18.7 read and filtered every queued row on each idle tick.
 *
 * <p>The reconciliation gate seeds 100,000 deliveries (about half of them non-terminal) on 1,000
 * endpoints of four projects, plus 9,000 endpoints of nine more projects with no delivery, 10,000
 * endpoints in all. Every endpoint was re-encrypted a minute ago (its {@code updated_at} is recent,
 * as after a fleet re-encryption or rotation) and the URL of ten of them changed a minute ago. The
 * gate explains {@link DeliveryStore#RECONCILE_STALE_DESTINATIONS}: exactly the ten endpoints whose
 * URL changed must be read, through {@code idx_endpoints_url_changed_at} (V16, remediation step
 * R4.2b and the PR #26 review, issues 6 and 9), never with a sequential scan, and they must drive
 * index lookups on {@code idx_deliveries_endpoint_active}, so the cost follows recent URL changes
 * and neither the queue depth nor other endpoint writes. The fixture runs with realistic short URLs
 * and with long ones, because the row width decides how many pages a sequential scan would read.
 * The plans (JSON and text) are written to {@code build/reports/housekeeping-plan/} as review
 * evidence.
 *
 * <p>The deleted-endpoint sweep gate (remediation step R4.4, ADR-019) seeds 100,000 deliveries on
 * 1,000 endpoints, of which 300 were deleted three days ago (their queued rows already cancelled,
 * the steady state after a deletion), 10 a minute ago (with queued rows left, as a racing fan-out
 * leaves them) and 100 eight days ago (outside the window), and explains {@link
 * DeliveryStore#CANCEL_DELETED_ENDPOINTS_QUEUED}: the 310 endpoints deleted within the window must
 * drive one index probe each on {@code idx_deliveries_endpoint_active}, and no node may read the
 * deliveries table or its primary key in full. With that many recent deletions a plain join ordered
 * by {@code d.id} walked {@code deliveries_pkey} through every delivery.
 *
 * <p>Each of the four workloads is seeded once per class; every test runs on its own copy of its
 * workload ({@link UsesSeededFixture}), with the same rows and planner statistics. The explained
 * statements run in rolled-back transactions as before, so a copy is never changed either.
 */
@UsesSeededFixture
class DeliveryHousekeepingPlanIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final int QUEUED_ROWS = 20_000;
  private static final int RECONCILE_DELIVERIES = 100_000;
  private static final int RECONCILE_ENDPOINTS = 10_000;
  private static final int RECENTLY_EDITED_ENDPOINTS = 10;
  private static final int SWEEP_ENDPOINTS_IN_WINDOW = 310;
  private static final int SWEEP_QUEUED_LEFT_ENDPOINTS = 10;

  /**
   * The reconciliation workload's fixed status mix per endpoint (100 deliveries each, assigned by
   * event order, not at random): 50 DELIVERED, 30 PENDING, 15 RETRY_SCHEDULED, 5 IN_PROGRESS.
   */
  private static final int QUEUED_PER_ENDPOINT = 45;

  private static final int NON_TERMINAL_PER_ENDPOINT = 50;

  /** Half of each recently edited endpoint's non-terminal deliveries keep the old URL. */
  private static final int STALE_DELIVERIES =
      RECENTLY_EDITED_ENDPOINTS * NON_TERMINAL_PER_ENDPOINT / 2;

  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "housekeeping-plan");

  // ==================== PLAN SHAPE TESTS ====================

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenTwentyThousandQueuedRowsNoneExpired_whenExplainExpireHorizons_thenDeadlineIsAnIndexBound(
          String planCacheMode) throws SQLException, IOException {
    // Given
    useFixture("expiryqueued", this::seedQueuedInsideDeadline);

    // When
    ExplainedExpiry explained = explainExpireHorizons(planCacheMode);
    String planJson = explained.planJson();

    // Then
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve(planCacheMode + ".json"), planJson);

    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(1.0);
    assertThat(nodes)
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString()).isEqualTo("idx_deliveries_cycle_deadline");
          assertThat(node.path("Index Cond").asString()).contains("cycle_deadline");
        });
    assertThat(nodes)
        .allSatisfy(node ->
            assertThat(node.path("Rows Removed by Filter").asDouble())
                .as("rows discarded by %s", node.path("Node Type").asString())
                .isLessThan(QUEUED_ROWS / 10.0));
    // Then: the executed statement expired nothing. EXPLAIN ANALYZE runs the UPDATE, so this is
    // read from the plan and inside its transaction, before the rollback restores the fixture.
    assertThat(nodes)
        .filteredOn(node ->
            node.path("Node Type").asString().equals("ModifyTable")
                && node.path("Relation Name").asString().equals("deliveries"))
        .singleElement()
        .satisfies(update -> {
          assertThat(update.path("Operation").asString()).isEqualTo("Update");
          assertThat(update.path("Actual Rows").asDouble()).as("deliveries expired").isZero();
        });
    assertThat(explained.pendingBeforeRollback())
        .as("PENDING deliveries inside the explained transaction")
        .isEqualTo(QUEUED_ROWS);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE status='PENDING'", Integer.class))
        .as("fixture unchanged after the rollback")
        .isEqualTo(QUEUED_ROWS);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}, {1} URLs")
  @CsvSource({
    "force_custom_plan, SHORT",
    "force_generic_plan, SHORT",
    "force_custom_plan, LONG",
    "force_generic_plan, LONG"
  })
  void
      givenTenUrlChangesAfterFleetReencryption_whenExplainReconcile_thenOnlyThoseEndpointsReadThroughUrlChangeIndex(
          String planCacheMode, UrlWidth urlWidth) throws SQLException, IOException {
    // Given
    int stale =
        useFixture(
            "reconcile" + urlWidth.name().toLowerCase(),
            Integer.class,
            () -> seedReconcileWorkload(urlWidth, true));

    // When
    String planJson =
        explain(DeliveryStore.RECONCILE_STALE_DESTINATIONS, "reconcile", planCacheMode, "JSON");
    String planText =
        explain(DeliveryStore.RECONCILE_STALE_DESTINATIONS, "reconcile", planCacheMode, "TEXT");

    // Then
    String report = "reconcile-" + planCacheMode + "-" + urlWidth.name().toLowerCase();
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve(report + ".json"), planJson);
    Files.writeString(PLAN_DIRECTORY.resolve(report + ".txt"), planText);
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);

    assertThat(stale).isEqualTo(STALE_DELIVERIES);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoints WHERE updated_at > clock_timestamp() - interval '1 hour'",
                Integer.class))
        .as("every endpoint written recently (fleet re-encryption)")
        .isEqualTo(RECONCILE_ENDPOINTS);
    assertThat(nodes)
        .as("endpoints read through idx_endpoints_url_changed_at, only the ten whose URL changed")
        .filteredOn(node -> node.path("Relation Name").asString().equals("endpoints"))
        .singleElement()
        .satisfies(node -> {
          assertThat(node.path("Node Type").asString()).isEqualTo("Index Scan");
          assertThat(node.path("Index Name").asString()).isEqualTo("idx_endpoints_url_changed_at");
          assertThat(node.path("Index Cond").asString()).contains("url_changed_at");
          assertThat(node.path("Actual Rows").asDouble() * node.path("Actual Loops").asDouble())
              .isEqualTo(RECENTLY_EDITED_ENDPOINTS);
        });
    assertThat(nodes)
        .as("deliveries looked up per endpoint whose URL changed")
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString())
              .isEqualTo("idx_deliveries_endpoint_active");
          assertThat(node.path("Index Cond").asString()).contains("endpoint_id");
          assertThat(node.path("Actual Loops").asDouble()).isEqualTo(RECENTLY_EDITED_ENDPOINTS);
        });
    assertThat(nodes)
        .as("no node reads the whole endpoints table")
        .noneSatisfy(node -> {
          assertThat(node.path("Relation Name").asString()).isEqualTo("endpoints");
          assertThat(node.path("Node Type").asString()).isEqualTo("Seq Scan");
        });
    assertThat(nodes)
        .as("no scan reads the deliveries table, or one of its indexes, without an index condition")
        .noneSatisfy(node -> {
          assertThat(node.path("Relation Name").asString()).isEqualTo("deliveries");
          assertThat(node.path("Node Type").asString())
              .isIn("Seq Scan", "Index Scan", "Index Only Scan", "Bitmap Heap Scan");
          assertThat(node.path("Index Cond").isMissingNode()).isTrue();
          assertThat(node.path("Recheck Cond").isMissingNode()).isTrue();
        });
    assertThat(nodes)
        .allSatisfy(node ->
            assertThat(node.path("Rows Removed by Filter").asDouble())
                .as("rows discarded by %s", node.path("Node Type").asString())
                .isLessThan(RECONCILE_DELIVERIES / 20.0));
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenThirtyPercentOfEndpointsDeletedRecently_whenExplainDeletedEndpointSweep_thenDeletedEndpointsDriveEndpointActiveIndexProbes(
          String planCacheMode) throws SQLException, IOException {
    // Given
    int queuedLeft = useFixture("sweepdeleted", Integer.class, this::seedDeletedEndpointWorkload);

    // When
    String planJson =
        explain(
            DeliveryStore.CANCEL_DELETED_ENDPOINTS_QUEUED, "sweep_deleted", planCacheMode, "JSON");
    String planText =
        explain(
            DeliveryStore.CANCEL_DELETED_ENDPOINTS_QUEUED, "sweep_deleted", planCacheMode, "TEXT");

    // Then
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(
        PLAN_DIRECTORY.resolve("deleted-endpoint-sweep-" + planCacheMode + ".json"), planJson);
    Files.writeString(
        PLAN_DIRECTORY.resolve("deleted-endpoint-sweep-" + planCacheMode + ".txt"), planText);
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);

    // Exactly ten endpoints' queued rows, which fit in one batch of 500
    assertThat(queuedLeft)
        .isEqualTo(SWEEP_QUEUED_LEFT_ENDPOINTS * QUEUED_PER_ENDPOINT)
        .isLessThan(500);
    assertThat(nodes)
        .as("endpoints read with the deleted_at filter")
        .anySatisfy(node -> {
          assertThat(node.path("Relation Name").asString()).isEqualTo("endpoints");
          assertThat(node.path("Filter").asString() + node.path("Index Cond").asString())
              .contains("deleted_at");
          assertThat(node.path("Actual Rows").asDouble() * node.path("Actual Loops").asDouble())
              .isEqualTo(SWEEP_ENDPOINTS_IN_WINDOW);
        });
    assertThat(nodes)
        .as("deliveries probed once per endpoint deleted within the window")
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString())
              .isEqualTo("idx_deliveries_endpoint_active");
          assertThat(node.path("Index Cond").asString()).contains("endpoint_id");
          assertThat(node.path("Actual Loops").asDouble()).isEqualTo(SWEEP_ENDPOINTS_IN_WINDOW);
        });
    assertThat(nodes)
        .as("no scan reads the deliveries table, or one of its indexes, without an index condition")
        .noneSatisfy(node -> {
          assertThat(node.path("Relation Name").asString()).isEqualTo("deliveries");
          assertThat(node.path("Node Type").asString())
              .isIn("Seq Scan", "Index Scan", "Index Only Scan", "Bitmap Heap Scan");
          assertThat(node.path("Index Cond").isMissingNode()).isTrue();
          assertThat(node.path("Recheck Cond").isMissingNode()).isTrue();
        });
    assertThat(nodes)
        .allSatisfy(node ->
            assertThat(node.path("Rows Removed by Filter").asDouble())
                .as("rows discarded by %s", node.path("Node Type").asString())
                .isLessThan(RECONCILE_DELIVERIES / 20.0));
  }

  // ==================== HELPERS ====================

  /** 20,000 PENDING deliveries on 200 endpoints, deadlines 1 to 23 hours ahead. */
  private void seedQueuedInsideDeadline() {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version)
          SELECT gen_random_uuid(), ?, 'https://8.8.8.8/plan-' || g, 'synthetic-ciphertext',
            decode(repeat('00', 12), 'hex'), 'v1'
          FROM generate_series(1, 200) g
          """,
          project);
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), ?, 'plan.created', '{}', repeat('a', 64)
          FROM generate_series(1, 100) g
          """,
          project);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT gen_random_uuid(), ev.project_id, ev.id, en.id, en.url, 'PENDING', 0,
            clock_timestamp(), 0, 0, clock_timestamp() - interval '1 hour',
            clock_timestamp() + interval '1 hour' + random() * interval '22 hours', 'v1', 8
          FROM events ev JOIN endpoints en ON en.project_id = ev.project_id
          WHERE ev.event_type = 'plan.created'
          """);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries
          """);
    });
    jdbc.execute("ANALYZE deliveries, endpoints, delivery_cycles");
  }

  /**
   * 100,000 deliveries on 1,000 endpoints of four projects (250 endpoints and 100 events each), and
   * optionally 9,000 endpoints of nine more projects (1,000 each, the endpoint cap) with no
   * delivery. Each delivering endpoint's deliveries get a fixed status mix by event order: 50
   * {@code DELIVERED}, 30 {@code PENDING}, 15 {@code RETRY_SCHEDULED} and 5 {@code IN_PROGRESS}.
   * Every endpoint's URL last changed three days ago except ten (among the delivering ones), whose
   * URL changed a minute ago; exactly half of those ten endpoints' non-terminal deliveries (every
   * second one by event order) still carry the old URL. Then every endpoint is re-encrypted as
   * {@code SigningSecretReencryptionService} does it (new ciphertext, format 2, {@code updated_at}
   * a minute ago). The counts are deterministic, so the gates' fixture assertions are exact.
   *
   * @param urlWidth realistic short URLs or long ones
   * @param quietEndpoints whether to add the 9,000 endpoints without deliveries
   * @return the number of stale non-terminal deliveries
   */
  private int seedReconcileWorkload(UrlWidth urlWidth, boolean quietEndpoints) {
    for (int index = 0; index < 3; index++) {
      UUID other = UUID.randomUUID();
      seedProject(other, organizationId, other.toString());
    }
    List<UUID> quietProjects = new ArrayList<>();
    for (int index = 0; index < (quietEndpoints ? 9 : 0); index++) {
      UUID quiet = UUID.randomUUID();
      seedProject(quiet, organizationId, quiet.toString());
      quietProjects.add(quiet);
    }
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version)
          SELECT gen_random_uuid(), p.id, %s,
            'synthetic-ciphertext', decode(repeat('00', 12), 'hex'), 'v1'
          FROM projects p CROSS JOIN generate_series(1, 250) g
          WHERE p.id <> ALL (?)
          """
              .formatted(urlWidth.urlExpression),
          new SqlArrayValue("uuid", quietProjects.toArray()));
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version)
          SELECT gen_random_uuid(), p.id, %s,
            'synthetic-ciphertext', decode(repeat('00', 12), 'hex'), 'v1'
          FROM projects p CROSS JOIN generate_series(1, 1000) g
          WHERE p.id = ANY (?)
          """
              .formatted(urlWidth.urlExpression),
          new SqlArrayValue("uuid", quietProjects.toArray()));
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), p.id, 'plan.reconcile', '{}', repeat('a', 64)
          FROM projects p CROSS JOIN generate_series(1, 100) g
          WHERE p.id <> ALL (?)
          """,
          new SqlArrayValue("uuid", quietProjects.toArray()));
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,lease_owner,lease_token,lease_expires_at,cycle_number,
            cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts,
            terminal_at)
          SELECT gen_random_uuid(), x.project_id, x.event_id, x.endpoint_id, x.url, s.status,
            CASE WHEN s.status IN ('DELIVERED','IN_PROGRESS') THEN 1 ELSE 0 END,
            CASE WHEN s.status IN ('PENDING','RETRY_SCHEDULED')
                 THEN clock_timestamp() + interval '1 hour' END,
            CASE WHEN s.status = 'IN_PROGRESS' THEN 'plan-node' END,
            CASE WHEN s.status = 'IN_PROGRESS' THEN gen_random_uuid() END,
            CASE WHEN s.status = 'IN_PROGRESS' THEN clock_timestamp() + interval '1 minute' END,
            0,
            CASE WHEN s.status IN ('DELIVERED','IN_PROGRESS') THEN 1 ELSE 0 END,
            clock_timestamp() - interval '1 hour', clock_timestamp() + interval '23 hours', 'v1', 8,
            CASE WHEN s.status = 'DELIVERED' THEN clock_timestamp() END
          FROM (
            SELECT ev.project_id, ev.id AS event_id, en.id AS endpoint_id, en.url,
              row_number() OVER (PARTITION BY en.id ORDER BY ev.id) % 20 AS bucket
            FROM events ev JOIN endpoints en ON en.project_id = ev.project_id
            WHERE ev.event_type = 'plan.reconcile'
          ) x
          CROSS JOIN LATERAL (
            SELECT CASE WHEN x.bucket < 10 THEN 'DELIVERED' WHEN x.bucket < 16 THEN 'PENDING'
                        WHEN x.bucket < 19 THEN 'RETRY_SCHEDULED' ELSE 'IN_PROGRESS' END AS status
          ) s
          """);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, cycle_started_at, cycle_deadline, policy_version, max_attempts
          FROM deliveries
          """);
      jdbc.update(
          """
          UPDATE endpoints SET url_changed_at = clock_timestamp() - interval '3 days',
            updated_at = clock_timestamp() - interval '3 days'
          """);
      jdbc.update(
          """
          UPDATE endpoints SET url = url || '-moved', url_changed_at = clock_timestamp() - interval '1 minute',
            updated_at = clock_timestamp() - interval '1 minute'
          WHERE id IN (SELECT id FROM endpoints WHERE project_id <> ALL (?) ORDER BY id LIMIT ?)
          """,
          new SqlArrayValue("uuid", quietProjects.toArray()),
          RECENTLY_EDITED_ENDPOINTS);
      jdbc.update(
          """
          WITH ranked AS (
            SELECT d.project_id, d.id,
              row_number() OVER (PARTITION BY d.endpoint_id ORDER BY d.event_id) AS n
            FROM deliveries d JOIN endpoints e
              ON e.project_id = d.project_id AND e.id = d.endpoint_id
            WHERE e.url LIKE '%-moved' AND d.status IN ('PENDING','RETRY_SCHEDULED','IN_PROGRESS')
          )
          UPDATE deliveries d SET destination_url = e.url
          FROM ranked r, endpoints e
          WHERE d.project_id = r.project_id AND d.id = r.id AND r.n % 2 = 0
            AND e.project_id = d.project_id AND e.id = d.endpoint_id
          """);
    });
    // A fleet re-encryption: SigningSecretReencryptionService's write, applied to every endpoint
    jdbc.update(
        """
        UPDATE endpoints SET signing_secret_ciphertext = repeat('c', 64), signing_secret_format = 2,
          updated_at = clock_timestamp() - interval '1 minute'
        """);
    jdbc.execute("ANALYZE deliveries, endpoints, delivery_cycles");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class))
        .isEqualTo(RECONCILE_DELIVERIES);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoints", Integer.class))
        .isEqualTo(quietEndpoints ? RECONCILE_ENDPOINTS : RECONCILE_ENDPOINTS - 9_000);
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM deliveries d JOIN endpoints e
          ON e.project_id = d.project_id AND e.id = d.endpoint_id
        WHERE d.status IN ('PENDING','RETRY_SCHEDULED','IN_PROGRESS') AND d.destination_url <> e.url
        """,
        Integer.class);
  }

  /**
   * The reconciliation workload without quiet endpoints ({@link #seedReconcileWorkload}: 100,000
   * deliveries on 1,000 endpoints, 45 of each endpoint's deliveries queued). Then 300 endpoints are
   * deleted three days ago with their queued rows cancelled, 10 a minute ago with their queued rows
   * left queued, and 100 eight days ago.
   *
   * @return the number of queued deliveries of the ten recently deleted endpoints
   */
  private int seedDeletedEndpointWorkload() {
    seedReconcileWorkload(UrlWidth.LONG, false);
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          WITH ranked AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM endpoints)
          UPDATE endpoints e SET deleted_at = CASE
              WHEN r.n <= ? THEN clock_timestamp() - interval '1 minute'
              WHEN r.n <= ? THEN clock_timestamp() - interval '3 days'
              ELSE clock_timestamp() - interval '8 days' END
          FROM ranked r WHERE e.id = r.id AND r.n <= ?
          """,
          SWEEP_QUEUED_LEFT_ENDPOINTS,
          SWEEP_ENDPOINTS_IN_WINDOW,
          SWEEP_ENDPOINTS_IN_WINDOW + 100);
      jdbc.update(
          """
          UPDATE deliveries d
          SET status = 'CANCELLED', next_attempt_at = NULL, terminal_at = clock_timestamp(),
              last_error_code = 'ENDPOINT_DELETED'
          FROM endpoints e
          WHERE e.project_id = d.project_id AND e.id = d.endpoint_id
            AND e.deleted_at < clock_timestamp() - interval '1 day'
            AND e.deleted_at > clock_timestamp() - interval '7 days'
            AND d.status IN ('PENDING','RETRY_SCHEDULED')
          """);
      jdbc.update(
          """
          UPDATE delivery_cycles c SET terminal_status = 'CANCELLED', terminal_at = d.terminal_at
          FROM deliveries d
          WHERE d.project_id = c.project_id AND d.id = c.delivery_id
            AND d.cycle_number = c.cycle_number AND d.status = 'CANCELLED'
          """);
    });
    jdbc.execute("ANALYZE deliveries, endpoints, delivery_cycles");
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM deliveries d JOIN endpoints e
          ON e.project_id = d.project_id AND e.id = d.endpoint_id
        WHERE e.deleted_at > clock_timestamp() - interval '1 hour'
          AND d.status IN ('PENDING','RETRY_SCHEDULED')
        """,
        Integer.class);
  }

  /**
   * Prepares {@code sql} as the store issues it (its JDBC placeholders, each the batch size, become
   * {@code $1}) and explains one execution with 500 under {@code planCacheMode} in {@code format},
   * inside a transaction that is rolled back.
   */
  private String explain(String sql, String name, String planCacheMode, String format)
      throws SQLException {
    String prepared = sql.replace("?", "$1");
    assertThat(prepared).doesNotContain("?");
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE " + name + "(integer) AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT " + format + ") EXECUTE " + name + "(500)")) {
          StringBuilder lines = new StringBuilder();
          while (plan.next()) {
            lines.append(plan.getString(1)).append('\n');
          }
          return lines.toString();
        }
      } finally {
        connection.rollback();
      }
    }
  }

  /**
   * Prepares the expiry statement as the store issues it (its one JDBC placeholder becomes {@code
   * $1}) and explains one execution with a batch of 500 under {@code planCacheMode}, inside a
   * transaction that is rolled back; the {@code PENDING} count is read in that transaction first.
   */
  private ExplainedExpiry explainExpireHorizons(String planCacheMode) throws SQLException {
    String prepared = DeliveryStore.EXPIRE_HORIZONS.replaceFirst("\\?", "\\$1");
    assertThat(prepared).doesNotContain("?");
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE expire_horizons(integer) AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        String planJson;
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE expire_horizons(500)")) {
          assertThat(plan.next()).isTrue();
          planJson = plan.getString(1);
        }
        try (ResultSet pending =
            statement.executeQuery("SELECT count(*) FROM deliveries WHERE status='PENDING'")) {
          assertThat(pending.next()).isTrue();
          return new ExplainedExpiry(planJson, pending.getInt(1));
        }
      } finally {
        connection.rollback();
      }
    }
  }

  /**
   * The expiry plan and the {@code PENDING} count read in the explained transaction, after the
   * statement ran and before the rollback.
   */
  private record ExplainedExpiry(String planJson, int pendingBeforeRollback) {}

  /**
   * Endpoint URL shapes of the reconciliation fixture, as SQL over project {@code p} and row {@code
   * g}.
   */
  enum UrlWidth {
    /** About 30 bytes, like {@code https://h12.example.com/hook}: the narrowest realistic rows. */
    SHORT("'https://h' || g || '.' || left(p.id::text, 8) || '.example.com/hook'"),
    /** About 80 bytes, with the project id in the path. */
    LONG("'https://8.8.8.8/reconcile-' || p.id || '-' || g");

    private final String urlExpression;

    UrlWidth(String urlExpression) {
      this.urlExpression = urlExpression;
    }
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }
}
