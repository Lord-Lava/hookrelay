package com.hookrelay.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaUpgradeIntegrationTest {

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

    // Then: the five work indexes exist with their partial predicates
    Map<String, String> indexes = new HashMap<>();
    jdbc.query(
        """
        SELECT indexname, indexdef FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = 'deliveries'
        """,
        rs -> {
          indexes.put(rs.getString("indexname"), rs.getString("indexdef"));
        });
    assertThat(indexes)
        .hasEntrySatisfying(
            "idx_deliveries_due_global",
            def ->
                assertThat(def)
                    .contains("(next_attempt_at, created_at, id)")
                    .contains("'PENDING'")
                    .contains("'RETRY_SCHEDULED'"))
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
    // Then: the project-wide control table is marked deprecated
    assertThat(
            jdbc.queryForObject(
                "SELECT obj_description('project_dispatch_controls'::regclass, 'pg_class')",
                String.class))
        .startsWith("Deprecated since remediation step R3.2");
    assertThat(
            jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success", Integer.class))
        .isEqualTo(15);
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
        .isEqualTo(15);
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
        .isEqualTo(15);
  }

  @Test
  void givenV14SchemaWithV15ProcedureAppliedOutOfBand_whenMigratingToLatest_thenNothingRebuilt() {
    // Given: a V14 database on which an operator ran the populated-table procedure of the deploy
    // runbook, section C (column, concurrent index build, NOT VALID constraint swap, VALIDATE)
    JdbcTemplate jdbc = v14Database("upgradev15oob");
    runOutOfBandProcedure(jdbc, true);
    V15Objects before = v15Objects(jdbc);

    // When
    Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();

    // Then: the migration recognised the column, the index and the validated CHECK by their full
    // definitions and rebuilt none of them
    assertThat(v15Objects(jdbc)).isEqualTo(before);
    assertThat(before.constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
    assertThat(latestVersion(jdbc)).isEqualTo(15);
  }

  @Test
  void givenV15ConstraintSwappedButNotValidated_whenMigratingToLatest_thenOnlyValidated() {
    // Given: the operator stopped after the NOT VALID swap (procedure step 3 not run)
    JdbcTemplate jdbc = v14Database("v15notvalid");
    runOutOfBandProcedure(jdbc, false);
    V15Objects before = v15Objects(jdbc);
    assertThat(before.constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK + " NOT VALID");

    // When
    Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate();

    // Then: the same constraint, now validated
    V15Objects after = v15Objects(jdbc);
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
    assertThat(v15Objects(jdbc).constraintDefinition()).isEqualTo(V15_DESTINATION_CHECK);
    UUID[] delivery = seedQueuedDelivery(jdbc, "https://8.8.8.8/hook");
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE deliveries SET destination_url='http://8.8.8.8/plain' WHERE project_id=? AND id=?",
                delivery[0],
                delivery[1]))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ck_delivery_destination");
  }

  @Test
  void
      givenIndexOfTheV15NameWithAnotherDefinition_whenMigratingToLatest_thenFailsNamingTheRunbook() {
    // Given: an index named like V15's on the wrong column
    JdbcTemplate jdbc = v14Database("v15badindex");
    jdbc.execute(
        "CREATE INDEX idx_endpoints_url_changed_at ON endpoints (updated_at) WHERE deleted_at IS NULL");

    // When / Then: the migration stops instead of keeping or silently rebuilding it
    assertThatThrownBy(() -> Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate())
        .hasMessageContaining(
            "idx_endpoints_url_changed_at exists but is invalid or not the V15 index")
        .hasMessageContaining("deploy-rollback-rollforward.md, section C");
    assertThat(latestVersion(jdbc)).isEqualTo(14);
  }

  @Test
  void givenUrlChangedAtColumnOfAnotherType_whenMigratingToLatest_thenFailsNamingTheRunbook() {
    // Given: a column named like V15's but nullable and without the default
    JdbcTemplate jdbc = v14Database("v15badcolumn");
    jdbc.execute("ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ");

    // When / Then
    assertThatThrownBy(() -> Flyway.configure().dataSource(jdbc.getDataSource()).load().migrate())
        .hasMessageContaining("endpoints.url_changed_at exists but is not TIMESTAMPTZ NOT NULL")
        .hasMessageContaining("deploy-rollback-rollforward.md, section C");
    assertThat(latestVersion(jdbc)).isEqualTo(14);
  }

  /**
   * The definition of {@code ck_delivery_destination} after V15, as PostgreSQL 18 renders it; V15
   * compares the existing constraint against exactly this text.
   */
  private static final String V15_DESTINATION_CHECK =
      "CHECK (((destination_url ~~ 'https://%'::text) AND ((octet_length(destination_url) >= 9)"
          + " AND (octet_length(destination_url) <= 2048))))";

  /** The catalog identity of V15's three objects, to prove that a run rebuilt none of them. */
  private record V15Objects(
      String constraintOid, String constraintDefinition, String indexOid, int columnNumber) {}

  private static V15Objects v15Objects(JdbcTemplate jdbc) {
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
            new V15Objects(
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
   * {@code destination}; returns the project and delivery ids.
   */
  private static UUID[] seedQueuedDelivery(JdbcTemplate jdbc, String destination) {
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
    return new UUID[] {project, delivery};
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
}
