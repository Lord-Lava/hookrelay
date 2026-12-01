package com.hookrelay.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.bench.BenchmarkReport.Floor;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.RunResult;
import com.hookrelay.bench.BenchmarkSupport.Summary;
import com.hookrelay.outbox.OutboxStatements;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Benchmark B2, the outbox claim plan at scale (remediation step R5.4; audit H-12): the audit's
 * dataset of 300,000 due PENDING rows, on which the original single-row claim ran a Seq Scan and an
 * 11.7 MB external sort for 43 ms per claim.
 *
 * <p>A schema of the shared PostgreSQL server migrated to the latest version is seeded with {@code
 * scripts/bench/sql/seed_outbox.sql} and analysed. Then {@code OutboxStore.claimBatch}'s statement
 * (batch 25) is explained with {@code EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)}, {@value
 * #EXPLAINS_PER_RUN} times per run, under both plan cache modes: the JDBC driver prepares the
 * statement server-side after a few executions and PostgreSQL may then pick the generic plan. Every
 * explain runs inside a transaction that is rolled back, so the dataset stays at 300,000 due rows.
 * The floor is the plan shape (no Sort, no Seq Scan of {@code outbox_messages}, no temp blocks);
 * the execution time is recorded.
 */
@Tag(Tags.BENCH)
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class ClaimPlanBenchmark {

  private static final Logger log = LoggerFactory.getLogger(ClaimPlanBenchmark.class);

  private static final PostgreSQLContainer POSTGRES = SharedContainers.postgres();
  private static final UUID PROJECT = UUID.fromString("8b0c7a5e-5d6f-4c41-9a43-3f6f2f7f0b01");
  private static final int DUE_ROWS = 300_000;
  private static final int PAYLOAD_BYTES = 1024;
  private static final int EXPLAINS_PER_RUN = 20;
  private static final String CLAIM_ARGUMENTS = "25, 'bench-explain', 30";
  private static final List<String> PLAN_CACHE_MODES =
      List.of("force_custom_plan", "force_generic_plan");

  private DriverManagerDataSource source;
  private JdbcTemplate jdbc;
  private String schema;

  @BeforeEach
  void createSchema() {
    schema = "bench_" + UUID.randomUUID().toString().replace("-", "");
    source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema="
                + schema,
            POSTGRES.getUsername(),
            POSTGRES.getPassword());
    jdbc = new JdbcTemplate(source);
    // The schema name is generated locally, never derived from external input.
    jdbc.execute("CREATE SCHEMA " + schema);
    Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
  }

  @AfterEach
  void dropSchema() {
    if (jdbc != null) {
      jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }

  // ==================== PLAN AT SCALE ====================

  @Test
  void
      givenThreeHundredThousandDueRows_whenExplainAnalyzeClaim_thenIndexOrderedPlanNoTempBlocksAndLatencyRecorded()
          throws Exception {
    // Given: the audit's dataset, analysed
    BenchSql.run(
        jdbc,
        "seed_outbox.sql",
        Map.of("rows", DUE_ROWS, "payload_bytes", PAYLOAD_BYTES, "project_id", PROJECT));
    jdbc.execute("ANALYZE outbox_messages");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status = 'PENDING' AND available_at <= now()",
                Long.class))
        .isEqualTo(DUE_ROWS);

    for (String mode : PLAN_CACHE_MODES) {
      // When: warm-up plus three runs of 20 explains each
      List<Explained> explained = new ArrayList<>();
      List<Run> runs =
          BenchmarkSupport.measure((index, warmup) -> explainRun(mode, explained, warmup));

      // Then: the report first, then the plan-shape floor over every measured explain
      List<String> offending =
          explained.stream().flatMap(plan -> plan.offending().stream()).distinct().toList();
      long tempWritten = explained.stream().mapToLong(Explained::tempWrittenBlocks).sum();
      boolean indexOrdered = explained.stream().allMatch(Explained::usesDueIndex);
      Summary summary = BenchmarkSupport.summarise(runs);
      Floor floor =
          new Floor(
              "no Sort node, no Seq Scan of outbox_messages, 0 temp written blocks, Index Scan of"
                  + " idx_outbox_pending_due",
              "==",
              0,
              offending.size() + tempWritten + (indexOrdered ? 0 : 1),
              offending.isEmpty() && tempWritten == 0 && indexOrdered);
      String name = "claim-plan-300k-" + (mode.contains("generic") ? "generic" : "custom");
      Path planFile = BenchmarkSupport.reportDirectory().resolve(name + "-plan.json");
      Files.createDirectories(planFile.getParent());
      Files.writeString(planFile, explained.getLast().planJson());
      Path file =
          BenchmarkReport.named(name, "B2: outbox batch claim explained at 300,000 due rows")
              .metric("executionTimeP50Ms", "ms")
              .datasetSize(DUE_ROWS)
              .configuration("planCacheMode", mode)
              .configuration("batchSize", 25)
              .configuration("explainsPerRun", EXPLAINS_PER_RUN)
              .configuration("payloadBytes", PAYLOAD_BYTES)
              .configuration("statement", "OutboxStore.claimBatch (CLAIM_BATCH_SQL)")
              .configuration("lastPlanFile", planFile.getFileName().toString())
              .runs(runs, "executionTimeMs")
              .derived("offendingNodes", offending)
              .derived("tempWrittenBlocks", tempWritten)
              .derived(
                  "auditBaseline", "Seq Scan + external merge sort (11,768 kB), 43 ms per claim")
              .floor(floor)
              .proposedTarget("claim execution p50 <= 2 ms at 300,000 due rows")
              .write();
      log.info(
          "R5.4 B2 {}: median p50 {} ms, offending {}, temp blocks {}, {}",
          mode,
          summary.median(),
          offending,
          tempWritten,
          file);
      assertThat(offending).as("Sort and Seq Scan nodes (%s)", mode).isEmpty();
      assertThat(tempWritten).as("temp written blocks (%s)", mode).isZero();
      assertThat(indexOrdered).as("Index Scan of idx_outbox_pending_due (%s)", mode).isTrue();
    }
  }

  // ==================== ONE RUN ====================

  private RunResult explainRun(String mode, List<Explained> measured, boolean warmup)
      throws SQLException {
    List<Double> executionMillis = new ArrayList<>(EXPLAINS_PER_RUN);
    List<Double> planningMillis = new ArrayList<>(EXPLAINS_PER_RUN);
    long sharedHit = 0;
    long sharedRead = 0;
    for (int explain = 0; explain < EXPLAINS_PER_RUN; explain++) {
      Explained plan = explain(mode);
      if (!warmup) {
        measured.add(plan);
      }
      executionMillis.add(plan.executionMillis());
      planningMillis.add(plan.planningMillis());
      sharedHit += plan.sharedHitBlocks();
      sharedRead += plan.sharedReadBlocks();
    }
    double p50 = BenchmarkSupport.nearestRank(executionMillis, 50);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("executionTimeMs", BenchmarkSupport.distribution(executionMillis));
    details.put("planningTimeMs", BenchmarkSupport.distribution(planningMillis));
    details.put("sharedHitBlocksPerExplain", sharedHit / EXPLAINS_PER_RUN);
    details.put("sharedReadBlocksPerExplain", sharedRead / EXPLAINS_PER_RUN);
    return new RunResult(p50, executionMillis, details);
  }

  /**
   * Prepares the claim statement (its placeholders numbered, types inferred by PostgreSQL) and
   * explains one execution under {@code planCacheMode} in a transaction that is rolled back.
   */
  private Explained explain(String planCacheMode) throws SQLException {
    String prepared = OutboxStatements.claimBatch();
    int parameter = 0;
    while (prepared.contains("?")) {
      prepared = prepared.replaceFirst("\\?", "\\$" + ++parameter);
    }
    assertThat(parameter).isEqualTo(3);
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE claim_batch AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE claim_batch("
                    + CLAIM_ARGUMENTS
                    + ")")) {
          assertThat(plan.next()).isTrue();
          return Explained.of(plan.getString(1));
        }
      } finally {
        connection.rollback();
      }
    }
  }

  /** What one explain showed. */
  private record Explained(
      String planJson,
      double executionMillis,
      double planningMillis,
      List<String> offending,
      long tempWrittenBlocks,
      boolean usesDueIndex,
      long sharedHitBlocks,
      long sharedReadBlocks) {

    static Explained of(String planJson) {
      JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
      List<JsonNode> nodes = new ArrayList<>();
      collect(explain.path("Plan"), nodes);
      List<String> offending = new ArrayList<>();
      long tempWritten = 0;
      boolean dueIndex = false;
      for (JsonNode node : nodes) {
        String type = node.path("Node Type").asString();
        if (type.contains("Sort")) {
          offending.add(type + " " + node.path("Sort Key"));
        } else if (type.equals("Seq Scan")
            && node.path("Relation Name").asString().equals("outbox_messages")) {
          offending.add("Seq Scan on outbox_messages");
        }
        tempWritten += node.path("Temp Written Blocks").asLong(0);
        dueIndex |=
            (type.equals("Index Scan") || type.equals("Index Only Scan"))
                && node.path("Index Name").asString().equals("idx_outbox_pending_due");
      }
      JsonNode root = explain.path("Plan");
      return new Explained(
          planJson,
          explain.path("Execution Time").asDouble(),
          explain.path("Planning Time").asDouble(),
          List.copyOf(offending),
          tempWritten,
          dueIndex,
          root.path("Shared Hit Blocks").asLong(0),
          root.path("Shared Read Blocks").asLong(0));
    }

    private static void collect(JsonNode node, List<JsonNode> nodes) {
      nodes.add(node);
      for (JsonNode child : node.path("Plans")) {
        collect(child, nodes);
      }
    }
  }
}
