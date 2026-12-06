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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaUpgradeIntegrationTest {

  /** The highest migration version in db/migration. */
  private static final int LATEST_VERSION = 26;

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
