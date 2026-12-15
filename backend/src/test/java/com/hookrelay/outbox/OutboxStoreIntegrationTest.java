package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.containers.SharedContainers;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link OutboxStore} against real PostgreSQL (remediation step R5.1a; audit H-12): the claim and
 * recovery plans, batch claim semantics under concurrency, lease recovery, the fenced batched mark
 * and the backlog sample behind the publisher's gauges. Each test runs on its own schema of the
 * JVM-wide shared server, migrated to the latest version; no broker is involved.
 */
class OutboxStoreIntegrationTest {

  private static final PostgreSQLContainer POSTGRES = SharedContainers.postgres();
  private static final int DUE_ROWS = 50_000;
  private static final int BATCH = 25;
  private static final int LEASE_SECONDS = 30;
  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "outbox-claim-plan");

  /** The claim statement's placeholders in text order: batch size, owner, lease seconds. */
  private static final List<String> CLAIM_ARGUMENTS = List.of("25", "'plan-owner'", "30");

  /** The recovery statement's only placeholder: batch size. */
  private static final List<String> RECOVERY_ARGUMENTS = List.of("25");

  /** The backlog sample's placeholders: the three count caps. */
  private static final List<String> SAMPLE_ARGUMENTS = List.of("100001", "100001", "100001");

  private DriverManagerDataSource source;
  private JdbcTemplate jdbc;
  private OutboxStore store;
  private String schema;
  private UUID project;

  @BeforeEach
  void setUp() {
    schema = "outbox_" + UUID.randomUUID().toString().replace("-", "");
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
    store =
        new OutboxStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(source)));
    UUID organization = UUID.randomUUID();
    project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'outbox')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'outbox','development')",
        project,
        organization);
  }

  @AfterEach
  void tearDown() {
    if (jdbc != null) {
      jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }

  // ==================== PLAN TESTS ====================

  @ParameterizedTest(name = "{displayName} [plan_cache_mode={0}]")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenFiftyThousandDuePendingRows_whenExplainClaimStatement_thenPlanHasNoSortAndNoSeqScan(
      String planCacheMode) throws SQLException, IOException {
    // Given: 50,000 due PENDING rows and fresh statistics
    seedDuePending(DUE_ROWS);
    jdbc.execute("ANALYZE outbox_messages");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status='PENDING' AND available_at <= now()",
                Integer.class))
        .isEqualTo(DUE_ROWS);

    // When
    String planJson = explain(OutboxStore.claimStatement(), CLAIM_ARGUMENTS, planCacheMode);

    // Then: one batch claimed through the due index, nothing sorted or scanned sequentially
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("claim-" + planCacheMode + ".json"), planJson);
    List<JsonNode> nodes = planNodes(planJson);
    assertThat(sortsAndSeqScans(nodes))
        .as("Sort and Seq Scan nodes of the claim plan (%s)", planCacheMode)
        .isEmpty();
    assertThat(nodes).anyMatch(node -> isIndexScanUsing(node, "idx_outbox_pending_due"));
    assertThat(nodes.getFirst().path("Actual Rows").asDouble()).isEqualTo(BATCH);
  }

  @ParameterizedTest(name = "{displayName} [plan_cache_mode={0}]")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenFiftyThousandPendingRowsAndExpiredLeases_whenExplainRecoveryStatement_thenPlanUsesExpiryIndexWithoutSortOrSeqScan(
          String planCacheMode) throws SQLException, IOException {
    // Given: 50,000 PENDING rows and 100 IN_FLIGHT rows whose lease expired
    seedDuePending(DUE_ROWS);
    jdbc.update(
        """
        UPDATE outbox_messages SET status='IN_FLIGHT', locked_by='crashed',
          locked_until = now() - interval '1 minute'
        WHERE id IN (SELECT id FROM outbox_messages ORDER BY created_at LIMIT 100)
        """);
    jdbc.execute("ANALYZE outbox_messages");

    // When
    String planJson = explain(OutboxStore.recoveryStatement(), RECOVERY_ARGUMENTS, planCacheMode);

    // Then
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("recovery-" + planCacheMode + ".json"), planJson);
    List<JsonNode> nodes = planNodes(planJson);
    assertThat(sortsAndSeqScans(nodes))
        .as("Sort and Seq Scan nodes of the recovery plan (%s)", planCacheMode)
        .isEmpty();
    assertThat(nodes).anyMatch(node -> isIndexScanUsing(node, "idx_outbox_inflight_expiry"));
  }

  // ==================== CLAIM TESTS ====================

  @Test
  void givenTwentyFiveDueRows_whenClaimBatch_thenAllLeasedByOwnerWithIncrementedAttempts() {
    // Given: 25 due rows, five of them already attempted twice
    List<UUID> due = seedDuePending(BATCH);
    jdbc.update(
        "UPDATE outbox_messages SET publish_attempts = 2 WHERE id = ANY (?)",
        uuids(due.subList(0, 5)));

    // When
    Instant before = databaseNow();
    List<OutboxMessage> claimed = store.claimBatch("owner-a", LEASE_SECONDS, BATCH);

    // Then: every row is leased to the owner for the lease, attempts incremented by one
    assertThat(claimed).extracting(OutboxMessage::id).containsExactlyElementsOf(due);
    assertThat(claimed.subList(0, 5))
        .allSatisfy(row -> assertThat(row.publishAttempts()).isEqualTo(3));
    assertThat(claimed.subList(5, BATCH))
        .allSatisfy(row -> assertThat(row.publishAttempts()).isEqualTo(1));
    assertThat(claimed).allSatisfy(row -> assertThat(row.payloadJson()).contains("seed"));
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT status, locked_by, locked_until, publish_attempts FROM outbox_messages");
    assertThat(rows)
        .hasSize(BATCH)
        .allSatisfy(row -> {
          assertThat(row)
              .containsEntry("status", "IN_FLIGHT")
              .containsEntry("locked_by", "owner-a");
          assertThat(((Timestamp) row.get("locked_until")).toInstant())
              .isBetween(
                  before.plusSeconds(LEASE_SECONDS - 1), before.plusSeconds(LEASE_SECONDS + 5));
        });
  }

  @Test
  void givenMoreDueRowsThanBatch_whenClaimBatch_thenEarliestDueBatchClaimedInDueOrder() {
    // Given: 40 due rows; a retried row (oldest created_at) is due later than all fresh rows
    List<UUID> due = seedDuePending(40);
    UUID retried = due.getFirst();
    jdbc.update(
        "UPDATE outbox_messages SET available_at = now() - interval '1 second' WHERE id = ?",
        retried);

    // When
    List<OutboxMessage> claimed = store.claimBatch("owner-a", LEASE_SECONDS, BATCH);

    // Then: the 25 earliest due rows, in (available_at, created_at) order; the rest untouched
    assertThat(claimed).extracting(OutboxMessage::id).containsExactlyElementsOf(due.subList(1, 26));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE status='PENDING' AND publish_attempts=0",
                Integer.class))
        .isEqualTo(15);
  }

  @Test
  void
      givenFourOwnersClaimingHundredRows_whenClaimBatchConcurrently_thenSetsAreDisjointAndComplete()
          throws Exception {
    // Given
    Set<UUID> due = new HashSet<>(seedDuePending(100));
    AtomicInteger owners = new AtomicInteger();

    // When: four owners claim a batch of 25 at the same moment
    List<OwnerClaim> claims =
        Races.race(
            4,
            () -> {
              String owner = "racer-" + owners.incrementAndGet();
              return new OwnerClaim(owner, store.claimBatch(owner, LEASE_SECONDS, BATCH));
            });

    // Then: four disjoint batches whose union is every row, each row leased to its claimer
    Set<UUID> union = new HashSet<>();
    int total = 0;
    for (OwnerClaim claim : claims) {
      assertThat(claim.rows()).hasSize(BATCH);
      total += claim.rows().size();
      for (OutboxMessage row : claim.rows()) {
        union.add(row.id());
        assertThat(
                jdbc.queryForObject(
                    "SELECT locked_by FROM outbox_messages WHERE id = ? AND status = 'IN_FLIGHT'",
                    String.class,
                    row.id()))
            .isEqualTo(claim.owner());
      }
    }
    assertThat(total).isEqualTo(100);
    assertThat(union).isEqualTo(due);
  }

  @Test
  void givenFutureAvailableAt_whenClaimBatch_thenRowNotClaimed() {
    // Given: one row waiting for its retry time, one due row
    UUID waiting = seedDuePending(1).getFirst();
    jdbc.update(
        "UPDATE outbox_messages SET available_at = now() + interval '1 hour' WHERE id = ?",
        waiting);
    UUID dueRow = seedDuePending(1).getFirst();

    // When
    List<OutboxMessage> claimed = store.claimBatch("owner-a", LEASE_SECONDS, BATCH);

    // Then
    assertThat(claimed).extracting(OutboxMessage::id).containsExactly(dueRow);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, locked_by, publish_attempts FROM outbox_messages WHERE id = ?",
                waiting))
        .containsEntry("status", "PENDING")
        .containsEntry("locked_by", null)
        .containsEntry("publish_attempts", 0);
  }

  // ==================== LEASE TESTS ====================

  @Test
  void
      givenLeaseStolenForOneRow_whenMarkPublishedBatch_thenOnlyOwnedRowsPublishedAndLossReported() {
    // Given: three rows leased to owner A; one was since recovered and re-claimed by owner B
    seedDuePending(3);
    List<UUID> claimed =
        store.claimBatch("owner-a", LEASE_SECONDS, BATCH).stream().map(OutboxMessage::id).toList();
    UUID stolen = claimed.get(1);
    jdbc.update("UPDATE outbox_messages SET locked_by = 'owner-b' WHERE id = ?", stolen);

    // When
    List<UUID> marked = store.markPublished(claimed, "owner-a");

    // Then: the stolen row is neither marked nor reported as marked
    assertThat(marked).containsExactlyInAnyOrder(claimed.get(0), claimed.get(2));
    assertThat(
            jdbc.queryForMap(
                "SELECT status, locked_by, published_at FROM outbox_messages WHERE id = ?", stolen))
        .containsEntry("status", "IN_FLIGHT")
        .containsEntry("locked_by", "owner-b")
        .containsEntry("published_at", null);
    assertThat(
            jdbc.queryForList(
                """
                SELECT id FROM outbox_messages WHERE status = 'PUBLISHED' AND published_at IS NOT NULL
                  AND locked_by IS NULL AND locked_until IS NULL AND last_error IS NULL
                """,
                UUID.class))
        .containsExactlyInAnyOrder(claimed.get(0), claimed.get(2));
  }

  @Test
  void givenNoConfirmedRows_whenMarkPublished_thenNothingWrittenAndEmptyResult() {
    // Given
    seedDuePending(1);
    store.claimBatch("owner-a", LEASE_SECONDS, BATCH);

    // When
    List<UUID> marked = store.markPublished(List.of(), "owner-a");

    // Then
    assertThat(marked).isEmpty();
    assertThat(jdbc.queryForObject("SELECT status FROM outbox_messages", String.class))
        .isEqualTo("IN_FLIGHT");
  }

  @Test
  void givenExpiredAndLiveLeases_whenRecoverExpiredLeases_thenOnlyExpiredRowsReturnToPending() {
    // Given: one lease expired a minute ago, one running for another hour (both set explicitly, so
    // a stall between claim and recovery cannot expire the live one)
    List<UUID> rows = seedDuePending(2);
    assertThat(store.claimBatch("owner-a", LEASE_SECONDS, BATCH)).hasSize(2);
    jdbc.update(
        """
        UPDATE outbox_messages
        SET locked_until = CASE WHEN id = ? THEN now() - interval '1 minute'
                                ELSE now() + interval '1 hour' END
        WHERE id IN (?, ?)
        """,
        rows.getFirst(),
        rows.getFirst(),
        rows.getLast());

    // When
    int recovered = store.recoverExpiredLeases(BATCH);

    // Then
    assertThat(recovered).isEqualTo(1);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, locked_by, locked_until, last_error FROM outbox_messages WHERE id = ?",
                rows.getFirst()))
        .containsEntry("status", "PENDING")
        .containsEntry("locked_by", null)
        .containsEntry("locked_until", null)
        .containsEntry("last_error", "lease_expired");
    assertThat(
            jdbc.queryForMap(
                "SELECT status, locked_by FROM outbox_messages WHERE id = ?", rows.getLast()))
        .containsEntry("status", "IN_FLIGHT")
        .containsEntry("locked_by", "owner-a");
  }

  // ==================== BACKLOG GAUGE TESTS ====================

  @Test
  void givenBacklogOfPendingAndInFlightRows_whenSampleBacklog_thenGaugesReportCountsAndOldestAge() {
    // Given: four PENDING rows (three due, one created 150 s ago and waiting for its retry in an
    // hour), two IN_FLIGHT rows (one created 140 s ago) and two PUBLISHED rows created two hours
    // ago; every other row was created 10 s ago
    List<UUID> rows = seedDuePending(8);
    jdbc.update(
        "UPDATE outbox_messages SET created_at = now() - interval '10 seconds',"
            + " available_at = now() - interval '10 seconds'");
    jdbc.update(
        "UPDATE outbox_messages SET created_at = now() - interval '150 seconds',"
            + " available_at = now() + interval '1 hour' WHERE id = ?",
        rows.get(3));
    jdbc.update(
        "UPDATE outbox_messages SET created_at = now() - interval '140 seconds' WHERE id = ?",
        rows.get(4));
    jdbc.update(
        "UPDATE outbox_messages SET created_at = now() - interval '2 hours' WHERE id = ANY (?)",
        uuids(rows.subList(6, 8)));
    jdbc.update(
        """
        UPDATE outbox_messages SET status = 'IN_FLIGHT', locked_by = 'owner-a',
          locked_until = now() + interval '30 seconds'
        WHERE id = ANY (?)
        """,
        uuids(rows.subList(4, 6)));
    jdbc.update(
        """
        UPDATE outbox_messages SET status = 'PUBLISHED', published_at = now()
        WHERE id = ANY (?)
        """,
        uuids(rows.subList(6, 8)));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher =
        new OutboxPublisher(
            store,
            new RabbitTemplate(),
            OutboxProperties.defaults(),
            registry,
            "hookrelay.events",
            "events.ingested");
    assertThat(gauge(registry, OutboxPublisher.BACKLOG_METRIC, "PENDING")).isNaN();

    // When
    BacklogSample sample = publisher.sampleBacklog();

    // Then: the store sample and the gauges agree with the seeded rows; the age is that of the
    // oldest unpublished row by creation (the one waiting for its retry), published rows excluded
    assertThat(sample.pending()).isEqualTo(4);
    assertThat(sample.inFlight()).isEqualTo(2);
    assertThat(sample.oldestUnpublishedAgeSeconds()).isBetween(150.0, 210.0);
    assertThat(gauge(registry, OutboxPublisher.BACKLOG_METRIC, "PENDING")).isEqualTo(4.0);
    assertThat(gauge(registry, OutboxPublisher.BACKLOG_METRIC, "IN_FLIGHT")).isEqualTo(2.0);
    // Then: of the four PENDING rows one waits for its retry time (R9.2-GD2-DRAIN visibility)
    assertThat(registry.get("hookrelay.outbox.backlog.delayed").gauge().value()).isEqualTo(1.0);
    assertThat(registry.get(OutboxPublisher.OLDEST_UNPUBLISHED_AGE_METRIC).gauge().value())
        .isCloseTo(sample.oldestUnpublishedAgeSeconds(), within(0.001));
    // Then: exactly the catalogued meters, with bounded tags only (the publisher's own meters and,
    // since remediation step R6.1, the three scheduler-loop meters of its outbox loop)
    assertThat(registry.getMeters())
        .extracting(meter -> meter.getId().getName() + tags(meter))
        .containsExactlyInAnyOrder(
            "hookrelay.outbox.backlog{status=PENDING}",
            "hookrelay.outbox.backlog{status=IN_FLIGHT}",
            "hookrelay.outbox.backlog.delayed{}",
            "hookrelay.outbox.oldest_unpublished_age_seconds{}",
            "hookrelay.outbox.published{}",
            "hookrelay.outbox.publish_failures{reason=negative_confirm}",
            "hookrelay.outbox.publish_failures{reason=unroutable_return}",
            "hookrelay.outbox.publish_failures{reason=confirm_timeout}",
            "hookrelay.outbox.publish_failures{reason=send_failed}",
            "hookrelay.outbox.publish_failures{reason=lease_lost}",
            "hookrelay.outbox.batch{}",
            "hookrelay.scheduler.loop.duration{loop=outbox}",
            "hookrelay.scheduler.loop.failures{loop=outbox}",
            "hookrelay.scheduler.loop.last_success{loop=outbox}");
  }

  /**
   * Finding F4 (remediation step R5.4b): during a broker outage every claimed row is released with
   * its backoff, so every PENDING row's {@code available_at} lies in the future. The age must still
   * be the time since the oldest of them was created.
   */
  @Test
  void
      givenEveryPendingRowWaitingForItsRetry_whenSampleBacklog_thenAgeMeasuredFromOldestCreation() {
    // Given: three rows created five minutes ago whose failed publishes pushed their retry ahead
    seedDuePending(3);
    jdbc.update(
        "UPDATE outbox_messages SET created_at = now() - interval '5 minutes',"
            + " available_at = now() + interval '30 seconds', publish_attempts = 4,"
            + " last_error = 'send_failed'");

    // When
    BacklogSample sample = store.backlogSample();

    // Then
    assertThat(sample.pending()).isEqualTo(3);
    assertThat(sample.oldestUnpublishedAgeSeconds()).isBetween(300.0, 360.0);
  }

  @ParameterizedTest(name = "{displayName} [plan_cache_mode={0}]")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenFiftyThousandPendingRowsAndPublishedHistory_whenExplainBacklogSample_thenAgeIsOneProbeOfTheUnpublishedIndex(
          String planCacheMode) throws SQLException, IOException {
    // Given: 50,000 PENDING rows and as many PUBLISHED rows, fresh statistics
    seedDuePending(2 * DUE_ROWS);
    jdbc.update(
        "UPDATE outbox_messages SET status = 'PUBLISHED', published_at = now()"
            + " WHERE id IN (SELECT id FROM outbox_messages ORDER BY created_at LIMIT ?)",
        DUE_ROWS);
    jdbc.execute("ANALYZE outbox_messages");

    // When
    String planJson =
        explain(OutboxStore.backlogSampleStatement(), SAMPLE_ARGUMENTS, planCacheMode);

    // Then: the minimum created_at is the first entry of idx_outbox_unpublished_created
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("sample-" + planCacheMode + ".json"), planJson);
    List<JsonNode> nodes = planNodes(planJson);
    assertThat(nodes)
        .filteredOn(node -> isIndexScanUsing(node, "idx_outbox_unpublished_created"))
        .singleElement()
        .satisfies(probe -> assertThat(probe.path("Actual Rows").asDouble()).isEqualTo(1.0));
  }

  /**
   * R9.2-GD2-DRAIN: the backlog gauge counts PENDING rows whether they are due or wait out a
   * publish backoff, so a drained backlog with a few backed-off rows looked like a slow drain.
   * {@code hookrelay.outbox.backlog.delayed} counts the PENDING rows that are not due yet.
   */
  @Test
  void
      givenPendingRowsDueAndWaitingForTheirRetry_whenSampleBacklog_thenDelayedGaugeCountsTheWaiting() {
    // Given: five PENDING rows, two of them released for a retry 30 s and 60 s ahead, and an
    // IN_FLIGHT row whose available_at lies ahead too
    List<UUID> rows = seedDuePending(6);
    jdbc.update(
        "UPDATE outbox_messages SET available_at = now() + interval '30 seconds' WHERE id = ?",
        rows.get(0));
    jdbc.update(
        "UPDATE outbox_messages SET available_at = now() + interval '60 seconds' WHERE id = ?",
        rows.get(1));
    jdbc.update(
        """
        UPDATE outbox_messages SET status = 'IN_FLIGHT', locked_by = 'owner-a',
          locked_until = now() + interval '30 seconds', available_at = now() + interval '1 hour'
        WHERE id = ?
        """,
        rows.get(5));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    OutboxPublisher publisher =
        new OutboxPublisher(
            store,
            new RabbitTemplate(),
            OutboxProperties.defaults(),
            registry,
            "hookrelay.events",
            "events.ingested");
    assertThat(registry.get("hookrelay.outbox.backlog.delayed").gauge().value()).isNaN();

    // When
    publisher.sampleBacklog();

    // Then: only the two PENDING rows that are not due yet; the backlog gauge still counts all
    assertThat(registry.get("hookrelay.outbox.backlog.delayed").gauge().value()).isEqualTo(2.0);
    assertThat(gauge(registry, OutboxPublisher.BACKLOG_METRIC, "PENDING")).isEqualTo(5.0);
    assertThat(registry.get("hookrelay.outbox.backlog.delayed").gauge().getId().getTags())
        .isEmpty();
  }

  @ParameterizedTest(name = "{displayName} [plan_cache_mode={0}]")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenFiftyThousandDuePendingRows_whenExplainBacklogSample_thenDelayedCountIsARangeScanOfThePendingIndex(
          String planCacheMode) throws SQLException, IOException {
    // Given: 50,000 PENDING rows, all due (none waits for a retry), fresh statistics
    seedDuePending(DUE_ROWS);
    jdbc.update(
        "UPDATE outbox_messages SET available_at = now() - interval '1 minute'"
            + " WHERE available_at > now() - interval '1 minute'");
    jdbc.execute("ANALYZE outbox_messages");

    // When
    String planJson =
        explain(OutboxStore.backlogSampleStatement(), SAMPLE_ARGUMENTS, planCacheMode);

    // Then: the delayed count is an index range scan of idx_outbox_pending_due on available_at
    // that reads no row, not a scan of the 50,000 due rows (R9.2-GD2-DRAIN)
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve("delayed-" + planCacheMode + ".json"), planJson);
    assertThat(planNodes(planJson))
        .filteredOn(node ->
            isIndexScanUsing(node, "idx_outbox_pending_due")
                && node.path("Index Cond").asString().contains("available_at"))
        .singleElement()
        .satisfies(probe -> assertThat(probe.path("Actual Rows").asDouble()).isZero());
  }

  @Test
  void givenNoPendingRow_whenSampleBacklog_thenZeroCountsAndZeroAge() {
    // Given: only a published row
    UUID published = seedDuePending(1).getFirst();
    jdbc.update(
        "UPDATE outbox_messages SET status = 'PUBLISHED', published_at = now() WHERE id = ?",
        published);

    // When
    BacklogSample sample = store.backlogSample();

    // Then
    assertThat(sample).isEqualTo(new BacklogSample(0, 0, 0.0, 0));
  }

  // ==================== HELPERS ====================

  /**
   * Inserts {@code count} PENDING rows due between one hour and about twenty minutes ago, 50 ms
   * apart, and returns their ids in due order.
   */
  private List<UUID> seedDuePending(int count) {
    return jdbc.queryForList(
        """
        WITH inserted AS (
          INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
            available_at,created_at)
          SELECT gen_random_uuid(), ?, gen_random_uuid(), 'EVENT_INGESTED', '{"seed":true}',
            'PENDING', clock_timestamp() - interval '1 hour' + g * interval '50 milliseconds',
            clock_timestamp() - interval '1 hour' + g * interval '50 milliseconds'
          FROM generate_series(1, ?) g
          RETURNING id, available_at)
        SELECT id FROM inserted ORDER BY available_at
        """,
        UUID.class,
        project,
        count);
  }

  private static SqlArrayValue uuids(List<UUID> ids) {
    return new SqlArrayValue("uuid", ids.toArray());
  }

  private Instant databaseNow() {
    return jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
  }

  /**
   * Prepares {@code sql} as the store issues it (its JDBC placeholders become {@code $1..$n}, types
   * inferred by PostgreSQL) and explains one execution under {@code planCacheMode} inside a
   * transaction that is rolled back, so the explained statement changes nothing.
   */
  private String explain(String sql, List<String> arguments, String planCacheMode)
      throws SQLException {
    int parameters = 0;
    String prepared = sql;
    while (prepared.contains("?")) {
      parameters++;
      prepared = prepared.replaceFirst("\\?", "\\$" + parameters);
    }
    assertThat(parameters).isBetween(1, arguments.size());
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("PREPARE explained AS " + prepared);
        statement.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
        try (ResultSet plan =
            statement.executeQuery(
                "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE explained("
                    + String.join(", ", arguments.subList(0, parameters))
                    + ")")) {
          assertThat(plan.next()).isTrue();
          return plan.getString(1);
        }
      } finally {
        connection.rollback();
      }
    }
  }

  private static List<JsonNode> planNodes(String planJson) {
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    return nodes;
  }

  /**
   * One line per Sort-family node (Sort, Incremental Sort) and per Seq Scan of {@code
   * outbox_messages}, for example {@code Sort [outbox_messages.created_at]}.
   */
  private static List<String> sortsAndSeqScans(List<JsonNode> nodes) {
    List<String> offending = new ArrayList<>();
    for (JsonNode node : nodes) {
      String type = node.path("Node Type").asString();
      if (type.contains("Sort")) {
        offending.add(type + " " + node.path("Sort Key"));
      } else if (type.equals("Seq Scan")
          && node.path("Relation Name").asString().equals("outbox_messages")) {
        offending.add(type + " on outbox_messages (" + node.path("Actual Rows") + " rows)");
      }
    }
    return offending;
  }

  private static boolean isIndexScanUsing(JsonNode node, String index) {
    String type = node.path("Node Type").asString();
    return (type.equals("Index Scan") || type.equals("Index Only Scan"))
        && node.path("Index Name").asString().equals(index);
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }

  private static double gauge(SimpleMeterRegistry registry, String name, String status) {
    return registry.get(name).tag("status", status).gauge().value();
  }

  private static String tags(Meter meter) {
    StringBuilder tags = new StringBuilder("{");
    meter
        .getId()
        .getTags()
        .forEach(tag ->
            tags.append(tags.length() > 1 ? "," : "")
                .append(tag.getKey())
                .append('=')
                .append(tag.getValue()));
    return tags.append('}').toString();
  }

  private record OwnerClaim(String owner, List<OutboxMessage> rows) {}
}
