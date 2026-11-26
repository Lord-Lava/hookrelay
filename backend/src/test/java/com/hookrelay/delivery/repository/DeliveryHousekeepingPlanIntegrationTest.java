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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EXPLAIN gate for the horizon-expiry batch (remediation step R3.3, audit M-31).
 *
 * <p>Seeds 20,000 queued deliveries whose cycle deadline lies in the future, so a tick finds
 * nothing to expire, and runs {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} of {@link
 * DeliveryStore#EXPIRE_HORIZONS} as a prepared statement with a custom and a generic plan. The
 * selection must bound its scan with the deadline as an index condition on {@code
 * idx_deliveries_cycle_deadline}; no node may discard the queued rows one by one. With {@code
 * clock_timestamp()} in the selection (a volatile function, never an index condition) PostgreSQL
 * 18.7 read and filtered every queued row on each idle tick. The plan JSON is written to {@code
 * build/reports/housekeeping-plan/} as review evidence.
 */
class DeliveryHousekeepingPlanIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final int QUEUED_ROWS = 20_000;
  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "housekeeping-plan");

  // ==================== PLAN SHAPE TESTS ====================

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenTwentyThousandQueuedRowsNoneExpired_whenExplainExpireHorizons_thenDeadlineIsAnIndexBound(
          String planCacheMode) throws SQLException, IOException {
    // Given
    seedQueuedInsideDeadline();

    // When
    String planJson = explainExpireHorizons(planCacheMode);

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
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE status='PENDING'", Integer.class))
        .isEqualTo(QUEUED_ROWS);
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
   * Prepares the expiry statement as the store issues it (its one JDBC placeholder becomes {@code
   * $1}) and explains one execution with a batch of 500 under {@code planCacheMode}, inside a
   * transaction that is rolled back.
   */
  private String explainExpireHorizons(String planCacheMode) throws SQLException {
    String prepared = DeliveryStore.EXPIRE_HORIZONS.replaceFirst("\\?", "\\$1");
    assertThat(prepared).doesNotContain("?");
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE expire_horizons(integer) AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE expire_horizons(500)")) {
          assertThat(plan.next()).isTrue();
          return plan.getString(1);
        }
      } finally {
        connection.rollback();
      }
    }
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }
}
