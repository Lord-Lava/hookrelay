package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.support.SqlArrayValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EXPLAIN gate for claim statements 1 and 2 (remediation step R3.2, criterion H5; audit M-11;
 * remediation step R5.4b, finding F3).
 *
 * <p>Seeds 50,000 due deliveries on 1,000 endpoints of 10 projects, runs {@code EXPLAIN (ANALYZE,
 * BUFFERS, FORMAT JSON)} of {@link DeliveryStore#CLAIM_CANDIDATES} as a prepared statement with
 * both a custom and a generic plan, and asserts that a due index is scanned and that no sort takes
 * in the whole due set (measured as the rows its children emit, not its own output). The limit is
 * the over-selected one the store passes for sixteen free workers ({@value
 * DeliveryStore#CANDIDATE_OVERSELECTION} x 16). A second test proves that this gate rejects the
 * plan the statement gets without its indexes; a third explains statement 2 over those candidates.
 * The plan JSON is written to {@code build/reports/claim-plan/} as review evidence; execution time
 * is logged, never asserted.
 *
 * <p>The backlog is seeded once per class; every test runs on its own copy of it ({@link
 * UsesSeededFixture}), with the same rows and planner statistics.
 */
@UsesSeededFixture
class DeliveryClaimPlanIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(DeliveryClaimPlanIntegrationTest.class);

  private static final int PROJECTS = 10;
  private static final int ENDPOINTS_PER_PROJECT = 100;
  private static final int EVENTS_PER_PROJECT = 50;
  private static final int DUE_ROWS = PROJECTS * ENDPOINTS_PER_PROJECT * EVENTS_PER_PROJECT;
  private static final int FREE = 16;
  private static final int PER_PROJECT = 4;
  private static final int CANDIDATE_LIMIT = DeliveryStore.CANDIDATE_OVERSELECTION * FREE;

  /**
   * The due index statement 1 reads. Ruling X-12: of the two V12 due indexes the planner used only
   * this one, so remediation step R5.2 dropped {@code idx_deliveries_due_global} (V21); the
   * assertion below that no node scans it was green on V18, while it still existed.
   */
  private static final Set<String> DUE_INDEXES = Set.of("idx_deliveries_endpoint_due");

  private static final String DROPPED_GLOBAL_DUE_INDEX = "idx_deliveries_due_global";
  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "claim-plan");

  // ==================== PLAN SHAPE TESTS ====================

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenFiftyThousandDueRowsAcrossThousandEndpoints_whenExplainCandidates_thenPlanUsesDueIndexAndNoSortOverDueSet(
          String planCacheMode) throws SQLException, IOException {
    // Given
    useFixture("claimbacklog", this::seedDueBacklog);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE status='PENDING' AND next_attempt_at <= now()",
                Integer.class))
        .isEqualTo(DUE_ROWS);

    // When: statement 1 for sixteen free workers (over-selected), four per project, no saturated
    // project
    String planJson = explainCandidates(planCacheMode);

    // Then
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve(planCacheMode + ".json"), planJson);
    log.info(
        "claim candidates plan ({}): execution {} ms, due index scans {}, sorts (input/output) {}",
        planCacheMode,
        explain.path("Execution Time").asDouble(),
        nodes.stream()
            .filter(this::isDueIndexScan)
            .map(n -> n.path("Index Name").asString())
            .toList(),
        sortRows(nodes));

    // Ten projects of at most four heads each: 40 candidates, below the limit of 64
    assertThat(explain.path("Plan").path("Actual Rows").asDouble())
        .isEqualTo((double) Math.min(CANDIDATE_LIMIT, PROJECTS * PER_PROJECT));
    assertThat(nodes).anyMatch(this::isDueIndexScan);
    assertThat(nodes)
        .noneMatch(n -> n.path("Index Name").asString().equals(DROPPED_GLOBAL_DUE_INDEX));
    assertNoSortReadsTheDueSet(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenOverSelectedCandidates_whenExplainLockStatement_thenLocksFreeRowsInCandidateOrderWithoutScanningDeliveries(
          String planCacheMode) throws SQLException, IOException {
    // Given: the backlog and the candidates statement 1 returns for sixteen free workers
    useFixture("claimbacklog", this::seedDueBacklog);
    List<Map<String, Object>> candidates =
        jdbc.queryForList(
            DeliveryStore.CLAIM_CANDIDATES,
            new SqlArrayValue("uuid", new Object[0]),
            PER_PROJECT,
            CANDIDATE_LIMIT);
    assertThat(candidates).hasSize(PROJECTS * PER_PROJECT);

    // When: statement 2 over them, inside a rolled-back transaction (it takes row locks)
    String planJson = explainLock(planCacheMode, candidates);

    // Then: sixteen control rows locked through LockRows under the limit; the in-flight and
    // still-queued checks are index probes, never a scan of deliveries
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("lock-" + planCacheMode + ".json"), planJson);
    log.info(
        "claim lock plan ({}): execution {} ms, nodes {}",
        planCacheMode,
        explain.path("Execution Time").asDouble(),
        nodes.stream()
            .map(n -> n.path("Node Type").asString() + "/" + n.path("Index Name").asString())
            .toList());
    assertThat(explain.path("Plan").path("Node Type").asString()).isEqualTo("Limit");
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo((double) FREE);
    assertThat(nodes).anyMatch(n -> n.path("Node Type").asString().equals("LockRows"));
    assertThat(nodes)
        .noneMatch(n ->
            n.path("Node Type").asString().equals("Seq Scan")
                && n.path("Relation Name").asString().equals("deliveries"));
  }

  // ==================== GATE SENSITIVITY TESTS ====================

  /**
   * The sort gate must reject a plan that sorts the whole due set. With index scans disabled for
   * the one statement, each endpoint's head probe becomes a top-N sort over a sequential scan:
   * across its 1,000 loops it takes in all 50,000 due rows but emits only 1,000, so a gate on the
   * sort's own {@code Actual Rows} would pass it. The gate measures what flows into each sort.
   */
  @Test
  void givenIndexScansDisabled_whenSortGateChecksTheClaimPlan_thenWholeDueSetSortRejected()
      throws SQLException {
    // Given: statement 1 planned without its due indexes
    useFixture("claimbacklog", this::seedDueBacklog);
    JsonNode explain =
        JsonMapper.builder().build().readTree(explainCandidates("force_custom_plan", false)).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    log.info(
        "claim candidates plan without index scans: execution {} ms, sorts (input/output) {}",
        explain.path("Execution Time").asDouble(),
        sortRows(nodes));
    assertThat(nodes)
        .filteredOn(DeliveryClaimPlanIntegrationTest::isSort)
        .as("a sort that takes in every due row but reports fewer as its own output")
        .anySatisfy(sort -> {
          assertThat(sortInputRows(sort)).isEqualTo(DUE_ROWS);
          assertThat(processedRows(sort)).isLessThan(DUE_ROWS);
        });

    // When / Then
    assertThatThrownBy(() -> assertNoSortReadsTheDueSet(nodes))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("rows into");
  }

  // ==================== HELPERS ====================

  /** Ten projects x 100 endpoints x 50 events, every delivery due within the last hour. */
  private void seedDueBacklog() {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO projects(id,organization_id,name,environment)
          SELECT gen_random_uuid(), ?, 'plan-' || g, 'development' FROM generate_series(1, ?) g
          """,
          organizationId,
          PROJECTS);
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version)
          SELECT gen_random_uuid(), p.id, 'https://8.8.8.8/plan-' || g, 'synthetic-ciphertext',
            decode(repeat('00', 12), 'hex'), 'v1'
          FROM projects p CROSS JOIN generate_series(1, ?) g WHERE p.name LIKE 'plan-%'
          """,
          ENDPOINTS_PER_PROJECT);
      jdbc.update(
          """
          INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id)
          SELECT e.project_id, e.id FROM endpoints e JOIN projects p ON p.id = e.project_id
          WHERE p.name LIKE 'plan-%'
          """);
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
          SELECT gen_random_uuid(), p.id, 'plan.created', '{}', repeat('a', 64)
          FROM projects p CROSS JOIN generate_series(1, ?) g WHERE p.name LIKE 'plan-%'
          """,
          EVENTS_PER_PROJECT);
      jdbc.update(
          """
          CREATE TEMPORARY TABLE plan_seed ON COMMIT DROP AS
          SELECT gen_random_uuid() AS id, ev.project_id, ev.id AS event_id, en.id AS endpoint_id,
            clock_timestamp() - interval '1 hour'
              + (abs(hashtext(en.id::text || ev.id::text)) % 3000) * interval '1 second' AS due
          FROM events ev JOIN endpoints en ON en.project_id = ev.project_id
          WHERE ev.event_type = 'plan.created'
          """);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT id, project_id, event_id, endpoint_id, 'https://8.8.8.8/plan', 'PENDING', 0, due,
            0, 0, clock_timestamp() - interval '2 hours', clock_timestamp() + interval '22 hours',
            'v1', 8
          FROM plan_seed
          """);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT project_id, id, 0, clock_timestamp() - interval '2 hours',
            clock_timestamp() + interval '22 hours', 'v1', 8
          FROM plan_seed
          """);
    });
    jdbc.execute("ANALYZE deliveries, endpoints, endpoint_dispatch_controls");
  }

  /**
   * Prepares statement 1 as the store issues it (its three JDBC placeholders become {@code $1} to
   * {@code $3}) and explains one execution under {@code planCacheMode}.
   */
  private String explainCandidates(String planCacheMode) throws SQLException {
    return explainCandidates(planCacheMode, true);
  }

  /**
   * As {@link #explainCandidates(String)}; with {@code indexScans} false, index, index-only and
   * bitmap scans and parallel workers are disabled for this session only (the test data source
   * opens a fresh connection per call, closed afterwards).
   */
  private String explainCandidates(String planCacheMode, boolean indexScans) throws SQLException {
    String prepared = DeliveryStore.CLAIM_CANDIDATES;
    for (int parameter = 1; parameter <= 3; parameter++) {
      prepared = prepared.replaceFirst("\\?", "\\$" + parameter);
    }
    assertThat(prepared).doesNotContain("?");
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("PREPARE claim_candidates(uuid[], integer, integer) AS " + prepared);
      statement.execute("SET plan_cache_mode = " + planCacheMode);
      if (!indexScans) {
        statement.execute("SET enable_indexscan = off");
        statement.execute("SET enable_indexonlyscan = off");
        statement.execute("SET enable_bitmapscan = off");
        statement.execute("SET max_parallel_workers_per_gather = 0");
      }
      try (ResultSet plan =
          statement.executeQuery(
              "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE claim_candidates('{}', "
                  + PER_PROJECT
                  + ", "
                  + CANDIDATE_LIMIT
                  + ")")) {
        assertThat(plan.next()).isTrue();
        return plan.getString(1);
      }
    }
  }

  /**
   * Prepares statement 2 as the store issues it and explains one execution for {@code candidates}
   * under {@code planCacheMode}, in a transaction that is rolled back afterwards. The arrays are
   * literals built from generated UUIDs, never from input.
   */
  private String explainLock(String planCacheMode, List<Map<String, Object>> candidates)
      throws SQLException {
    String prepared = DeliveryStore.LOCK_ENDPOINT_CONTROLS;
    for (int parameter = 1; parameter <= 4; parameter++) {
      prepared = prepared.replaceFirst("\\?", "\\$" + parameter);
    }
    assertThat(prepared).doesNotContain("?");
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE lock_controls(uuid[], uuid[], uuid[], integer) AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE lock_controls("
                    + uuidArrayLiteral(candidates, "project_id")
                    + ", "
                    + uuidArrayLiteral(candidates, "endpoint_id")
                    + ", "
                    + uuidArrayLiteral(candidates, "id")
                    + ", "
                    + FREE
                    + ")")) {
          assertThat(plan.next()).isTrue();
          return plan.getString(1);
        }
      } finally {
        connection.rollback();
      }
    }
  }

  private static String uuidArrayLiteral(List<Map<String, Object>> rows, String column) {
    return rows.stream()
        .map(row -> UUID.fromString(row.get(column).toString()).toString())
        .collect(Collectors.joining(",", "'{", "}'::uuid[]"));
  }

  private boolean isDueIndexScan(JsonNode node) {
    String type = node.path("Node Type").asString();
    return (type.equals("Index Scan") || type.equals("Index Only Scan"))
        && DUE_INDEXES.contains(node.path("Index Name").asString());
  }

  /**
   * The H5 sort gate: no sort node, plain or incremental, may take in the whole due set. A sort's
   * input is what its children emit over all their loops; its own {@code Actual Rows} counts only
   * its output, which a {@code LIMIT} above a top-N sort keeps small however much it read.
   */
  private static void assertNoSortReadsTheDueSet(List<JsonNode> nodes) {
    assertThat(nodes)
        .filteredOn(DeliveryClaimPlanIntegrationTest::isSort)
        .allSatisfy(sort ->
            assertThat(sortInputRows(sort))
                .as(
                    "rows into %s (output %s)",
                    sort.path("Node Type").asString(), processedRows(sort))
                .isLessThan(DUE_ROWS));
  }

  private static boolean isSort(JsonNode node) {
    String type = node.path("Node Type").asString();
    return type.equals("Sort") || type.equals("Incremental Sort");
  }

  /** Rows flowing into {@code node}: the sum of its children's rows over all their loops. */
  private static double sortInputRows(JsonNode node) {
    double rows = 0;
    for (JsonNode child : node.path("Plans")) {
      rows += processedRows(child);
    }
    return rows;
  }

  private static List<String> sortRows(List<JsonNode> nodes) {
    return nodes.stream()
        .filter(DeliveryClaimPlanIntegrationTest::isSort)
        .map(sort -> sortInputRows(sort) + "/" + processedRows(sort))
        .toList();
  }

  /** Rows a node handled over all its loops. */
  private static double processedRows(JsonNode node) {
    return node.path("Actual Rows").asDouble()
        * Math.max(1.0, node.path("Actual Loops").asDouble());
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }
}
