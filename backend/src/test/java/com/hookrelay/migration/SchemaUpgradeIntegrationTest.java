package com.hookrelay.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.time.Poll;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaUpgradeIntegrationTest {

  /** The highest migration version in db/migration. */
  private static final int LATEST_VERSION = 36;

  private static final Pattern MIGRATION_VERSION = Pattern.compile("V(\\d+)__.+\\.sql");

  @Test
  void upgradesV4WithoutLosingAuditHistoryOrEnablingUnsignedEndpoints() {
    // A fresh database on the shared server: Flyway migrates its public schema from empty.
    IsolatedDatabase database = SharedContainers.newDatabase("upgrade");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("4").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID org = UUID.randomUUID(),
        project = UUID.randomUUID(),
        endpoint = UUID.randomUUID(),
        audit = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        "INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext) VALUES (?,?,'HTTPS://Example.COM:443/Hook','')",
        endpoint,
        project);
    jdbc.update(
        "INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload) VALUES (?,?,?,'SECRET_ROTATED','{}')",
        audit,
        project,
        endpoint);
    Flyway.configure().dataSource(source).load().migrate();
    assertThat(
            jdbc.queryForObject(
                "SELECT url FROM endpoints WHERE id=? AND project_id=?",
                String.class,
                endpoint,
                project))
        .isEqualTo("https://example.com/Hook");
    assertThat(
            jdbc.queryForObject(
                "SELECT enabled FROM endpoints WHERE id=? AND project_id=?",
                Boolean.class,
                endpoint,
                project))
        .isFalse();
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM endpoint_audit_events WHERE id=? AND project_id=?",
                Integer.class,
                audit,
                project))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_messages WHERE project_id=?", Integer.class, project))
        .isZero();
    // Rows written before AAD binding (remediation step R2.3) read as the legacy format.
    assertThat(
            jdbc.queryForObject(
                "SELECT signing_secret_format FROM endpoints WHERE id=? AND project_id=?",
                Integer.class,
                endpoint,
                project))
        .isEqualTo(1);
  }

  @Test
  void givenV4Database_whenMigratedToLatest_thenFanoutRejectionsTableExists() {
    // Given: a V4 database (before fan-out existed)
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev22");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("4").load().migrate();
    var jdbc = new JdbcTemplate(source);

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: V22 created fanout_rejections with its two indexes (remediation step R5.5)
    assertThat(
            jdbc.queryForList(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'fanout_rejections'
                ORDER BY ordinal_position
                """,
                String.class))
        .containsExactly(
            "id",
            "project_id",
            "outbox_id",
            "event_id",
            "message_id",
            "reason",
            "detail",
            "body_bytes",
            "redelivered",
            "consumer_instance",
            "rejected_at");
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = 'fanout_rejections'
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    assertThat(indexes)
        .hasEntrySatisfying(
            "idx_fanout_rejections_time", def -> assertThat(def).contains("(rejected_at)"))
        .hasEntrySatisfying(
            "idx_fanout_rejections_event",
            def ->
                assertThat(def)
                    .contains("(project_id, event_id)")
                    .contains("WHERE (project_id IS NOT NULL)"));
    // Then: a record without ids is accepted; a reason outside the closed set, or a detail that
    // is not a class name (a message, SQL), is refused
    String insert =
        """
        INSERT INTO fanout_rejections(id,message_id,reason,detail,body_bytes,redelivered,
          consumer_instance) VALUES (?,?,?,?,?,false,'host-1')
        """;
    assertThat(jdbc.update(insert, UUID.randomUUID(), "m-1", "MALFORMED", null, 8)).isEqualTo(1);
    assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID(), "m-1", "OTHER", null, 8))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_fanout_rejection_reason");
    assertThatThrownBy(() ->
            jdbc.update(
                insert, UUID.randomUUID(), "m-1", "INVARIANT_FAILURE", "SELECT * FROM events", 8))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_fanout_rejection_detail");
    assertThatThrownBy(
            () -> jdbc.update(insert, UUID.randomUUID(), "{\"data\":1}", "MALFORMED", null, 8))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_fanout_rejection_message_id");
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void
      givenV11SchemaWithEndpoints_whenMigratingToLatest_thenIndexesExistAndControlRowsBackfilled() {
    // Given: a V11 database with three endpoints (one disabled, one soft-deleted) and no control
    // rows
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev12");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("11").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    List<UUID> endpoints = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    for (int index = 0; index < endpoints.size(); index++) {
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version,enabled,deleted_at)
          VALUES (?,?,?,'synthetic-ciphertext',?,'v1',?,?)
          """,
          endpoints.get(index),
          project,
          "https://8.8.8.8/upgrade-" + index,
          new byte[12],
          index != 1,
          index == 2 ? Timestamp.from(Instant.now()) : null);
    }
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM endpoint_dispatch_controls", Integer.class))
        .isZero();

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: the four V12 work indexes the engine uses exist with their partial predicates; the
    // fifth, idx_deliveries_due_global, which no claim statement used, was dropped by V21
    // (remediation step R5.2, ruling X-12)
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = 'deliveries'
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    assertThat(indexes).doesNotContainKey("idx_deliveries_due_global");
    assertThat(indexes)
        .hasEntrySatisfying(
            "idx_deliveries_endpoint_due",
            def ->
                assertThat(def)
                    .contains("(endpoint_id, next_attempt_at, created_at, id)")
                    .contains("'PENDING'")
                    .contains("'RETRY_SCHEDULED'"))
        .hasEntrySatisfying(
            "idx_deliveries_lease_expiry",
            def -> assertThat(def).contains("(lease_expires_at)").contains("'IN_PROGRESS'"))
        .hasEntrySatisfying(
            "idx_deliveries_cycle_deadline",
            def ->
                assertThat(def)
                    .contains("(cycle_deadline)")
                    .contains("'PENDING'")
                    .contains("'RETRY_SCHEDULED'"))
        .hasEntrySatisfying(
            "idx_deliveries_endpoint_inflight",
            def -> assertThat(def).contains("(endpoint_id)").contains("'IN_PROGRESS'"));
    // Then: V11's project-leading indexes stay for the API
    assertThat(indexes)
        .containsKeys(
            "idx_deliveries_due",
            "idx_deliveries_expired_lease",
            "idx_deliveries_history",
            "idx_deliveries_endpoint_active");
    // Then: every endpoint has exactly one control row
    assertThat(
            jdbc.queryForList(
                "SELECT endpoint_id FROM endpoint_dispatch_controls WHERE project_id=?",
                UUID.class,
                project))
        .containsExactlyInAnyOrderElementsOf(endpoints);
    // Then: the project-wide control table, deprecated by V12, was dropped by V20
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('project_dispatch_controls') IS NULL", Boolean.class))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void givenV13SchemaWithDeliveryHistory_whenMigratingToLatest_thenReplayKeysScopedPerDelivery() {
    // Given: a V13 database with two dead-lettered deliveries (cycle 0 each) and an API key
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev14");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("13").load().migrate();
    var jdbc = new JdbcTemplate(source);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    UUID apiKey = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'upgrade','upgradev14',?)",
        apiKey,
        project,
        "b".repeat(64));
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,'https://8.8.8.8/upgrade-v14','synthetic-ciphertext',?,'v1',true)
        """,
        endpoint,
        project,
        new byte[12]);
    List<UUID> deliveries = List.of(UUID.randomUUID(), UUID.randomUUID());
    for (UUID delivery : deliveries) {
      UUID event = UUID.randomUUID();
      jdbc.update(
          "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'upgrade.created','{}',?)",
          event,
          project,
          "a".repeat(64));
      // The delivery and its cycle 0 commit together (deferred fk_delivery_current_cycle)
      transactions.executeWithoutResult(status -> {
        jdbc.update(
            """
            INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
              attempt_count,cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,
              policy_version,max_attempts,terminal_at,last_error_code)
            VALUES (?,?,?,?,'https://8.8.8.8/upgrade-v14','DEAD_LETTERED',0,0,0,
              now() - interval '2 hours', now() - interval '1 hour','v2',8,
              now() - interval '1 hour','RETRY_HORIZON_EXPIRED')
            """,
            delivery,
            project,
            event,
            endpoint);
        jdbc.update(
            """
            INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
              policy_version,max_attempts,terminal_status,terminal_at)
            VALUES (?,?,0,now() - interval '2 hours',now() - interval '1 hour','v2',8,
              'DEAD_LETTERED',now() - interval '1 hour')
            """,
            project,
            delivery);
      });
    }

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: the project-wide key index is replaced by the per-delivery one; history is intact
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = 'delivery_cycles'
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    assertThat(indexes).doesNotContainKey("uq_delivery_cycle_replay");
    assertThat(indexes)
        .hasEntrySatisfying(
            "uq_delivery_cycle_replay_key",
            def ->
                assertThat(def)
                    .startsWith("CREATE UNIQUE INDEX")
                    .contains("(project_id, delivery_id, replay_key)")
                    .endsWith("WHERE (replay_key IS NOT NULL)"));
    assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_cycles", Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('delivery_replay_audit_events') IS NOT NULL"
                    + " AND to_regclass('project_replay_limits') IS NOT NULL",
                Boolean.class))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
    // Then: one key may open a cycle on each delivery, but only one cycle per delivery
    String replayCycle =
        """
        INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
          policy_version,max_attempts,replay_key,replay_fingerprint,actor_api_key_id,reason)
        VALUES (?,?,?,now(),now() + interval '1 hour','v2',8,'shared-key',?,?,'manual-replay')
        """;
    for (UUID delivery : deliveries) {
      assertThat(jdbc.update(replayCycle, project, delivery, 1, "c".repeat(64), apiKey))
          .isEqualTo(1);
    }
    assertThatThrownBy(() ->
            jdbc.update(replayCycle, project, deliveries.getFirst(), 2, "c".repeat(64), apiKey))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("uq_delivery_cycle_replay_key");
  }

  @Test
  void
      givenV14SchemaWithQueuedDelivery_whenMigratingToLatest_thenDestinationLimitIs2048AndEndpointEditIndexExists() {
    // Given: a V14 database with a queued delivery whose destination has the old 2,000-byte maximum
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev15");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("14").load().migrate();
    var jdbc = new JdbcTemplate(source);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    UUID event = UUID.randomUUID();
    UUID delivery = UUID.randomUUID();
    String prefix = "https://8.8.8.8/";
    String oldMaximum = prefix + "a".repeat(2000 - prefix.length());
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,?,'synthetic-ciphertext',?,'v1',true)
        """,
        endpoint,
        project,
        oldMaximum,
        new byte[12]);
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'upgrade.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          VALUES (?,?,?,?,?,'PENDING',0,now(),0,0,now(),now() + interval '1 hour','v2',8)
          """,
          delivery,
          project,
          event,
          endpoint,
          oldMaximum);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          VALUES (?,?,0,now(),now() + interval '1 hour','v2',8)
          """,
          project,
          delivery);
    });
    String update = "UPDATE deliveries SET destination_url=? WHERE project_id=? AND id=?";
    assertThatThrownBy(() ->
            jdbc.update(update, prefix + "a".repeat(2001 - prefix.length()), project, delivery))
        .isInstanceOf(DataIntegrityViolationException.class);

    Instant beforeMigration =
        jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: the existing row is intact, the CHECK is validated and admits 2,048 bytes but not 2,049
    assertThat(
            jdbc.queryForObject(
                "SELECT destination_url FROM deliveries WHERE project_id=? AND id=?",
                String.class,
                project,
                delivery))
        .isEqualTo(oldMaximum);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT convalidated FROM pg_constraint
                WHERE conrelid = 'deliveries'::regclass AND conname = 'ck_delivery_destination'
                """,
                Boolean.class))
        .isTrue();
    assertThat(jdbc.update(update, prefix + "a".repeat(2048 - prefix.length()), project, delivery))
        .isEqualTo(1);
    assertThatThrownBy(() ->
            jdbc.update(update, prefix + "a".repeat(2049 - prefix.length()), project, delivery))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_delivery_destination");
    assertThatThrownBy(() -> jdbc.update(update, "http://8.8.8.8/plain", project, delivery))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_delivery_destination");
    // Then: the CHECK has exactly the definition the migration's guard compares against
    assertThat(
            jdbc.queryForObject(
                """
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                WHERE conrelid = 'deliveries'::regclass AND conname = 'ck_delivery_destination'
                """,
                String.class))
        .isEqualTo(V15_DESTINATION_CHECK);
    // Then: the existing endpoint got the migration's time as its URL-change time, without a
    // rewrite
    assertThat(
            jdbc.queryForObject(
                "SELECT url_changed_at >= ? FROM endpoints WHERE id = ?",
                Boolean.class,
                Timestamp.from(beforeMigration),
                endpoint))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                """
                SELECT format_type(atttypid, atttypmod) || ' notnull=' || attnotnull
                  || ' missing=' || atthasmissing
                FROM pg_attribute WHERE attrelid = 'endpoints'::regclass AND attname = 'url_changed_at'
                """,
                String.class))
        .isEqualTo("timestamp with time zone notnull=true missing=true");
    // Then: the reconciliation index exists, is valid and covers nondeleted endpoints only
    assertThat(
            jdbc.queryForObject(
                """
                SELECT pg_get_indexdef(i.indexrelid) || ' valid=' || i.indisvalid
                FROM pg_index i WHERE i.indexrelid = 'idx_endpoints_url_changed_at'::regclass
                """,
                String.class))
        .contains("USING btree (url_changed_at)")
        .contains("WHERE (deleted_at IS NULL)")
        .endsWith("valid=true");
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void givenV14SchemaWithProcedureAppliedOutOfBand_whenMigratingToLatest_thenNothingRebuilt() {
    // Given: a V14 database on which an operator ran the populated-table procedure of the deploy
    // runbook, section C (column, concurrent index build, NOT VALID constraint swap, VALIDATE)
    JdbcTemplate jdbc = v14Database("upgradev15oob");
    runOutOfBandProcedure(jdbc, true);
    MigratedObjects before = migratedObjects(jdbc);

    // When
    Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();

    // Then: V15 recognised the validated CHECK and V16 the column and the index by their full
    // definitions, and they rebuilt none of them
    assertThat(migratedObjects(jdbc)).isEqualTo(before);
    assertThat(before.constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
  }

  @Test
  void givenV15ConstraintSwappedButNotValidated_whenMigratingToLatest_thenOnlyValidated() {
    // Given: the operator stopped after the NOT VALID swap (procedure step 3 not run)
    JdbcTemplate jdbc = v14Database("v15notvalid");
    runOutOfBandProcedure(jdbc, false);
    MigratedObjects before = migratedObjects(jdbc);
    assertThat(before.constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK + " NOT VALID");

    // When
    Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();

    // Then: the same constraint, now validated
    MigratedObjects after = migratedObjects(jdbc);
    assertThat(after.constraintOid()).isEqualTo(before.constraintOid());
    assertThat(after.constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
  }

  @Test
  void
      givenHandMadeDestinationCheckWithoutHttpsRule_whenMigratingToLatest_thenReplacedByFullCheck() {
    // Given: a validated 2,048-byte CHECK that lacks the https:// prefix rule (PR #26 review,
    // issue 4: a substring match on the length predicate accepted it)
    JdbcTemplate jdbc = v14Database("v15handmade");
    jdbc.execute(
        """
        ALTER TABLE deliveries
            DROP CONSTRAINT ck_delivery_destination,
            ADD CONSTRAINT ck_delivery_destination
                CHECK (octet_length(destination_url) BETWEEN 9 AND 2048)
        """);

    // When
    Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();

    // Then: the full V15 definition is in place, so a non-https destination is refused again
    assertThat(migratedObjects(jdbc).constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/hook");
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE deliveries SET destination_url='http://8.8.8.8/plain' WHERE project_id=? AND id=?",
                queued.project(),
                queued.delivery()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_delivery_destination");
  }

  @Test
  void
      givenIndexOfTheV16NameWithAnotherDefinition_whenMigratingToLatest_thenV16FailsNamingTheRunbook() {
    // Given: an index named like V16's on the wrong column
    JdbcTemplate jdbc = v14Database("v16badindex");
    jdbc.execute(
        "CREATE INDEX idx_endpoints_url_changed_at ON endpoints (updated_at) WHERE deleted_at IS NULL");

    // When / Then: the migration stops instead of keeping or silently rebuilding it
    assertThatThrownBy(() -> Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate())
        .hasMessageContaining(
            "idx_endpoints_url_changed_at exists but is invalid or not the V16 index")
        .hasMessageContaining("deploy-rollback-rollforward.md, section C");
    // Then: V15 committed on its own; only V16 was rolled back
    assertThat(latestVersion(jdbc)).isEqualTo(15);
    assertThat(migratedObjects(jdbc).constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
  }

  @Test
  void givenUrlChangedAtColumnOfAnotherType_whenMigratingToLatest_thenV16FailsNamingTheRunbook() {
    // Given: a column named like V16's but nullable and without the default
    JdbcTemplate jdbc = v14Database("v16badcolumn");
    jdbc.execute("ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ");

    // When / Then
    assertThatThrownBy(() -> Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate())
        .hasMessageContaining("endpoints.url_changed_at exists but is not TIMESTAMPTZ NOT NULL")
        .hasMessageContaining("deploy-rollback-rollforward.md, section C");
    // Then: V15 committed on its own; only V16 was rolled back
    assertThat(latestVersion(jdbc)).isEqualTo(15);
    assertThat(migratedObjects(jdbc).constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
  }

  // ==================== ROLLING DEPLOYMENT LOCK TESTS ====================

  /**
   * The two ways a transaction of the previous build touches both tables that the V14 to latest
   * migrations lock. A worker starting an attempt locks its delivery row and then reads the
   * endpoint ({@code DeliveryStore.startAttempt}: {@code lockDelivery}, then {@code
   * endpointActive}); a replay share-locks the endpoint row and then locks the delivery row. The
   * orders are opposite, so no single migration transaction may lock both tables (PR #26 review 2,
   * issue 1).
   */
  private enum PreviousBuildTransaction {
    START_ATTEMPT(
        new TableAccess("SELECT id FROM deliveries WHERE project_id=? AND id=? FOR UPDATE", false),
        new TableAccess(
            "SELECT 1 FROM endpoints WHERE project_id=? AND id=? AND enabled AND deleted_at IS NULL",
            true)),
    REPLAY(
        new TableAccess("SELECT id FROM endpoints WHERE project_id=? AND id=? FOR SHARE", true),
        new TableAccess("SELECT id FROM deliveries WHERE project_id=? AND id=? FOR UPDATE", false));

    private final TableAccess first;
    private final TableAccess second;

    PreviousBuildTransaction(TableAccess first, TableAccess second) {
      this.first = first;
      this.second = second;
    }
  }

  /** One statement of {@link PreviousBuildTransaction}, keyed by project and row id. */
  private record TableAccess(String sql, boolean endpointRow) {

    /** Runs the statement on {@code connection}; returns whether it found the row. */
    boolean run(Connection connection, QueuedDelivery queued) throws SQLException {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setObject(1, queued.project());
        statement.setObject(2, endpointRow ? queued.endpoint() : queued.delivery());
        try (ResultSet rows = statement.executeQuery()) {
          return rows.next();
        }
      }
    }
  }

  @ParameterizedTest
  @EnumSource(PreviousBuildTransaction.class)
  void
      givenPreviousBuildTransactionHoldingItsFirstTable_whenMigratingFromV14_thenBothCommitWithoutDeadlock(
          PreviousBuildTransaction previous) throws Exception {
    // Given: a V14 database with a queued delivery, and an open transaction of the previous build
    // that holds the first of its two tables
    JdbcTemplate jdbc = v14Database("rolling" + previous.ordinal());
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/rolling");
    DataSource source = jdbc.getDataSource();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    try (Connection worker = source.getConnection()) {
      worker.setAutoCommit(false);
      int workerPid = backendPid(worker);
      assertThat(previous.first.run(worker, queued)).isTrue();

      // When: the migrations start and wait for that transaction, which then touches its second
      // table and commits
      migration = executor.submit(() -> Flyway.configure().dataSource(source).load().migrate());
      Poll.until(
          Duration.ofSeconds(30),
          "a migration waiting for the previous build's transaction",
          () -> blockedBy(jdbc, workerPid));
      Future<MigrateResult> running = migration;

      // Then: neither side is chosen as a deadlock victim; both commit
      assertThatCode(
              () -> {
                assertThat(previous.second.run(worker, queued)).isTrue();
                worker.commit();
              })
          .as("the previous build's transaction commits")
          .doesNotThrowAnyException();
      assertThatCode(() -> running.get(60, TimeUnit.SECONDS))
          .as("the migrations commit")
          .doesNotThrowAnyException();
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
  }

  /**
   * The previous build's write transactions that change two of the tables V19 indexes, in the order
   * they write them: ingestion inserts the event and then its outbox row ({@code
   * EventIngestionService.accept}); a URL change or a deletion updates the endpoint and then its
   * deliveries ({@code EndpointService}). V19 builds its indexes in one transaction and keeps the
   * SHARE lock of every table it has passed while it waits for the next one, so it must take the
   * tables in the same order (remediation step R5.R, after the rule of PR #26 review 2, issue 1).
   */
  private enum PreviousBuildWrite {
    INGESTION(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)"
            + " VALUES (gen_random_uuid(),?,'rolling.created','{}',repeat('a',64))",
        "INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload)"
            + " VALUES (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}')"),
    ENDPOINT_URL_CHANGE(
        "UPDATE endpoints SET updated_at = now() WHERE project_id = ?",
        "UPDATE deliveries SET updated_at = now() WHERE project_id = ?");

    private final String first;
    private final String second;

    PreviousBuildWrite(String first, String second) {
      this.first = first;
      this.second = second;
    }

    /** Runs one of the two statements for {@code project}; returns the rows it wrote. */
    private static int run(String sql, Connection connection, UUID project) throws SQLException {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setObject(1, project);
        return statement.executeUpdate();
      }
    }
  }

  @ParameterizedTest
  @EnumSource(PreviousBuildWrite.class)
  void
      givenPreviousBuildWriteHoldingItsFirstTable_whenMigratingFromV18_thenBothCommitWithoutDeadlock(
          PreviousBuildWrite previous) throws Exception {
    // Given: a V18 database (before the retention indexes) with a queued delivery, and an open
    // write transaction of the previous build that has written the first of its two tables
    IsolatedDatabase database = SharedContainers.newDatabase("rollingv19" + previous.ordinal());
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("18").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/rolling-v19");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    try (Connection writer = source.getConnection()) {
      writer.setAutoCommit(false);
      int writerPid = backendPid(writer);
      assertThat(PreviousBuildWrite.run(previous.first, writer, queued.project())).isOne();

      // When: the migrations start and wait for that transaction, which then writes its second
      // table and commits
      migration = executor.submit(() -> Flyway.configure().dataSource(source).load().migrate());
      Poll.until(
          Duration.ofSeconds(30),
          "a migration waiting for the previous build's write transaction",
          () -> blockedBy(jdbc, writerPid));
      Future<MigrateResult> running = migration;

      // Then: neither side is chosen as a deadlock victim; both commit
      assertThatCode(
              () -> {
                assertThat(PreviousBuildWrite.run(previous.second, writer, queued.project()))
                    .isOne();
                writer.commit();
              })
          .as("the previous build's write transaction commits")
          .doesNotThrowAnyException();
      assertThatCode(() -> running.get(60, TimeUnit.SECONDS))
          .as("the migrations commit")
          .doesNotThrowAnyException();
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
  }

  private static int backendPid(Connection connection) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement("SELECT pg_backend_pid()");
        ResultSet rows = statement.executeQuery()) {
      rows.next();
      return rows.getInt(1);
    }
  }

  /** Whether any backend waits for a lock that the backend {@code pid} holds. */
  private static boolean blockedBy(JdbcTemplate jdbc, int pid) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid)))",
            Boolean.class,
            pid));
  }

  /**
   * The definition of {@code ck_delivery_destination} after V15, as PostgreSQL 18 renders it; V15
   * compares the existing constraint against exactly this text.
   */
  private static final String V15_DESTINATION_CHECK =
      "CHECK (((destination_url ~~ 'https://%'::text) AND ((octet_length(destination_url) >= 9)"
          + " AND (octet_length(destination_url) <= 2048))))";

  /**
   * The catalog identity of the objects V15 (the CHECK) and V16 (the column and the index) create,
   * to prove that a run rebuilt none of them.
   */
  private record MigratedObjects(
      String constraintOid, String constraintDefinition, String indexOid, int columnNumber) {}

  private static MigratedObjects migratedObjects(JdbcTemplate jdbc) {
    return jdbc.queryForObject(
        """
        SELECT c.oid::text AS constraint_oid, pg_get_constraintdef(c.oid) AS definition,
          to_regclass('idx_endpoints_url_changed_at')::oid::text AS index_oid,
          (SELECT attnum FROM pg_attribute
           WHERE attrelid = 'endpoints'::regclass AND attname = 'url_changed_at') AS column_number
        FROM pg_constraint c
        WHERE c.conrelid = 'deliveries'::regclass AND c.conname = 'ck_delivery_destination'
        """,
        (rs, row) ->
            new MigratedObjects(
                rs.getString("constraint_oid"),
                rs.getString("definition"),
                rs.getString("index_oid"),
                rs.getInt("column_number")));
  }

  /**
   * The populated-table procedure of docs/runbooks/deploy-rollback-rollforward.md, section C, as an
   * operator runs it before the migration; {@code validate} runs its last step.
   */
  private static void runOutOfBandProcedure(JdbcTemplate jdbc, boolean validate) {
    jdbc.execute(
        "ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ NOT NULL DEFAULT now()");
    jdbc.execute(
        "CREATE INDEX CONCURRENTLY idx_endpoints_url_changed_at ON endpoints (url_changed_at)"
            + " WHERE deleted_at IS NULL");
    jdbc.execute(
        """
        ALTER TABLE deliveries
            DROP CONSTRAINT ck_delivery_destination,
            ADD CONSTRAINT ck_delivery_destination CHECK (destination_url LIKE 'https://%'
                AND octet_length(destination_url) BETWEEN 9 AND 2048) NOT VALID
        """);
    if (validate) {
      jdbc.execute("ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination");
    }
  }

  /** A fresh database migrated to V14. */
  private static JdbcTemplate v14Database(String name) {
    IsolatedDatabase database = SharedContainers.newDatabase(name);
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("14").load().migrate();
    return new JdbcTemplate(source);
  }

  private static int latestVersion(JdbcTemplate jdbc) {
    return jdbc.queryForObject(
        "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class);
  }

  /**
   * Seeds an organization, project, endpoint, event and one queued delivery (with its cycle) to
   * {@code destination}.
   */
  private static QueuedDelivery seedQueuedDelivery(JdbcTemplate jdbc, String destination) {
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    UUID event = UUID.randomUUID();
    UUID delivery = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,?,'synthetic-ciphertext',?,'v1',true)
        """,
        endpoint,
        project,
        destination,
        new byte[12]);
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'upgrade.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
        .executeWithoutResult(status -> {
          jdbc.update(
              """
              INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
                attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
                cycle_deadline,policy_version,max_attempts)
              VALUES (?,?,?,?,?,'PENDING',0,now(),0,0,now(),now() + interval '1 hour','v2',8)
              """,
              delivery,
              project,
              event,
              endpoint,
              destination);
          jdbc.update(
              """
              INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
                policy_version,max_attempts)
              VALUES (?,?,0,now(),now() + interval '1 hour','v2',8)
              """,
              project,
              delivery);
        });
    return new QueuedDelivery(project, endpoint, delivery);
  }

  /** The ids of a delivery seeded by {@link #seedQueuedDelivery}. */
  private record QueuedDelivery(UUID project, UUID endpoint, UUID delivery) {}

  // ==================== PHASE 5 MIGRATION TESTS (V17 TO V22) ====================

  @Test
  void
      givenV16DatabaseWithLiveRows_whenMigratedToLatest_thenEveryLaterMigrationRunsAndRowsAndV16ObjectsKept() {
    // Given: a database at V16, the last migration before Phase 5 (remediation step R5.R rebased
    // Phase 5 onto PR #26), with a queued delivery, a project control row and outbox rows in each
    // status, and the objects Phase 5 drops
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev16chain");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("16").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/upgrade-v16");
    jdbc.update("INSERT INTO project_dispatch_controls(project_id) VALUES (?)", queued.project());
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          locked_by,locked_until,published_at)
        VALUES (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PENDING',NULL,NULL,
                NULL),
               (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','IN_FLIGHT','v16-owner',
                now() + interval '30 seconds',NULL),
               (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PUBLISHED',NULL,NULL,
                now())
        """,
        queued.project(),
        queued.project(),
        queued.project());
    assertThat(
            jdbc.queryForObject(
                """
                SELECT to_regclass('idx_outbox_claimable') IS NOT NULL
                  AND to_regclass('idx_deliveries_due_global') IS NOT NULL
                  AND to_regclass('project_dispatch_controls') IS NOT NULL
                """,
                Boolean.class))
        .isTrue();
    MigratedObjects v15AndV16Objects = migratedObjects(jdbc);

    // When
    MigrateResult result = Flyway.configure().dataSource(source).load().migrate();

    // Then: exactly V17 to the latest version ran, in order and successfully
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - 16);
    assertThat(
            jdbc.queryForList(
                """
                SELECT version::int FROM flyway_schema_history
                WHERE success AND version::int > 16 ORDER BY installed_rank
                """,
                Integer.class))
        .containsExactlyElementsOf(IntStream.rangeClosed(17, LATEST_VERSION).boxed().toList());
    // Then: every index Phase 5 adds is valid, and what it drops is gone
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE i.indisvalid AND c.relname IN ('idx_outbox_pending_due',
                  'idx_outbox_inflight_expiry','idx_outbox_published_purge','idx_events_created_at',
                  'idx_endpoints_deleted','idx_subscriptions_deleted','idx_deliveries_endpoint',
                  'idx_subscriptions_endpoint','idx_fanout_rejections_time',
                  'idx_fanout_rejections_event','idx_outbox_unpublished_created')
                """,
                Integer.class))
        .isEqualTo(11);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT to_regclass('idx_outbox_claimable') IS NULL
                  AND to_regclass('idx_deliveries_due_global') IS NULL
                  AND to_regclass('project_dispatch_controls') IS NULL
                  AND to_regclass('fanout_rejections') IS NOT NULL
                """,
                Boolean.class))
        .isTrue();
    // Then: V15's CHECK and V16's column and index were not rebuilt
    assertThat(migratedObjects(jdbc)).isEqualTo(v15AndV16Objects);
    // Then: the rows are untouched
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE project_id = ? AND id = ?",
                String.class,
                queued.project(),
                queued.delivery()))
        .isEqualTo("PENDING");
    assertThat(
            jdbc.queryForList(
                "SELECT status FROM outbox_messages WHERE project_id = ? ORDER BY status",
                String.class,
                queued.project()))
        .containsExactly("IN_FLIGHT", "PENDING", "PUBLISHED");
  }

  /**
   * V23 (remediation step R5.4b, finding F4) builds idx_outbox_unpublished_created in one
   * transaction on outbox_messages alone: started while an ingestion transaction of the previous
   * build holds an outbox write, it waits for that transaction (it needs the SHARE lock), and once
   * the transaction commits both succeed, and the index is valid and partial on unpublished rows.
   */
  @Test
  void
      givenV22DatabaseAndOpenOutboxWrite_whenMigratingToV23_thenBothCommitAndIndexValidOnUnpublishedRows()
          throws Exception {
    // Given: a V22 database with a project, an unpublished and a published outbox row, and an open
    // ingestion transaction of the previous build that has inserted an outbox row
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev23");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("22").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/upgrade-v23");
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          published_at)
        VALUES (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PENDING',NULL),
               (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PUBLISHED',now())
        """,
        queued.project(),
        queued.project());
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    MigrateResult result;
    try (Connection writer = source.getConnection()) {
      writer.setAutoCommit(false);
      int writerPid = backendPid(writer);
      assertThat(
              PreviousBuildWrite.run(PreviousBuildWrite.INGESTION.second, writer, queued.project()))
          .isOne();

      // When: V23 starts and waits for that transaction, which then commits
      migration =
          executor.submit(
              () -> Flyway.configure().dataSource(source).target("23").load().migrate());
      Poll.until(
          Duration.ofSeconds(30),
          "V23 waiting for the previous build's open outbox write",
          () -> blockedBy(jdbc, writerPid));
      writer.commit();
      result = migration.get(60, TimeUnit.SECONDS);
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }

    // Then: V23 ran alone and succeeded; the index is valid and partial on unpublished rows
    assertThat(result.migrationsExecuted).isOne();
    assertThat(latestVersion(jdbc)).isEqualTo(23);
    assertThat(
            jdbc.queryForMap(
                """
                SELECT i.indisvalid AS valid, pg_get_indexdef(i.indexrelid) AS definition
                FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_outbox_unpublished_created'
                """))
        .containsEntry("valid", true)
        .hasEntrySatisfying(
            "definition",
            definition ->
                assertThat(definition.toString())
                    .contains("(created_at)")
                    .contains("WHERE ((status)::text <> 'PUBLISHED'::text)"));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ?",
                Integer.class,
                queued.project()))
        .isEqualTo(3);
  }

  /**
   * An index migration under SHARE locks (Phase 5's V17, V19, V23, Phase 6's V24 and Phase 7's V25)
   * and a previous-build write that holds one of its tables longer than the migration's {@code
   * lock_timeout} (5 s, CodeRabbit PR #32 X5). For V19 the write holds {@code deliveries}, the
   * fifth table it locks, so its earlier index builds and SHARE locks must roll back too; {@code
   * earlierIndex} is one of them (or the migration's own first index for V17, V23, V24 and V25).
   */
  private enum MigrationBehindLongWriter {
    V17(16, PreviousBuildWrite.INGESTION.second, "idx_outbox_pending_due"),
    V19(18, PreviousBuildWrite.ENDPOINT_URL_CHANGE.second, "idx_events_created_at"),
    V23(22, PreviousBuildWrite.INGESTION.second, "idx_outbox_unpublished_created"),
    V24(23, PreviousBuildWrite.ENDPOINT_URL_CHANGE.second, "idx_deliveries_dead_lettered"),
    V25(24, PreviousBuildWrite.ENDPOINT_URL_CHANGE.second, "idx_deliveries_endpoint_history");

    private final int base;
    private final String write;
    private final String earlierIndex;

    MigrationBehindLongWriter(int base, String write, String earlierIndex) {
      this.base = base;
      this.write = write;
      this.earlierIndex = earlierIndex;
    }
  }

  @ParameterizedTest
  @EnumSource(MigrationBehindLongWriter.class)
  void givenWriteHeldBeyondLockTimeout_whenMigrating_thenFailsFastRollsBackAndRetrySucceeds(
      MigrationBehindLongWriter migration) throws Exception {
    // Given: a database one version before the migration, and an open previous-build write
    // transaction on a table the migration locks, held until after the migration gave up
    IsolatedDatabase database =
        SharedContainers.newDatabase("locktimeout" + migration.name().toLowerCase());
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target(String.valueOf(migration.base)).load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/lock-timeout");
    String target = String.valueOf(migration.base + 1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> attempt = null;
    Throwable failure;
    Duration waited;
    try (Connection writer = source.getConnection()) {
      writer.setAutoCommit(false);
      assertThat(PreviousBuildWrite.run(migration.write, writer, queued.project())).isOne();

      // When: the migration runs while the write stays open
      long started = System.nanoTime();
      attempt =
          executor.submit(
              () -> Flyway.configure().dataSource(source).target(target).load().migrate());
      Future<MigrateResult> running = attempt;
      failure = catchFailure(() -> running.get(60, TimeUnit.SECONDS));
      waited = Duration.ofNanos(System.nanoTime() - started);

      // Then: the writer was never blocked by the failed migration and still commits
      assertThatCode(writer::commit).doesNotThrowAnyException();
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), attempt);
    }

    // Then: the migration gave up on lock_timeout (55P03) after about 5 s, not after the writer
    assertThat(failure).as("the migration fails instead of waiting for the writer").isNotNull();
    assertThat(sqlStates(failure)).contains("55P03");
    assertThat(waited).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(30));
    // Then: it rolled back completely: no history row, no index, not even an invalid one
    assertThat(latestVersion(jdbc)).isEqualTo(migration.base);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = ?",
                Integer.class,
                target))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass(?) IS NULL", Boolean.class, migration.earlierIndex))
        .isTrue();

    // When: the deployment is retried after the writer ended
    MigrateResult retried = Flyway.configure().dataSource(source).target(target).load().migrate();

    // Then
    assertThat(retried.migrationsExecuted).isOne();
    assertThat(latestVersion(jdbc)).isEqualTo(migration.base + 1);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT i.indisvalid FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = ?
                """,
                Boolean.class,
                migration.earlierIndex))
        .isTrue();
  }

  /** The failure of {@code work}, or null when it returned normally. */
  private static Throwable catchFailure(ThrowingWork work) {
    try {
      work.run();
      return null;
    } catch (Exception failure) {
      return failure;
    }
  }

  @FunctionalInterface
  private interface ThrowingWork {
    void run() throws Exception;
  }

  /** Every SQLSTATE in the cause chain of {@code failure}. */
  private static List<String> sqlStates(Throwable failure) {
    List<String> states = new ArrayList<>();
    for (Throwable cause = failure; cause != null && states.size() < 16; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        states.add(sql.getSQLState());
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return states;
  }

  /**
   * V24 (remediation step R6.1, ADR-022) builds idx_deliveries_dead_lettered in one transaction on
   * deliveries alone: started while a transaction of the previous build holds a deliveries write,
   * it waits for that transaction (it needs the SHARE lock), and once the transaction commits
   * within V24's 5 s lock_timeout both succeed, and the index is valid and partial on dead letters.
   * A write held beyond the timeout is {@code MigrationBehindLongWriter.V24}.
   */
  @Test
  void
      givenV23DatabaseAndOpenDeliveryWrite_whenMigratingToV24_thenBothCommitAndIndexValidOnDeadLetters()
          throws Exception {
    // Given: a V23 database with a queued delivery and an open transaction of the previous build
    // that has updated it
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev24");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("23").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/upgrade-v24");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    MigrateResult result;
    try (Connection writer = source.getConnection()) {
      writer.setAutoCommit(false);
      int writerPid = backendPid(writer);
      assertThat(
              PreviousBuildWrite.run(
                  PreviousBuildWrite.ENDPOINT_URL_CHANGE.second, writer, queued.project()))
          .isOne();

      // When: V24 starts and waits for that transaction, which then commits
      migration =
          executor.submit(
              () -> Flyway.configure().dataSource(source).target("24").load().migrate());
      Poll.until(
          Duration.ofSeconds(30),
          "V24 waiting for the previous build's open deliveries write",
          () -> blockedBy(jdbc, writerPid));
      writer.commit();
      result = migration.get(60, TimeUnit.SECONDS);
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }

    // Then: V24 ran alone and succeeded; the index is valid and partial on dead letters
    assertThat(result.migrationsExecuted).isOne();
    assertThat(latestVersion(jdbc)).isEqualTo(24);
    assertThat(
            jdbc.queryForMap(
                """
                SELECT i.indisvalid AS valid, pg_get_indexdef(i.indexrelid) AS definition
                FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_deliveries_dead_lettered'
                """))
        .containsEntry("valid", true)
        .hasEntrySatisfying(
            "definition",
            definition ->
                assertThat(definition.toString())
                    .contains("ON public.deliveries")
                    .contains("(terminal_at)")
                    .contains("WHERE ((status)::text = 'DEAD_LETTERED'::text)"));
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE project_id = ? AND id = ?",
                String.class,
                queued.project(),
                queued.delivery()))
        .isEqualTo("PENDING");
  }

  /** The read API indexes of V25 (remediation step R7.1, ADR-023) and their definitions. */
  private static final Map<String, String> READ_API_INDEXES =
      Map.of(
          "idx_deliveries_endpoint_history",
          "(project_id, endpoint_id, created_at DESC, id DESC)",
          "idx_deliveries_event",
          "(project_id, event_id, created_at DESC, id DESC)",
          "idx_deliveries_project_created",
          "(project_id, created_at DESC, id DESC)");

  @Test
  void givenMigratedSchema_whenInspectingPgIndexes_thenReadApiIndexesExist() {
    // Given: a fresh database migrated to the latest version
    IsolatedDatabase database = SharedContainers.newDatabase("readapiindexes");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);

    // When
    Map<String, String> definitions = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = 'public' AND tablename = 'deliveries' AND indexname = ANY (?)
        """,
        rs -> {
          definitions.put(rs.getString("indexname"), rs.getString("indexdef"));
        },
        (Object) READ_API_INDEXES.keySet().toArray(String[]::new));

    // Then: the three B-tree indexes exist with their columns in the pages' order, are valid,
    // and are not partial
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(definitions).containsOnlyKeys(READ_API_INDEXES.keySet());
    READ_API_INDEXES.forEach((name, columns) ->
        assertThat(definitions.get(name))
            .as(name)
            .isEqualTo("CREATE INDEX " + name + " ON public.deliveries USING btree " + columns));
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE i.indisvalid AND i.indpred IS NULL AND c.relname = ANY (?)
                """,
                Integer.class,
                (Object) READ_API_INDEXES.keySet().toArray(String[]::new)))
        .isEqualTo(3);
  }

  /**
   * V25 (remediation step R7.1, ADR-023) builds the three read API indexes in one transaction on
   * deliveries alone: started while a transaction of the previous build holds a deliveries write,
   * it waits for that transaction (it needs the SHARE lock), and once the transaction commits
   * within V25's 5 s lock_timeout both succeed and the indexes are valid. A write held beyond the
   * timeout is {@code MigrationBehindLongWriter.V25}.
   */
  @Test
  void
      givenV24DatabaseAndOpenDeliveryWrite_whenMigratingToV25_thenBothCommitAndReadApiIndexesValid()
          throws Exception {
    // Given: a V24 database with a queued delivery and an open transaction of the previous build
    // that has updated it
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev25");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("24").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/upgrade-v25");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    MigrateResult result;
    try (Connection writer = source.getConnection()) {
      writer.setAutoCommit(false);
      int writerPid = backendPid(writer);
      assertThat(
              PreviousBuildWrite.run(
                  PreviousBuildWrite.ENDPOINT_URL_CHANGE.second, writer, queued.project()))
          .isOne();

      // When: V25 starts and waits for that transaction, which then commits
      migration =
          executor.submit(
              () -> Flyway.configure().dataSource(source).target("25").load().migrate());
      Poll.until(
          Duration.ofSeconds(30),
          "V25 waiting for the previous build's open deliveries write",
          () -> blockedBy(jdbc, writerPid));
      writer.commit();
      result = migration.get(60, TimeUnit.SECONDS);
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }

    // Then: V25 ran alone and succeeded; its three indexes are valid; the row is untouched
    assertThat(result.migrationsExecuted).isOne();
    assertThat(latestVersion(jdbc)).isEqualTo(25);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE i.indisvalid AND c.relname = ANY (?)
                """,
                Integer.class,
                (Object) READ_API_INDEXES.keySet().toArray(String[]::new)))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE project_id = ? AND id = ?",
                String.class,
                queued.project(),
                queued.delivery()))
        .isEqualTo("PENDING");
  }

  @Test
  void givenV4Database_whenMigratedToLatest_thenOutboxBatchIndexesExist() {
    // Given: a V4 database with a pending and an in-flight outbox row
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev17");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("4").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          locked_by,locked_until)
        VALUES (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PENDING',NULL,NULL),
               (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','IN_FLIGHT','old-owner',
                now() + interval '30 seconds')
        """,
        project,
        project);

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: both batch indexes exist with their partial predicates
    Map<String, String> indexes = outboxIndexes(jdbc);
    assertThat(indexes)
        .hasEntrySatisfying(
            "idx_outbox_pending_due",
            def ->
                assertThat(def)
                    .contains("(available_at, created_at)")
                    .endsWith("WHERE ((status)::text = 'PENDING'::text)"))
        .hasEntrySatisfying(
            "idx_outbox_inflight_expiry",
            def ->
                assertThat(def)
                    .contains("(locked_until)")
                    .endsWith("WHERE ((status)::text = 'IN_FLIGHT'::text)"));
    // Then: Release B (V18, remediation step R5.1b) dropped the previous claim index
    assertThat(indexes).doesNotContainKey("idx_outbox_claimable");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id=?", Integer.class, project))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void
      givenV17DatabaseWithOutboxBacklog_whenMigratedToLatest_thenClaimableIndexDroppedAndRowsKept() {
    // Given: a Release A (V17) database, which still has idx_outbox_claimable, with a legacy row
    // PENDING and a version 2 row IN_FLIGHT
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev18");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("17").load().migrate();
    var jdbc = new JdbcTemplate(source);
    assertThat(outboxIndexes(jdbc))
        .containsKeys(
            "idx_outbox_claimable", "idx_outbox_pending_due", "idx_outbox_inflight_expiry");
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID legacy = UUID.randomUUID();
    UUID thin = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    String legacyBody =
        """
        {"eventId":"%s","projectId":"%s","eventType":"upgrade.created",\
        "createdAt":"2026-12-01T00:00:00Z","data":{"kept":true}}\
        """
            .formatted(UUID.randomUUID(), project);
    String thinBody =
        """
        {"schemaVersion":2,"eventId":"%s","projectId":"%s","outboxId":"%s"}\
        """
            .formatted(UUID.randomUUID(), project, thin);
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          locked_by,locked_until)
        VALUES (?,?,gen_random_uuid(),'EVENT_INGESTED',?::jsonb,'PENDING',NULL,NULL),
               (?,?,gen_random_uuid(),'EVENT_INGESTED',?::jsonb,'IN_FLIGHT','release-a',
                now() + interval '30 seconds')
        """,
        legacy,
        project,
        legacyBody,
        thin,
        project,
        thinBody);

    // When
    MigrateResult result = Flyway.configure().dataSource(source).load().migrate();

    // Then: V18 to the latest version ran; on outbox_messages V18 dropped idx_outbox_claimable, V19
    // added the purge index of remediation step R5.2 and V23 the unpublished-age index of R5.4b,
    // and nothing else changed
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - 17);
    assertThat(outboxIndexes(jdbc))
        .doesNotContainKey("idx_outbox_claimable")
        .containsOnlyKeys(
            "outbox_messages_pkey",
            "idx_outbox_aggregate",
            "idx_outbox_pending_due",
            "idx_outbox_inflight_expiry",
            "idx_outbox_published_purge",
            "idx_outbox_unpublished_created");
    // Then: the backlog is untouched, payloads and leases included
    assertThat(
            jdbc.queryForList(
                "SELECT id, status, locked_by, payload::text AS payload FROM outbox_messages"
                    + " WHERE project_id=? ORDER BY status",
                project))
        .satisfiesExactly(
            row ->
                assertThat(row)
                    .containsEntry("id", thin)
                    .containsEntry("status", "IN_FLIGHT")
                    .containsEntry("locked_by", "release-a")
                    .containsEntry(
                        "payload",
                        jdbc.queryForObject("SELECT ?::jsonb::text", String.class, thinBody)),
            row ->
                assertThat(row)
                    .containsEntry("id", legacy)
                    .containsEntry("status", "PENDING")
                    .containsEntry(
                        "payload",
                        jdbc.queryForObject("SELECT ?::jsonb::text", String.class, legacyBody)));
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void givenReleaseBSchema_whenReleaseAMigrationSetMigrates_thenAppliedV18IgnoredAsFuture(
      @TempDir Path releaseAMigrations) throws IOException {
    // Given: a database migrated by this build (V18), and the migrations a Release A binary ships
    // (V1 to V17; migrations are append-only, so these bytes equal Release A's)
    IsolatedDatabase database = SharedContainers.newDatabase("rollbackv18");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    assertThat(copyMigrationsUpTo(17, releaseAMigrations)).isEqualTo(17);
    Flyway releaseA =
        Flyway.configure()
            .dataSource(source)
            .locations("filesystem:" + releaseAMigrations)
            .validateOnMigrate(true)
            .load();

    // When: what a Release A instance does at startup after a rollback (spring.flyway keeps
    // Flyway's default ignore pattern "*:future"; application.yml sets validate-on-migrate)
    ValidateResult validation = releaseA.validateWithResult();
    MigrateResult migration = releaseA.migrate();

    // Then: the applied V18 is a future migration, validation passes and nothing runs
    assertThat(validation.validationSuccessful).isTrue();
    assertThat(migration.success).isTrue();
    assertThat(migration.migrationsExecuted).isZero();
    assertThat(releaseA.info().all())
        .filteredOn(info -> info.getVersion().getVersion().equals("18"))
        .singleElement()
        .extracting(MigrationInfo::getState)
        .isEqualTo(MigrationState.FUTURE_SUCCESS);
  }

  @Test
  void givenV4Database_whenMigratedToLatest_thenRetentionIndexesExist() {
    // Given: a V4 database with an event, a published outbox row, a soft-deleted endpoint and a
    // soft-deleted subscription
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev19");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("4").load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update(
        """
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint)
        VALUES (gen_random_uuid(),?,'upgrade.created','{}',?)
        """,
        project,
        "a".repeat(64));
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
          published_at)
        VALUES (gen_random_uuid(),?,gen_random_uuid(),'EVENT_INGESTED','{}','PUBLISHED',now())
        """,
        project);
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,deleted_at)
        VALUES (?,?,'https://8.8.8.8/upgrade-v19','',now())
        """,
        endpoint,
        project);
    jdbc.update(
        """
        INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type,deleted_at)
        VALUES (gen_random_uuid(),?,'upgrade.created',now())
        """,
        endpoint);

    // When
    Flyway.configure().dataSource(source).load().migrate();

    // Then: the retention indexes exist with their columns and partial predicates
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema()
          AND tablename IN ('outbox_messages','events','endpoints','endpoint_subscriptions',
                            'deliveries')
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    assertThat(indexes)
        .hasEntrySatisfying(
            "idx_outbox_published_purge",
            def ->
                assertThat(def)
                    .contains("ON public.outbox_messages USING btree (published_at)")
                    .endsWith("WHERE ((status)::text = 'PUBLISHED'::text)"))
        .hasEntrySatisfying(
            "idx_events_created_at",
            def -> assertThat(def).endsWith("ON public.events USING btree (created_at)"))
        .hasEntrySatisfying(
            "idx_endpoints_deleted",
            def ->
                assertThat(def)
                    .contains("ON public.endpoints USING btree (deleted_at)")
                    .endsWith("WHERE (deleted_at IS NOT NULL)"))
        .hasEntrySatisfying(
            "idx_subscriptions_deleted",
            def ->
                assertThat(def)
                    .contains("ON public.endpoint_subscriptions USING btree (deleted_at)")
                    .endsWith("WHERE (deleted_at IS NOT NULL)"))
        .hasEntrySatisfying(
            "idx_deliveries_endpoint",
            def ->
                assertThat(def).endsWith("ON public.deliveries USING btree (endpoint_id, status)"))
        .hasEntrySatisfying(
            "idx_subscriptions_endpoint",
            def ->
                assertThat(def)
                    .endsWith("ON public.endpoint_subscriptions USING btree (endpoint_id)"));
    // Then: every index is valid and the rows are untouched
    assertThat(
            jdbc.queryForObject(
                """
                SELECT bool_and(i.indisvalid) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname IN ('idx_outbox_published_purge','idx_events_created_at',
                  'idx_endpoints_deleted','idx_subscriptions_deleted','idx_deliveries_endpoint',
                  'idx_subscriptions_endpoint')
                """,
                Boolean.class))
        .isTrue();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Integer.class)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoint_subscriptions", Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(LATEST_VERSION);
  }

  @Test
  void givenV18Database_whenMigratedToLatest_thenDeprecatedControlTableAndUnusedDueIndexDropped() {
    // Given: a V18 database (remediation step R5.1b) where project_dispatch_controls and
    // idx_deliveries_due_global still exist, with a project control row and a queued delivery
    IsolatedDatabase database = SharedContainers.newDatabase("upgradev21");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target("18").load().migrate();
    var jdbc = new JdbcTemplate(source);
    var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    UUID event = UUID.randomUUID();
    UUID delivery = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'upgrade')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'upgrade','development')",
        project,
        org);
    jdbc.update("INSERT INTO project_dispatch_controls(project_id) VALUES (?)", project);
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,'https://8.8.8.8/upgrade-v21','synthetic-ciphertext',?,'v1',true)
        """,
        endpoint,
        project,
        new byte[12]);
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'upgrade.created','{}',?)",
        event,
        project,
        "a".repeat(64));
    transactions.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          VALUES (?,?,?,?,'https://8.8.8.8/upgrade-v21','PENDING',0,now(),0,0,now(),
            now() + interval '1 hour','v2',8)
          """,
          delivery,
          project,
          event,
          endpoint);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          VALUES (?,?,0,now(),now() + interval '1 hour','v2',8)
          """,
          project,
          delivery);
    });
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('idx_deliveries_due_global') IS NOT NULL", Boolean.class))
        .isTrue();

    // When
    MigrateResult result = Flyway.configure().dataSource(source).load().migrate();

    // Then: V19 to V22 ran; the deprecated table and the unused index are gone, the queue stays
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - 18);
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('project_dispatch_controls') IS NULL"
                    + " AND to_regclass('idx_deliveries_due_global') IS NULL",
                Boolean.class))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('idx_deliveries_endpoint_due') IS NOT NULL", Boolean.class))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE project_id = ? AND id = ?",
                String.class,
                project,
                delivery))
        .isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM projects", Integer.class)).isEqualTo(1);
  }

  @Test
  void givenLatestSchema_whenR51bMigrationSetMigrates_thenRetentionMigrationsIgnoredAsFuture(
      @TempDir Path previousRelease) throws IOException {
    // Given: a database migrated by this build (V22), and the migrations the previous build ships
    // (V1 to V18, remediation step R5.1b)
    IsolatedDatabase database = SharedContainers.newDatabase("rollbackv21");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    assertThat(copyMigrationsUpTo(18, previousRelease)).isEqualTo(18);
    Flyway previous =
        Flyway.configure()
            .dataSource(source)
            .locations("filesystem:" + previousRelease)
            .validateOnMigrate(true)
            .load();

    // When: what the previous build does at startup after a rollback
    ValidateResult validation = previous.validateWithResult();
    MigrateResult migration = previous.migrate();

    // Then: V19 to V22 are future migrations; validation passes and nothing runs
    assertThat(validation.validationSuccessful).isTrue();
    assertThat(migration.migrationsExecuted).isZero();
    assertThat(previous.info().all())
        .filteredOn(info -> Integer.parseInt(info.getVersion().getVersion()) > 18)
        .hasSize(LATEST_VERSION - 18)
        .allSatisfy(info -> assertThat(info.getState()).isEqualTo(MigrationState.FUTURE_SUCCESS));
  }

  @Test
  void givenLatestSchema_whenSigningSecretFormatWritten_thenDefaultsToOneAndOnlyAcceptsOneOrTwo() {
    // Given: an endpoint inserted without naming the format column
    IsolatedDatabase database = SharedContainers.newDatabase("format");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    var jdbc = new JdbcTemplate(source);
    UUID org = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID endpoint = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'format')", org);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,'format','development')",
        project,
        org);
    jdbc.update(
        "INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,enabled) VALUES (?,?,'https://8.8.8.8/format','',false)",
        endpoint,
        project);
    String select = "SELECT signing_secret_format FROM endpoints WHERE id=? AND project_id=?";

    // When
    Integer defaulted = jdbc.queryForObject(select, Integer.class, endpoint, project);
    int toBound =
        jdbc.update(
            "UPDATE endpoints SET signing_secret_format = 2 WHERE id=? AND project_id=?",
            endpoint,
            project);

    // Then
    assertThat(defaulted).isEqualTo(1);
    assertThat(toBound).isEqualTo(1);
    assertThat(jdbc.queryForObject(select, Integer.class, endpoint, project)).isEqualTo(2);
    for (int unsupported : new int[] {0, 3}) {
      assertThatThrownBy(() ->
              jdbc.update(
                  "UPDATE endpoints SET signing_secret_format = ? WHERE id=? AND project_id=?",
                  unsupported,
                  endpoint,
                  project))
          .isInstanceOf(DataIntegrityViolationException.class)
          .hasMessageContaining("ck_endpoint_signing_secret_format");
    }
    assertThat(
            jdbc.queryForObject(
                """
                SELECT col_description('endpoints'::regclass, attnum) FROM pg_attribute
                WHERE attrelid = 'endpoints'::regclass AND attname = 'signing_secret_format'
                """,
                String.class))
        .isEqualTo(
            "1 = AES-256-GCM, no AAD (legacy); 2 = AES-256-GCM with AAD bound to (project_id,"
                + " endpoint_id)");
  }

  // ==================== CONSOLE ACTOR MIGRATIONS (STEP A.5, V30 TO V34) ====================

  /** The version before step A.5: the previous build's schema. */
  private static final int BEFORE_ACTOR_MIGRATIONS = 29;

  /** The {@code lock_timeout} every step A.5 migration sets. */
  private static final Duration MIGRATION_LOCK_TIMEOUT = Duration.ofSeconds(5);

  /** The NOT VALID constraints V30 to V33 add, which V34 validates, by table. */
  private static final Map<String, String> ACTOR_CONSTRAINTS =
      Map.of(
          "fk_projects_created_by", "projects",
          "fk_api_keys_created_by", "api_keys",
          "fk_api_keys_revoked_by", "api_keys",
          "ck_api_keys_revoker", "api_keys",
          "fk_cycle_actor_user", "delivery_cycles",
          "ck_cycle_replay_fields", "delivery_cycles",
          "fk_replay_audit_actor_user", "delivery_replay_audit_events",
          "ck_replay_audit_one_actor", "delivery_replay_audit_events");

  /** The fingerprint the seeded replays carry (64 lowercase hex characters). */
  private static final String SEEDED_FINGERPRINT = "c".repeat(64);

  @Test
  void givenExistingReplayCycles_whenMigrated_thenConstraintsValidAndOldRowsAccepted() {
    // Given: the previous build's schema with a delivery an API key replayed (cycle 1 and its audit
    // row) and a key revoked by the operator's SQL procedure
    JdbcTemplate jdbc = databaseAt("actorupgrade", BEFORE_ACTOR_MIGRATIONS);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/actor-upgrade");
    UUID apiKey = seedApiKey(jdbc, queued.project(), "upgrade1");
    UUID revokedKey = seedApiKey(jdbc, queued.project(), "upgrade2");
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE id = ?", revokedKey);
    seedApiKeyReplay(jdbc, queued, apiKey);
    Map<String, Object> cycleBefore = replayCycle(jdbc, queued);
    Map<String, Object> auditBefore = replayAudit(jdbc, queued);

    // When
    MigrateResult result = migrateToLatest(jdbc);

    // Then: the five migrations of step A.5 (and every later one) ran and V34 validated every
    // constraint V30 to V33 added, against the existing rows
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - BEFORE_ACTOR_MIGRATIONS);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(actorConstraints(jdbc)).isEqualTo(expectedValidatedConstraints());
    // Then: V9's unnamed CHECK, the one that required an API-key actor, was the one replaced; no
    // CHECK of delivery_cycles names an API-key-only actor any more
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_constraint
                WHERE conrelid = 'delivery_cycles'::regclass AND contype = 'c'
                  AND pg_get_constraintdef(oid) LIKE '%actor_api_key_id IS NOT NULL%'
                """,
                Integer.class))
        .isZero();
    // Then: the old rows are unchanged and name no user
    Map<String, Object> cycleAfter = replayCycle(jdbc, queued);
    assertThat(cycleAfter).containsAllEntriesOf(cycleBefore).containsEntry("actor_user_id", null);
    assertThat(cycleAfter.get("actor_api_key_id")).isEqualTo(apiKey);
    Map<String, Object> auditAfter = replayAudit(jdbc, queued);
    assertThat(auditAfter).containsAllEntriesOf(auditBefore).containsEntry("actor_user_id", null);
    assertThat(
            jdbc.queryForMap(
                "SELECT revoked_at IS NOT NULL AS revoked, revoked_by_user_id, created_by_user_id"
                    + " FROM api_keys WHERE id = ?",
                revokedKey))
        .containsEntry("revoked", true)
        .containsEntry("revoked_by_user_id", null)
        .containsEntry("created_by_user_id", null);
    // Then: the partial index of the console's active-key list exists and is valid
    assertThat(
            jdbc.queryForObject(
                """
                SELECT i.indisvalid FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_api_keys_project_active'
                """,
                Boolean.class))
        .isTrue();
  }

  @Test
  void givenCycleWithBothActors_whenInserted_thenCheckViolation() {
    // Given: the latest schema, a dead-lettered delivery, an API key and a user
    JdbcTemplate jdbc = databaseAt("bothactors", LATEST_VERSION);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/both-actors");
    UUID apiKey = seedApiKey(jdbc, queued.project(), "bothkey1");
    UUID user = seedUser(jdbc);

    // When / Then: a replay cycle naming both actors is refused by ck_cycle_replay_fields
    assertThatThrownBy(() -> insertReplayCycle(jdbc, queued, apiKey, user))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_cycle_replay_fields")
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23514"));
  }

  @Test
  void givenReplayCycleWithoutActor_whenInserted_thenCheckViolation() {
    // Given
    JdbcTemplate jdbc = databaseAt("noactor", LATEST_VERSION);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/no-actor");

    // When / Then: a replay cycle without an actor is refused by ck_cycle_replay_fields
    assertThatThrownBy(() -> insertReplayCycle(jdbc, queued, null, null))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_cycle_replay_fields")
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23514"));
  }

  /** The actor columns of a replay audit row, and whether the latest schema accepts them. */
  enum AuditActorColumns {
    API_KEY(true, false, true),
    USER(false, true, true),
    BOTH(true, true, false),
    NONE(false, false, false);

    private final boolean apiKey;
    private final boolean user;
    private final boolean accepted;

    AuditActorColumns(boolean apiKey, boolean user, boolean accepted) {
      this.apiKey = apiKey;
      this.user = user;
      this.accepted = accepted;
    }
  }

  @ParameterizedTest
  @EnumSource(AuditActorColumns.class)
  void givenReplayCycleAndAuditRow_whenInsertedWithActorColumns_thenExactlyOneActorAccepted(
      AuditActorColumns columns) {
    // Given: the latest schema, a dead-lettered delivery, an API key and a user
    JdbcTemplate jdbc = databaseAt("auditactor" + columns.ordinal(), LATEST_VERSION);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/audit-actor");
    UUID apiKey = columns.apiKey ? seedApiKey(jdbc, queued.project(), "auditkey") : null;
    UUID user = columns.user ? seedUser(jdbc) : null;

    // When: one transaction with the replay cycle and its audit row, both naming these actors
    ThrowingWork replay =
        () ->
            new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                .executeWithoutResult(status -> {
                  insertReplayCycle(jdbc, queued, apiKey, user);
                  insertReplayAudit(jdbc, queued, apiKey, user);
                });

    // Then: exactly one actor is accepted; none or both is a CHECK violation on the cycle (which
    // the transaction meets first) and nothing is written
    if (columns.accepted) {
      assertThatCode(replay::run).doesNotThrowAnyException();
      assertThat(replayAudit(jdbc, queued))
          .containsEntry("actor_api_key_id", apiKey)
          .containsEntry("actor_user_id", user);
      assertThat(replayCycle(jdbc, queued))
          .containsEntry("actor_api_key_id", apiKey)
          .containsEntry("actor_user_id", user);
    } else {
      Throwable failure = catchFailure(replay);
      assertThat(failure).isInstanceOf(DataIntegrityViolationException.class);
      assertThat(sqlStates(failure)).contains("23514");
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM delivery_cycles WHERE project_id = ? AND cycle_number = 1",
                  Integer.class,
                  queued.project()))
          .isZero();
    }
  }

  @ParameterizedTest
  @EnumSource(AuditActorColumns.class)
  void givenReplayAuditRowOfExistingCycle_whenInsertedWithActorColumns_thenAuditCheckDecides(
      AuditActorColumns columns) {
    // Given: the latest schema with a replay cycle an API key opened
    JdbcTemplate jdbc = databaseAt("auditcheck" + columns.ordinal(), LATEST_VERSION);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/audit-check");
    UUID cycleKey = seedApiKey(jdbc, queued.project(), "cyclekey");
    insertReplayCycle(jdbc, queued, cycleKey, null);
    UUID apiKey = columns.apiKey ? cycleKey : null;
    UUID user = columns.user ? seedUser(jdbc) : null;

    // When
    Throwable failure = catchFailure(() -> insertReplayAudit(jdbc, queued, apiKey, user));

    // Then: ck_replay_audit_one_actor admits exactly one actor
    if (columns.accepted) {
      assertThat(failure).isNull();
    } else {
      assertThat(failure)
          .isInstanceOf(DataIntegrityViolationException.class)
          .hasMessageContaining("ck_replay_audit_one_actor");
      assertThat(sqlStates(failure)).contains("23514");
    }
  }

  /** How the V9 replay-fields CHECK is changed before V32 looks it up. */
  enum ReplayCheckBeforeV32 {
    /** Dropped: the lookup finds no CHECK (NO_DATA_FOUND). */
    MISSING("P0002") {
      @Override
      void apply(JdbcTemplate jdbc, String v9Check) {
        // The name comes from the catalog, never from input.
        jdbc.execute("ALTER TABLE delivery_cycles DROP CONSTRAINT \"" + v9Check + "\"");
      }
    },
    /** A second CHECK that also requires an API-key actor: the lookup finds two (TOO_MANY_ROWS). */
    DUPLICATED("P0003") {
      @Override
      void apply(JdbcTemplate jdbc, String v9Check) {
        jdbc.execute(
            "ALTER TABLE delivery_cycles ADD CONSTRAINT ck_operator_copy"
                + " CHECK (cycle_number = 0 OR actor_api_key_id IS NOT NULL)");
      }
    };

    private final String sqlState;

    ReplayCheckBeforeV32(String sqlState) {
      this.sqlState = sqlState;
    }

    abstract void apply(JdbcTemplate jdbc, String v9Check);
  }

  @ParameterizedTest
  @EnumSource(ReplayCheckBeforeV32.class)
  void givenNotExactlyOneReplayFieldsCheck_whenMigrating_thenV32FailsAndChangesNothing(
      ReplayCheckBeforeV32 change) {
    // Given: a database at V31 whose delivery_cycles has no, or two, CHECKs that require an API-key
    // actor
    JdbcTemplate jdbc = databaseAt("v32lookup" + change.ordinal(), 31);
    String v9Check =
        jdbc.queryForObject(
            """
            SELECT conname FROM pg_constraint
            WHERE conrelid = 'delivery_cycles'::regclass AND contype = 'c'
              AND pg_get_constraintdef(oid) LIKE '%actor_api_key_id IS NOT NULL%'
            """,
            String.class);
    change.apply(jdbc, v9Check);

    // When
    Throwable failure = catchFailure(() -> migrateToLatest(jdbc));

    // Then: V32's lookup refuses to guess which CHECK to replace; its transaction rolled back
    // completely (no column, no named CHECK) and V31 stays the latest version
    assertThat(failure).isNotNull();
    assertThat(sqlStates(failure)).contains(change.sqlState);
    assertThat(latestVersion(jdbc)).isEqualTo(31);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_attribute
                WHERE attrelid = 'delivery_cycles'::regclass AND attname = 'actor_user_id'
                  AND NOT attisdropped
                """,
                Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM pg_constraint WHERE conname = 'ck_cycle_replay_fields'",
                Integer.class))
        .isZero();
  }

  /**
   * Where a deployment of step A.5 meets an open replay transaction of the previous build: the
   * schema the deployment starts from, and the first table of the replay that one of the remaining
   * migrations needs.
   */
  enum ReplayOpenDuring {
    /**
     * All five migrations of step A.5 (and every later one): V30 (projects) is not blocked, V31
     * waits for {@code api_keys}, on which the cycle insert's {@code fk_cycle_actor} check took ROW
     * SHARE.
     */
    ALL_MIGRATIONS(BEFORE_ACTOR_MIGRATIONS, "api_keys", LATEST_VERSION - BEFORE_ACTOR_MIGRATIONS),
    /**
     * V30 and V31 already applied: V32 waits for {@code delivery_cycles}, which the replay's cycle
     * insert holds ROW EXCLUSIVE; V32 to the latest run.
     */
    CYCLE_MIGRATIONS(31, "delivery_cycles", LATEST_VERSION - 31);

    private final int baseVersion;
    private final String waitedTable;
    private final int migrations;

    ReplayOpenDuring(int baseVersion, String waitedTable, int migrations) {
      this.baseVersion = baseVersion;
      this.waitedTable = waitedTable;
      this.migrations = migrations;
    }
  }

  /**
   * ADR-027 rule 6 evidence for step A.5, in the style of the V15/V16 test above: a replay
   * transaction of the previous build ({@code DeliveryStore.replay} at V29: endpoint {@code FOR
   * SHARE}, delivery {@code FOR UPDATE}, the cycle insert, whose {@code fk_cycle_actor} check takes
   * a key-share row lock and ROW SHARE on {@code api_keys}, the transition) stops before its audit
   * insert while the migrations run on a second connection. The first migration that needs a table
   * the replay holds asks for ACCESS EXCLUSIVE on it while holding no other application table; the
   * replay is released at once, writes its audit row and commits, and the migrations then take the
   * lock and go on, within their lock timeout. Measured on PostgreSQL 18.7: a deployment from V29
   * waits in V31 for {@code api_keys} (not, as the plan expected, in V32 for {@code
   * delivery_cycles}); one from V31 waits in V32 for {@code delivery_cycles}.
   */
  @ParameterizedTest
  @EnumSource(ReplayOpenDuring.class)
  void
      givenOpenReplayTransactionOfPreviousBuild_whenActorMigrationsRun_thenBothCommitWithoutDeadlock(
          ReplayOpenDuring during) throws Exception {
    // Given: the deployment's starting schema with a dead-lettered delivery and an API key
    JdbcTemplate jdbc = databaseAt("actorrolling" + during.ordinal(), during.baseVersion);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/actor-rolling");
    UUID apiKey = seedApiKey(jdbc, queued.project(), "rolling1");
    deadLetter(jdbc, queued);
    DataSource source = jdbc.getDataSource();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> migration = null;
    LockWait wait;
    Duration waitedBeforeRelease;
    MigrateResult result;
    try (Connection replay = source.getConnection()) {
      replay.setAutoCommit(false);
      int replayPid = backendPid(replay);
      // Given: the previous build's replay up to its audit insert
      assertThat(previousBuildReplayUpToAudit(replay, queued, apiKey)).isOne();

      // When: the migrations start and wait for the open replay
      migration = executor.submit(() -> Flyway.configure().dataSource(source).load().migrate());
      wait =
          Poll.untilPresent(
              Duration.ofSeconds(30),
              Duration.ofMillis(10),
              "a step A.5 migration waiting for the previous build's replay",
              () -> lockWaitBehind(jdbc, replayPid));
      long observed = System.nanoTime();

      // When: the replay, released at once, writes its audit row and commits
      assertThatCode(
              () -> {
                assertThat(previousBuildReplayAudit(replay, queued, apiKey)).isOne();
                replay.commit();
              })
          .as("the previous build's replay commits")
          .doesNotThrowAnyException();
      waitedBeforeRelease = Duration.ofNanos(System.nanoTime() - observed);

      // Then: the migrations take their locks and finish within their lock timeout
      result = migration.get(MIGRATION_LOCK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), migration);
    }

    // Then: the waiting migration asked for ACCESS EXCLUSIVE on one table the replay held and held
    // no other application table (one that did would have deadlocked with the replay: 40P01)
    assertThat(wait.relation()).isEqualTo(during.waitedTable);
    assertThat(wait.mode()).isEqualTo("AccessExclusiveLock");
    assertThat(wait.otherTablesHeld()).as("tables the waiting migration held").isEmpty();
    assertThat(waitedBeforeRelease).isLessThan(MIGRATION_LOCK_TIMEOUT);
    assertThat(result.migrationsExecuted).isEqualTo(during.migrations);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(actorConstraints(jdbc)).isEqualTo(expectedValidatedConstraints());
    // Then: the replay's cycle and audit row are there, attributed to the API key
    assertThat(replayCycle(jdbc, queued))
        .containsEntry("actor_api_key_id", apiKey)
        .containsEntry("actor_user_id", null);
    assertThat(replayAudit(jdbc, queued))
        .containsEntry("actor_api_key_id", apiKey)
        .containsEntry("actor_user_id", null);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE project_id = ? AND id = ?",
                String.class,
                queued.project(),
                queued.delivery()))
        .isEqualTo("PENDING");
  }

  @Test
  void
      givenOpenApiKeyAuthenticationRead_whenApiKeyMigrationRuns_thenMigrationWaitsAtMostLockTimeout()
          throws Exception {
    // Given: a database at V30 and an open transaction that has run ApiKeyAuthService's key lookup
    // (ACCESS SHARE on api_keys and projects), held beyond the migration's lock timeout
    JdbcTemplate jdbc = databaseAt("actorlocktimeout", 30);
    QueuedDelivery queued = seedQueuedDelivery(jdbc, "https://8.8.8.8/actor-lock-timeout");
    seedApiKey(jdbc, queued.project(), "readkey1");
    DataSource source = jdbc.getDataSource();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<MigrateResult> attempt = null;
    Throwable failure;
    LockWait wait;
    Duration waited;
    try (Connection reader = source.getConnection()) {
      reader.setAutoCommit(false);
      int readerPid = backendPid(reader);
      try (PreparedStatement lookup =
          reader.prepareStatement(
              """
              SELECT k.id, k.key_hash, p.id AS project_id, p.organization_id
              FROM api_keys k
              JOIN projects p ON p.id = k.project_id
              WHERE k.key_prefix = ? AND k.revoked_at IS NULL
              """)) {
        lookup.setString(1, "readkey1");
        try (ResultSet rows = lookup.executeQuery()) {
          assertThat(rows.next()).isTrue();
        }
      }

      // When: V31 runs while the read stays open
      attempt = executor.submit(() -> Flyway.configure().dataSource(source).load().migrate());
      wait =
          Poll.untilPresent(
              Duration.ofSeconds(30),
              Duration.ofMillis(10),
              "V31 waiting for the open key lookup",
              () -> lockWaitBehind(jdbc, readerPid));
      long observed = System.nanoTime();
      Future<MigrateResult> running = attempt;
      failure = catchFailure(() -> running.get(60, TimeUnit.SECONDS));
      waited = Duration.ofNanos(System.nanoTime() - observed);

      // Then: the read was never blocked by the migration and still commits
      assertThatCode(reader::commit).doesNotThrowAnyException();
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), attempt);
    }

    // Then: V31 asked for ACCESS EXCLUSIVE on api_keys only, gave up after its 5 s lock_timeout
    // (55P03) instead of queueing every later authentication behind it, and rolled back completely
    assertThat(wait.relation()).isEqualTo("api_keys");
    assertThat(wait.mode()).isEqualTo("AccessExclusiveLock");
    assertThat(wait.otherTablesHeld()).isEmpty();
    assertThat(failure).as("V31 fails instead of waiting for the read").isNotNull();
    assertThat(sqlStates(failure)).contains("55P03");
    assertThat(waited)
        .isLessThanOrEqualTo(MIGRATION_LOCK_TIMEOUT.plusSeconds(2))
        .isGreaterThan(MIGRATION_LOCK_TIMEOUT.minusSeconds(2));
    assertThat(latestVersion(jdbc)).isEqualTo(30);
    assertThat(
            jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_attribute
                WHERE attrelid = 'api_keys'::regclass AND attname = 'created_by_user_id'
                  AND NOT attisdropped
                """,
                Integer.class))
        .isZero();

    // When: the deployment is retried after the read ended
    MigrateResult retried = migrateToLatest(jdbc);

    // Then
    assertThat(retried.migrationsExecuted).isEqualTo(LATEST_VERSION - 30);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(actorConstraints(jdbc)).isEqualTo(expectedValidatedConstraints());
  }

  /**
   * A lock a migration waits for: the relation and mode it asked for, and the other application
   * tables it held a lock on while it waited.
   */
  private record LockWait(int pid, String relation, String mode, List<String> otherTablesHeld) {}

  /**
   * The relation lock that a backend waits for behind {@code blockerPid}, or empty while none does.
   */
  private static Optional<LockWait> lockWaitBehind(JdbcTemplate jdbc, int blockerPid) {
    List<LockWait> waits =
        jdbc.query(
            """
            SELECT l.pid, c.relname, l.mode
            FROM pg_locks l JOIN pg_class c ON c.oid = l.relation
            WHERE NOT l.granted AND l.locktype = 'relation' AND ? = ANY (pg_blocking_pids(l.pid))
            """,
            (rs, row) ->
                new LockWait(rs.getInt("pid"), rs.getString("relname"), rs.getString("mode"), null),
            blockerPid);
    if (waits.isEmpty()) {
      return Optional.empty();
    }
    LockWait wait = waits.getFirst();
    List<String> held =
        jdbc.queryForList(
            """
            SELECT DISTINCT c.relname FROM pg_locks l
            JOIN pg_class c ON c.oid = l.relation
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE l.pid = ? AND l.granted AND l.locktype = 'relation' AND c.relkind = 'r'
              AND n.nspname = current_schema() AND c.relname <> 'flyway_schema_history'
              AND c.relname <> ?
            ORDER BY c.relname
            """,
            String.class,
            wait.pid(),
            wait.relation());
    return Optional.of(new LockWait(wait.pid(), wait.relation(), wait.mode(), held));
  }

  /**
   * The previous build's replay statements up to its audit insert, on {@code replay}'s open
   * transaction; returns the rows the transition moved.
   */
  private static int previousBuildReplayUpToAudit(
      Connection replay, QueuedDelivery queued, UUID apiKey) throws SQLException {
    try (PreparedStatement endpoint =
        replay.prepareStatement(
            """
            SELECT e.url FROM endpoints e
            WHERE e.project_id = ?
              AND e.id = (SELECT d.endpoint_id FROM deliveries d WHERE d.project_id = ? AND d.id = ?)
            FOR SHARE OF e
            """)) {
      endpoint.setObject(1, queued.project());
      endpoint.setObject(2, queued.project());
      endpoint.setObject(3, queued.delivery());
      try (ResultSet rows = endpoint.executeQuery()) {
        assertThat(rows.next()).isTrue();
      }
    }
    try (PreparedStatement delivery =
        replay.prepareStatement(
            "SELECT cycle_number FROM deliveries WHERE project_id = ? AND id = ? FOR UPDATE")) {
      delivery.setObject(1, queued.project());
      delivery.setObject(2, queued.delivery());
      try (ResultSet rows = delivery.executeQuery()) {
        assertThat(rows.next()).isTrue();
      }
    }
    try (PreparedStatement cycle =
        replay.prepareStatement(
            """
            INSERT INTO delivery_cycles(project_id, delivery_id, cycle_number, started_at, deadline,
                policy_version, max_attempts, replay_key, replay_fingerprint, actor_api_key_id,
                reason)
            VALUES (?, ?, 1, now(), now() + interval '1 hour', 'v2', 8, 'rolling-replay', ?, ?,
                'manual-replay')
            """)) {
      cycle.setObject(1, queued.project());
      cycle.setObject(2, queued.delivery());
      cycle.setString(3, SEEDED_FINGERPRINT);
      cycle.setObject(4, apiKey);
      assertThat(cycle.executeUpdate()).isOne();
    }
    try (PreparedStatement transition =
        replay.prepareStatement(
            """
            UPDATE deliveries SET status = 'PENDING', cycle_number = 1, cycle_attempt_count = 0,
              next_attempt_at = now(), cycle_started_at = now(),
              cycle_deadline = now() + interval '1 hour', terminal_at = NULL,
              updated_at = clock_timestamp()
            WHERE project_id = ? AND id = ? AND status = 'DEAD_LETTERED' AND cycle_number = 0
            """)) {
      transition.setObject(1, queued.project());
      transition.setObject(2, queued.delivery());
      return transition.executeUpdate();
    }
  }

  // ==================== CONSOLE RATE LIMITS (STEP A.8, V35) ====================

  /** The version before step A.8: the previous build's schema. */
  private static final int BEFORE_RATE_LIMIT_MIGRATION = 34;

  @Test
  void givenV34SchemaWithUser_whenMigratedToLatest_thenEmptyLimitTablesAcceptOnlyKnownUsers() {
    // Given: the previous build's schema with a console user
    JdbcTemplate jdbc = databaseAt("ratelimitupgrade", BEFORE_RATE_LIMIT_MIGRATION);
    UUID user = seedUser(jdbc);

    // When
    MigrateResult result = migrateToLatest(jdbc);

    // Then: V35 ran and created both tables empty
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - BEFORE_RATE_LIMIT_MIGRATION);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM console_request_limits", Integer.class))
        .isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM console_action_limits", Integer.class))
        .isZero();
    // Then: a request window of an existing user is accepted, one of an unknown user refused
    jdbc.update(
        "INSERT INTO console_request_limits (user_id, window_end, requests)"
            + " VALUES (?, now() + interval '1 minute', 1)",
        user);
    assertThatThrownBy(() ->
            jdbc.update(
                "INSERT INTO console_request_limits (user_id, window_end, requests)"
                    + " VALUES (?, now(), 1)",
                UUID.randomUUID()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23503"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"ab", "Organization-create", "organization_create", "1abc", "-abc"})
  void givenActionNameOutsideThePattern_whenActionLimitInserted_thenCheckViolation(String action) {
    // Given
    JdbcTemplate jdbc = databaseAt("ratelimitaction", LATEST_VERSION);

    // When / Then: only lower-case letters and dashes, 3 to 32 characters, a letter first
    assertThatThrownBy(() ->
            jdbc.update(
                "INSERT INTO console_action_limits (action, subject_id, window_end, count)"
                    + " VALUES (?, ?, now(), 1)",
                action,
                UUID.randomUUID()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23514"));
  }

  @Test
  void givenNonPositiveCounts_whenLimitRowsInserted_thenCheckViolations() {
    // Given
    JdbcTemplate jdbc = databaseAt("ratelimitcount", LATEST_VERSION);
    UUID user = seedUser(jdbc);

    // When / Then: a stored window has counted at least one request or action
    assertThatThrownBy(() ->
            jdbc.update(
                "INSERT INTO console_request_limits (user_id, window_end, requests)"
                    + " VALUES (?, now(), 0)",
                user))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23514"));
    assertThatThrownBy(() ->
            jdbc.update(
                "INSERT INTO console_action_limits (action, subject_id, window_end, count)"
                    + " VALUES ('organization-create', ?, now(), 0)",
                user))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23514"));
  }

  // ==================== EMAIL OUTBOX (docs/EMAIL_PLAN.md, V36) ====================

  /** The version before the email outbox: the previous build's schema. */
  private static final int BEFORE_EMAIL_MIGRATION = 35;

  @Test
  void
      givenV35SchemaWithUserAndOrganization_whenMigratedToLatest_thenEmptyEmailTableAcceptsAValidRow() {
    // Given: the previous build's schema with a user and an organization
    JdbcTemplate jdbc = databaseAt("emailupgrade", BEFORE_EMAIL_MIGRATION);
    UUID user = seedUser(jdbc);
    UUID organization = seedOrganization(jdbc);

    // When
    MigrateResult result = migrateToLatest(jdbc);

    // Then: V36 ran and created the table empty
    assertThat(result.migrationsExecuted).isEqualTo(LATEST_VERSION - BEFORE_EMAIL_MIGRATION);
    assertThat(latestVersion(jdbc)).isEqualTo(LATEST_VERSION);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Integer.class)).isZero();
    // Then: a waiting row of an existing organization and user is accepted
    Map<String, Object> row = validWaitingEmail(organization);
    row.put("recipient_user_id", user);
    insertEmail(jdbc, row);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Integer.class)).isOne();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidEmailRows")
  void givenRowBreakingAnEmailConstraint_whenInserted_thenRefused(
      String label, Map<String, Object> changes, String sqlState) {
    // Given
    JdbcTemplate jdbc = databaseAt("emailconstraint", LATEST_VERSION);
    Map<String, Object> row = validWaitingEmail(seedOrganization(jdbc));
    row.putAll(changes);

    // When / Then
    assertThatThrownBy(() -> insertEmail(jdbc, row))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).as(label).contains(sqlState));
  }

  static Stream<Arguments> invalidEmailRows() {
    Instant now = Instant.parse("2026-12-14T10:00:00Z");
    Timestamp later = Timestamp.from(now.plusSeconds(3600));
    Timestamp at = Timestamp.from(now);
    String check = "23514";
    return Stream.of(
        Arguments.of("a lower-case kind", Map.of("kind", "api_key_created"), check),
        Arguments.of("an unknown state", Map.of("state", "QUEUED"), check),
        Arguments.of("a priority of 0", Map.of("priority", 0), check),
        Arguments.of("an upper-case address", Map.of("recipient_address", "A@example.com"), check),
        Arguments.of("an address without an at sign", Map.of("recipient_address", "nobody"), check),
        Arguments.of("a waiting row due at its deadline", due(at, at), check),
        Arguments.of("a waiting row due after its deadline", due(later, at), check),
        Arguments.of("a waiting row without content", nullContent(), check),
        Arguments.of(
            "a terminal row that still holds content",
            Map.of("state", "CANCELLED", "terminal_at", at),
            check),
        Arguments.of("a terminal row without its time", terminalWithoutTime(), check),
        Arguments.of("a waiting row with a terminal time", Map.of("terminal_at", at), check),
        Arguments.of("a sending row without a lease", Map.of("state", "SENDING"), check),
        Arguments.of("a sent row without its sent time", sentWithoutTime(at), check),
        Arguments.of("a waiting row without an address", nullAddress(), check),
        Arguments.of("an invitation row without its token hash", invitation(null), check),
        Arguments.of("an invitation token hash of the wrong shape", invitation("XYZ"), check),
        Arguments.of(
            "a security row with a token hash",
            Map.of("subject_fingerprint", "f".repeat(64)),
            check),
        Arguments.of("a key version with a space", Map.of("content_key_version", "v 1"), check),
        Arguments.of("a nonce of the wrong length", Map.of("content_nonce", new byte[8]), check),
        Arguments.of("an unknown provider", Map.of("provider", "smtp"), check),
        Arguments.of(
            "an unknown organization", Map.of("organization_id", UUID.randomUUID()), "23503"),
        Arguments.of(
            "an unknown recipient", Map.of("recipient_user_id", UUID.randomUUID()), "23503"),
        Arguments.of("an overlong dedupe key", Map.of("dedupe_key", "k".repeat(161)), "22001"));
  }

  @Test
  void givenTwoRowsWithOneDedupeKey_whenInserted_thenTheSecondIsRefused() {
    // Given
    JdbcTemplate jdbc = databaseAt("emaildedupe", LATEST_VERSION);
    UUID organization = seedOrganization(jdbc);
    Map<String, Object> first = validWaitingEmail(organization);
    insertEmail(jdbc, first);
    Map<String, Object> second = validWaitingEmail(organization);
    second.put("dedupe_key", first.get("dedupe_key"));

    // When / Then: fleet-wide uniqueness of the dedupe key (a repeated event is never mailed twice)
    assertThatThrownBy(() -> insertEmail(jdbc, second))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertThat(sqlStates(failure)).contains("23505"));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"SENT", "FAILED", "CANCELLED"})
  void givenTerminalRowWithoutContentOrLease_whenInserted_thenAccepted(String state) {
    // Given
    JdbcTemplate jdbc = databaseAt("emailterminal", LATEST_VERSION);
    Map<String, Object> row = validWaitingEmail(seedOrganization(jdbc));
    Timestamp at = Timestamp.from(Instant.parse("2026-12-14T10:00:00Z"));
    row.put("state", state);
    row.put("content_ciphertext", null);
    row.put("content_nonce", null);
    row.put("content_key_version", null);
    row.put("terminal_at", at);
    row.put("sent_at", state.equals("SENT") ? at : null);

    // When / Then: the shape the terminal transition leaves behind (R8) is legal, even past the
    // deadline
    row.put("expires_at", Timestamp.from(Instant.parse("2026-12-14T09:00:00Z")));
    insertEmail(jdbc, row);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_messages WHERE state = ?", Integer.class, state))
        .isOne();
  }

  private static Map<String, Object> due(Timestamp availableAt, Timestamp expiresAt) {
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("available_at", availableAt);
    changes.put("expires_at", expiresAt);
    return changes;
  }

  private static Map<String, Object> nullContent() {
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("content_ciphertext", null);
    changes.put("content_nonce", null);
    changes.put("content_key_version", null);
    return changes;
  }

  private static Map<String, Object> terminalWithoutTime() {
    Map<String, Object> changes = nullContent();
    changes.put("state", "CANCELLED");
    return changes;
  }

  private static Map<String, Object> nullAddress() {
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("recipient_address", null);
    return changes;
  }

  private static Map<String, Object> sentWithoutTime(Timestamp at) {
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("state", "SENT");
    changes.put("terminal_at", at);
    changes.put("content_ciphertext", null);
    changes.put("content_nonce", null);
    changes.put("content_key_version", null);
    return changes;
  }

  private static Map<String, Object> invitation(String fingerprint) {
    Map<String, Object> changes = new LinkedHashMap<>();
    changes.put("kind", "INVITATION");
    changes.put("subject_type", "INVITATION");
    changes.put("subject_fingerprint", fingerprint);
    return changes;
  }

  /** The columns of a valid waiting security row of {@code organization}; tests change some. */
  private static Map<String, Object> validWaitingEmail(UUID organization) {
    Instant now = Instant.parse("2026-12-14T10:00:00Z");
    UUID id = UUID.randomUUID();
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("id", id);
    row.put("kind", "API_KEY_CREATED");
    row.put("template_version", 1);
    row.put("organization_id", organization);
    row.put("recipient_address", "recipient@example.com");
    row.put("subject_type", "API_KEY");
    row.put("subject_id", UUID.randomUUID());
    row.put("dedupe_key", "API_KEY_CREATED:" + id);
    row.put("priority", 1);
    row.put("state", "PENDING");
    row.put("content_ciphertext", new byte[] {1});
    row.put("content_nonce", new byte[12]);
    row.put("content_key_version", "v1");
    row.put("available_at", Timestamp.from(now));
    row.put("expires_at", Timestamp.from(now.plusSeconds(23 * 3600)));
    row.put("created_at", Timestamp.from(now));
    return row;
  }

  /** Inserts {@code row}; the column names are the constants of this test, never input. */
  private static void insertEmail(JdbcTemplate jdbc, Map<String, Object> row) {
    String columns = String.join(", ", row.keySet());
    String placeholders = String.join(", ", row.keySet().stream().map(name -> "?").toList());
    jdbc.update(
        "INSERT INTO email_messages (" + columns + ") VALUES (" + placeholders + ")",
        row.values().toArray());
  }

  private static UUID seedOrganization(JdbcTemplate jdbc) {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'Upgrade')", id);
    return id;
  }

  /** The previous build's replay audit insert, on {@code replay}'s open transaction. */
  private static int previousBuildReplayAudit(Connection replay, QueuedDelivery queued, UUID apiKey)
      throws SQLException {
    try (PreparedStatement audit =
        replay.prepareStatement(
            """
            INSERT INTO delivery_replay_audit_events(id, project_id, delivery_id,
                previous_cycle_number, new_cycle_number, actor_api_key_id, replay_fingerprint,
                action, created_at)
            VALUES (gen_random_uuid(), ?, ?, 0, 1, ?, ?, 'REPLAYED', now())
            """)) {
      audit.setObject(1, queued.project());
      audit.setObject(2, queued.delivery());
      audit.setObject(3, apiKey);
      audit.setString(4, SEEDED_FINGERPRINT);
      return audit.executeUpdate();
    }
  }

  /** A fresh database migrated to {@code version}. */
  private static JdbcTemplate databaseAt(String name, int version) {
    IsolatedDatabase database = SharedContainers.newDatabase(name);
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).target(String.valueOf(version)).load().migrate();
    return new JdbcTemplate(source);
  }

  private static MigrateResult migrateToLatest(JdbcTemplate jdbc) {
    return Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();
  }

  /** An active API key of {@code project} with {@code prefix} and a synthetic hash. */
  private static UUID seedApiKey(JdbcTemplate jdbc, UUID project, String prefix) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash) VALUES (?, ?, ?, ?, ?)",
        id,
        project,
        "upgrade key " + prefix,
        prefix,
        "d".repeat(64));
    return id;
  }

  /** An active console user. */
  private static UUID seedUser(JdbcTemplate jdbc) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO users (id, subject, email, email_normalized, email_verified)"
            + " VALUES (?, ?, 'upgrade@example.com', 'upgrade@example.com', true)",
        id,
        id.toString());
    return id;
  }

  /** Dead-letters the seeded delivery and closes its cycle 0. */
  private static void deadLetter(JdbcTemplate jdbc, QueuedDelivery queued) {
    new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
        .executeWithoutResult(status -> {
          jdbc.update(
              """
              UPDATE deliveries SET status = 'DEAD_LETTERED', next_attempt_at = NULL,
                terminal_at = now()
              WHERE project_id = ? AND id = ?
              """,
              queued.project(),
              queued.delivery());
          jdbc.update(
              """
              UPDATE delivery_cycles SET terminal_status = 'DEAD_LETTERED', terminal_at = now()
              WHERE project_id = ? AND delivery_id = ? AND cycle_number = 0
              """,
              queued.project(),
              queued.delivery());
        });
  }

  /** The previous build's completed replay of the seeded delivery by {@code apiKey}. */
  private static void seedApiKeyReplay(JdbcTemplate jdbc, QueuedDelivery queued, UUID apiKey) {
    deadLetter(jdbc, queued);
    try (Connection replay = jdbc.getDataSource().getConnection()) {
      replay.setAutoCommit(false);
      assertThat(previousBuildReplayUpToAudit(replay, queued, apiKey)).isOne();
      assertThat(previousBuildReplayAudit(replay, queued, apiKey)).isOne();
      replay.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("The seeded replay failed", failure);
    }
  }

  /** Inserts cycle 1 of the seeded delivery with the given actor columns (each may be null). */
  private static void insertReplayCycle(
      JdbcTemplate jdbc, QueuedDelivery queued, UUID apiKey, UUID user) {
    jdbc.update(
        """
        INSERT INTO delivery_cycles(project_id, delivery_id, cycle_number, started_at, deadline,
            policy_version, max_attempts, replay_key, replay_fingerprint, actor_api_key_id,
            actor_user_id, reason)
        VALUES (?, ?, 1, now(), now() + interval '1 hour', 'v2', 8, 'actor-check', ?, ?, ?,
            'manual-replay')
        """,
        queued.project(),
        queued.delivery(),
        SEEDED_FINGERPRINT,
        apiKey,
        user);
  }

  /** Inserts the audit row of cycle 1 with the given actor columns (each may be null). */
  private static void insertReplayAudit(
      JdbcTemplate jdbc, QueuedDelivery queued, UUID apiKey, UUID user) {
    jdbc.update(
        """
        INSERT INTO delivery_replay_audit_events(id, project_id, delivery_id,
            previous_cycle_number, new_cycle_number, actor_api_key_id, actor_user_id,
            replay_fingerprint, action)
        VALUES (gen_random_uuid(), ?, ?, 0, 1, ?, ?, ?, 'REPLAYED')
        """,
        queued.project(),
        queued.delivery(),
        apiKey,
        user,
        SEEDED_FINGERPRINT);
  }

  private static Map<String, Object> replayCycle(JdbcTemplate jdbc, QueuedDelivery queued) {
    return jdbc.queryForMap(
        "SELECT * FROM delivery_cycles WHERE project_id = ? AND delivery_id = ? AND cycle_number = 1",
        queued.project(),
        queued.delivery());
  }

  private static Map<String, Object> replayAudit(JdbcTemplate jdbc, QueuedDelivery queued) {
    return jdbc.queryForMap(
        "SELECT * FROM delivery_replay_audit_events WHERE project_id = ? AND delivery_id = ?",
        queued.project(),
        queued.delivery());
  }

  /** Each step A.5 constraint as {@code "<table>.<name>"} with whether it is validated. */
  private static Map<String, Boolean> actorConstraints(JdbcTemplate jdbc) {
    Map<String, Boolean> constraints = new TreeMap<>();
    jdbc.query(
        """
        SELECT c.conrelid::regclass::text AS table_name, c.conname, c.convalidated
        FROM pg_constraint c
        WHERE c.conname::text = ANY (?)
        """,
        rs -> {
          constraints.put(
              rs.getString("table_name") + "." + rs.getString("conname"),
              rs.getBoolean("convalidated"));
        },
        (Object) ACTOR_CONSTRAINTS.keySet().toArray(String[]::new));
    return constraints;
  }

  private static Map<String, Boolean> expectedValidatedConstraints() {
    Map<String, Boolean> expected = new TreeMap<>();
    ACTOR_CONSTRAINTS.forEach((name, table) -> expected.put(table + "." + name, true));
    return expected;
  }

  private static Map<String, String> outboxIndexes(JdbcTemplate jdbc) {
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = 'outbox_messages'
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    return indexes;
  }

  /** Copies the packaged migrations up to {@code maxVersion} into {@code target}. */
  private static int copyMigrationsUpTo(int maxVersion, Path target) throws IOException {
    int copied = 0;
    for (Resource migration :
        new PathMatchingResourcePatternResolver()
            .getResources("classpath:db/migration/V*__*.sql")) {
      String name = migration.getFilename();
      Matcher version = MIGRATION_VERSION.matcher(name);
      if (!version.matches()) {
        throw new IllegalStateException("Unexpected migration file name " + name);
      }
      if (Integer.parseInt(version.group(1)) <= maxVersion) {
        try (InputStream content = migration.getInputStream()) {
          Files.copy(content, target.resolve(name));
        }
        copied++;
      }
    }
    return copied;
  }
}
