package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.hookrelay.delivery.repository.DeliveryStore.QueueStatistics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The delivery queue sample of the metrics sampler ({@link DeliveryStore#queueStatistics()},
 * remediation step R6.1, ADR-022) on the shared PostgreSQL: the counts and ages, their saturation,
 * the two-second statement timeout, the refusal to run inside a caller's transaction, and the
 * EXPLAIN gate of {@link DeliveryStore#QUEUE_STATISTICS}.
 *
 * <p>The plan gate seeds 100,000 delivered deliveries (the 30-day history that dominates the table)
 * next to a queue of 2,000 deliveries, 200 in progress and 500 dead letters on 50 endpoints of ten
 * projects, runs {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)} of the statement and writes the
 * plan (JSON and text) to {@code build/reports/queue-sample-plan/}. No node may read the deliveries
 * table sequentially; the dead letters must be counted through {@code idx_deliveries_dead_lettered}
 * (V24) and the oldest one read as its first entry (one row), and the statement must execute in
 * less than 50 ms. Without V24, PostgreSQL 18.7 skip-scans {@code idx_deliveries_history} once per
 * project and reads every dead letter to find the oldest.
 */
class DeliveryQueueStatisticsIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "queue-sample-plan");
  private static final int HISTORY_ROWS = 100_000;
  private static final int PLAN_PROJECTS = 10;
  private static final int PLAN_ENDPOINTS_PER_PROJECT = 5;
  private static final int PLAN_ENDPOINTS = PLAN_PROJECTS * PLAN_ENDPOINTS_PER_PROJECT;
  private static final int DEAD_LETTERS_PER_ENDPOINT = 10;
  private static final double PLAN_DEAD_LETTERS = PLAN_ENDPOINTS * DEAD_LETTERS_PER_ENDPOINT;
  private static final double EXECUTION_BUDGET_MS = 50.0;

  // ==================== COUNT AND AGE TESTS ====================

  @Test
  void givenEmptyQueue_whenSampled_thenCountsAndAgesAreZero() {
    // When
    QueueStatistics sample = deliveries.queueStatistics();

    // Then: zeros, never NaN or null, so a dashboard reads an empty queue as healthy
    assertThat(sample.queued()).isZero();
    assertThat(sample.due()).isZero();
    assertThat(sample.inProgress()).isZero();
    assertThat(sample.deadLettered()).isZero();
    assertThat(sample.oldestDueAgeSeconds()).isZero();
    assertThat(sample.oldestDeadLetteredAgeSeconds()).isZero();
    assertThat(sample.sampledAtEpochSeconds())
        .isCloseTo(Instant.now().getEpochSecond(), within(60.0));
  }

  @Test
  void givenQueuedDueInProgressAndDeadLetteredRows_whenSampled_thenCountsAndAgesMatch() {
    // Given: an active endpoint, a disabled one and a deleted one
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    UUID disabled = QueueFixture.endpoint(jdbc, project, false, false);
    UUID deleted = QueueFixture.endpoint(jdbc, project, true, true);
    QueueFixture.deliveries(jdbc, project, active, "PENDING", 2, "-10 minutes");
    QueueFixture.deliveries(jdbc, project, active, "RETRY_SCHEDULED", 1, "-1 minute");
    QueueFixture.deliveries(jdbc, project, active, "RETRY_SCHEDULED", 1, "1 hour");
    QueueFixture.deliveries(jdbc, project, disabled, "PENDING", 2, "-30 minutes");
    QueueFixture.deliveries(jdbc, project, deleted, "PENDING", 1, "-40 minutes");
    QueueFixture.deliveries(jdbc, project, active, "IN_PROGRESS", 1, "0 seconds");
    QueueFixture.deliveries(jdbc, project, active, "DEAD_LETTERED", 3, "-1 hour");
    QueueFixture.deliveries(jdbc, project, disabled, "DEAD_LETTERED", 1, "-2 hours");
    QueueFixture.deliveries(jdbc, project, active, "DELIVERED", 5, "-3 hours");
    QueueFixture.deliveries(jdbc, project, active, "CANCELLED", 2, "-4 hours");

    // When
    QueueStatistics sample = deliveries.queueStatistics();

    // Then: queued counts every endpoint; due and its age only active endpoints' due rows
    assertThat(sample.queued()).isEqualTo(7);
    assertThat(sample.due()).isEqualTo(3);
    assertThat(sample.inProgress()).isEqualTo(1);
    assertThat(sample.deadLettered()).isEqualTo(4);
    assertThat(sample.oldestDueAgeSeconds()).isBetween(600.0, 660.0);
    assertThat(sample.oldestDeadLetteredAgeSeconds()).isBetween(7_200.0, 7_260.0);
  }

  @Test
  void givenOnlyFutureAttempts_whenSampled_thenNothingDueAndAgeZero() {
    // Given
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    QueueFixture.deliveries(jdbc, project, active, "RETRY_SCHEDULED", 3, "5 minutes");

    // When
    QueueStatistics sample = deliveries.queueStatistics();

    // Then: an endpoint's earliest attempt in the future is never a negative age
    assertThat(sample.queued()).isEqualTo(3);
    assertThat(sample.due()).isZero();
    assertThat(sample.oldestDueAgeSeconds()).isZero();
  }

  @Test
  void givenMoreDeadLettersThanTheCap_whenSampled_thenCountSaturatesOneAboveTheCap() {
    // Given
    UUID active = QueueFixture.endpoint(jdbc, project, true, false);
    QueueFixture.deliveries(
        jdbc, project, active, "DEAD_LETTERED", DeliveryStore.QUEUE_COUNT_CAP + 10, "-1 day");

    // When
    QueueStatistics sample = deliveries.queueStatistics();

    // Then: the count stops reading at the cap; the age still comes from the oldest entry
    assertThat(sample.deadLettered()).isEqualTo(DeliveryStore.QUEUE_COUNT_CAP + 1L);
    assertThat(sample.oldestDeadLetteredAgeSeconds()).isBetween(86_400.0, 86_520.0);
  }

  // ==================== BOUNDED EXECUTION TESTS ====================

  @Test
  void givenCallerTransaction_whenSampled_thenRejectedWithoutQuerying() {
    // When / Then: SET LOCAL would change the caller's statement timeout
    assertThatThrownBy(() -> tx.executeWithoutResult(status -> deliveries.queueStatistics()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("caller's transaction");
  }

  @Test
  void givenDeliveriesTableLocked_whenSampled_thenStatementTimeoutFailsTheSampleWithinBound()
      throws SQLException {
    // Given: another session holds an ACCESS EXCLUSIVE lock on deliveries
    try (Connection locker = source.getConnection();
        Statement statement = locker.createStatement()) {
      locker.setAutoCommit(false);
      statement.execute("LOCK TABLE deliveries IN ACCESS EXCLUSIVE MODE");
      long started = System.nanoTime();

      // When / Then: the sample gives up after its two-second statement timeout
      assertThatThrownBy(deliveries::queueStatistics).isInstanceOf(DataAccessException.class);
      Duration waited = Duration.ofNanos(System.nanoTime() - started);
      assertThat(waited).isBetween(Duration.ofMillis(1_500), Duration.ofSeconds(10));
      locker.rollback();
    }
  }

  // ==================== PLAN TESTS ====================

  @Test
  void givenSamplerQuery_whenExplained_thenNoSeqScanOnDeliveries()
      throws SQLException, IOException {
    // Given
    seedPlanWorkload();

    // When
    String planJson = explain("JSON");
    String planText = explain("TEXT");

    // Then
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("queue-statistics.json"), planJson);
    Files.writeString(PLAN_DIRECTORY.resolve("queue-statistics.txt"), planText);
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);

    assertThat(nodes)
        .as("no node reads the deliveries table sequentially")
        .noneSatisfy(node -> {
          assertThat(node.path("Relation Name").asString()).isEqualTo("deliveries");
          assertThat(node.path("Node Type").asString()).isEqualTo("Seq Scan");
        });
    assertThat(nodes)
        .as("dead letters counted through idx_deliveries_dead_lettered (V24)")
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString()).isEqualTo("idx_deliveries_dead_lettered");
          assertThat(node.path("Actual Rows").asDouble()).isEqualTo(PLAN_DEAD_LETTERS);
        });
    assertThat(nodes)
        .as("oldest dead letter read as the first entry of idx_deliveries_dead_lettered")
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString()).isEqualTo("idx_deliveries_dead_lettered");
          assertThat(node.path("Actual Rows").asDouble()).isEqualTo(1.0);
        });
    assertThat(nodes)
        .as("due rows probed per endpoint through idx_deliveries_endpoint_due")
        .anySatisfy(node -> {
          assertThat(node.path("Index Name").asString()).isEqualTo("idx_deliveries_endpoint_due");
          assertThat(node.path("Index Cond").asString()).contains("endpoint_id");
        });
    assertThat(nodes)
        .allSatisfy(node ->
            assertThat(node.path("Rows Removed by Filter").asDouble())
                .as("rows discarded by %s", node.path("Node Type").asString())
                .isLessThan(HISTORY_ROWS / 20.0));
    assertThat(explain.path("Execution Time").asDouble())
        .as("execution time in ms")
        .isLessThan(EXECUTION_BUDGET_MS);
  }

  // ==================== HELPERS ====================

  /**
   * 10 projects with 5 endpoints each; every endpoint has 2,000 delivered deliveries, 20 due and 20
   * future queued deliveries, 4 in progress and 10 dead letters.
   */
  private void seedPlanWorkload() {
    for (int projectIndex = 0; projectIndex < PLAN_PROJECTS; projectIndex++) {
      UUID projectId = projectIndex == 0 ? project : UUID.randomUUID();
      if (projectIndex > 0) {
        seedProject(projectId, organizationId, projectId.toString());
      }
      for (int index = 0; index < PLAN_ENDPOINTS_PER_PROJECT; index++) {
        UUID endpointId = QueueFixture.endpoint(jdbc, projectId, true, false);
        QueueFixture.deliveries(
            jdbc, projectId, endpointId, "DELIVERED", HISTORY_ROWS / PLAN_ENDPOINTS, "-1 day");
        QueueFixture.deliveries(jdbc, projectId, endpointId, "PENDING", 20, "-5 minutes");
        QueueFixture.deliveries(jdbc, projectId, endpointId, "RETRY_SCHEDULED", 20, "10 minutes");
        QueueFixture.deliveries(jdbc, projectId, endpointId, "IN_PROGRESS", 4, "0 seconds");
        QueueFixture.deliveries(
            jdbc, projectId, endpointId, "DEAD_LETTERED", DEAD_LETTERS_PER_ENDPOINT, "-2 hours");
      }
    }
    jdbc.execute("ANALYZE deliveries, endpoints, delivery_cycles");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class))
        .isEqualTo(HISTORY_ROWS + PLAN_ENDPOINTS * 54);
  }

  /** Explains one execution of the sample in {@code format}; the statement only reads. */
  private String explain(String format) throws SQLException {
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement();
        ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT "
                    + format
                    + ") "
                    + DeliveryStore.QUEUE_STATISTICS)) {
      StringBuilder lines = new StringBuilder();
      while (plan.next()) {
        lines.append(plan.getString(1)).append('\n');
      }
      return lines.toString();
    }
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }
}
