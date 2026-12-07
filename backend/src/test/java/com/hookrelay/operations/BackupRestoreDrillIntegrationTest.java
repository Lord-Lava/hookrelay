package com.hookrelay.operations;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.ValidateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The logical backup drill of remediation step R8.5 against real PostgreSQL servers: a migrated and
 * seeded schema is dumped with the server's own {@code pg_dump -Fc} (the artefact {@code
 * scripts/backup/pg-dump.sh} produces), restored with {@code pg_restore} into a second, fresh
 * server, and the restored copy must carry the same rows, the same Flyway history and the same
 * lease columns. Nothing here mocks the dump or the restore tools. The Docker-level drill with
 * pgBackRest, point-in-time recovery and the application readiness check is {@code
 * scripts/backup/drill-ci.sh} (nightly workflow).
 *
 * <p>Step A.1 adds Keycloak's database: the e2e-tagged drill dumps the database of a real Keycloak
 * that imported realm hookrelay ({@link KeycloakTestContainer}) and restores it into the fresh
 * server, where the realm and its signing keys must be present.
 */
class BackupRestoreDrillIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final String DUMP_IN_CONTAINER = "/tmp/hookrelay-drill.dump";
  private static final byte[] NONCE = new byte[12];

  /** The fresh server a dump is restored into; one per class, a schema per test. */
  private static PostgreSQLContainer target;

  private final List<String> restoredSchemas = new ArrayList<>();
  private String otherSchema;

  @BeforeAll
  static void startTarget() {
    target = new PostgreSQLContainer(SharedContainers.POSTGRES_IMAGE);
    target.start();
  }

  @AfterAll
  static void stopTarget() {
    if (target != null) {
      target.stop();
    }
  }

  @AfterEach
  void dropRestoredAndOtherSchemas() {
    JdbcTemplate targetJdbc = targetJdbc(null);
    for (String restored : restoredSchemas) {
      targetJdbc.execute("DROP SCHEMA IF EXISTS " + restored + " CASCADE");
    }
    restoredSchemas.clear();
    if (otherSchema != null) {
      jdbc.execute("DROP SCHEMA IF EXISTS " + otherSchema + " CASCADE");
      otherSchema = null;
    }
  }

  // ==================== DUMP AND RESTORE TESTS ====================

  @Test
  void
      givenMigratedAndSeededSchema_whenDumpedAndRestoredIntoFreshInstance_thenRowCountsAndFlywayVersionMatch()
          throws Exception {
    // Given
    seedEveryReachableTable(schema, project, endpoint, event);
    Map<String, Long> sourceCounts = countsPerTable(jdbc, schema);

    // When
    dumpAndRestore(schema);
    JdbcTemplate restored = targetJdbc(schema);
    Map<String, Long> restoredCounts = countsPerTable(restored, schema);

    // Then
    assertThat(sourceCounts.keySet()).hasSizeGreaterThanOrEqualTo(16);
    assertThat(restoredCounts).isEqualTo(sourceCounts);
    assertThat(sourceCounts)
        .containsKeys(
            "organizations",
            "projects",
            "api_keys",
            "endpoints",
            "endpoint_subscriptions",
            "events",
            "outbox_messages",
            "deliveries",
            "delivery_cycles",
            "delivery_attempts",
            "event_fanouts",
            "endpoint_audit_events",
            "project_request_limits",
            "endpoint_dispatch_controls",
            "flyway_schema_history");
    for (String table :
        List.of(
            "organizations",
            "projects",
            "api_keys",
            "endpoints",
            "endpoint_subscriptions",
            "events",
            "outbox_messages",
            "deliveries",
            "delivery_cycles",
            "delivery_attempts",
            "event_fanouts",
            "endpoint_audit_events",
            "project_request_limits",
            "endpoint_dispatch_controls")) {
      assertThat(restoredCounts.get(table)).as("rows restored into %s", table).isPositive();
    }
    assertThat(flywayHead(restored, schema)).isEqualTo(flywayHead(jdbc, schema));
    assertThat(flywayHead(restored, schema).version()).isEqualTo(latestMigrationVersion());
  }

  @Test
  void givenRestoredSchema_whenFlywayValidates_thenValidationSucceedsWithNoPendingMigrations()
      throws Exception {
    // Given
    seedEveryReachableTable(schema, project, endpoint, event);
    dumpAndRestore(schema);
    Flyway flyway =
        Flyway.configure()
            .dataSource(targetSource(null))
            .schemas(schema)
            .defaultSchema(schema)
            .load();

    // When
    ValidateResult result = flyway.validateWithResult();

    // Then
    assertThat(result.validationSuccessful).isTrue();
    assertThat(result.errorDetails).isNull();
    assertThat(flyway.info().pending()).isEmpty();
    assertThat(flyway.info().current().getVersion().getVersion())
        .isEqualTo(latestMigrationVersion());
  }

  @Test
  void givenInProgressDeliveryInBackup_whenRestored_thenLeaseColumnsIntactForRecovery()
      throws Exception {
    // Given
    seedEveryReachableTable(schema, project, endpoint, event);
    UUID inProgress = UUID.randomUUID();
    UUID leaseToken = UUID.randomUUID();
    // PostgreSQL stores microseconds and pgJDBC rounds a finer value; Linux clocks give
    // nanoseconds.
    Timestamp leaseExpires =
        Timestamp.from(Instant.now().minusSeconds(120).truncatedTo(ChronoUnit.MICROS));
    insertDelivery(inProgress, event, "IN_PROGRESS", "drill-worker-1", leaseToken, leaseExpires);
    Map<String, Object> before = deliveryLease(jdbc, inProgress);

    // When
    dumpAndRestore(schema);
    Map<String, Object> after = deliveryLease(targetJdbc(schema), inProgress);

    // Then
    assertThat(after).isEqualTo(before);
    assertThat(after)
        .containsEntry("status", "IN_PROGRESS")
        .containsEntry("lease_owner", "drill-worker-1")
        .containsEntry("lease_token", leaseToken);
    assertThat(((Timestamp) after.get("lease_expires_at")).toInstant())
        .isEqualTo(leaseExpires.toInstant());
  }

  // ==================== SCOPE TESTS ====================

  @Test
  void givenDumpOfOtherSchema_whenRestoredIntoTargetSchema_thenNoCrossSchemaRows()
      throws Exception {
    // Given
    seedEveryReachableTable(schema, project, endpoint, event);
    otherSchema = "delivery_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.execute("CREATE SCHEMA " + otherSchema);
    // A table of its own, not a second migration: V16 checks index names database-wide, so the
    // full migration cannot run twice in one database.
    jdbc.execute(
        "CREATE TABLE " + otherSchema + ".organizations (id uuid PRIMARY KEY, name text NOT NULL)");
    UUID otherOrganization = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO " + otherSchema + ".organizations(id,name) VALUES (?, 'other-schema')",
        otherOrganization);

    // When
    dumpAndRestore(schema);
    JdbcTemplate restored = targetJdbc(null);

    // Then
    Integer otherSchemaPresent =
        restored.queryForObject(
            "SELECT count(*) FROM information_schema.schemata WHERE schema_name = ?",
            Integer.class,
            otherSchema);
    assertThat(otherSchemaPresent).isZero();
    assertThat(
            restored.queryForObject(
                "SELECT count(*) FROM pg_namespace WHERE nspname = ?", Integer.class, otherSchema))
        .isZero();
    Long foreignRows =
        targetJdbc(schema)
            .queryForObject(
                "SELECT count(*) FROM organizations WHERE id = ?", Long.class, otherOrganization);
    assertThat(foreignRows).isZero();
    assertThat(countsPerTable(targetJdbc(schema), schema).get("organizations")).isEqualTo(1L);
  }

  // ==================== KEYCLOAK DATABASE (step A.1) ====================

  @Test
  @Tag(Tags.E2E)
  void givenBackupWithKeycloakDatabase_whenRestored_thenHookrelayRealmPresent() throws Exception {
    // Given: the database of a running Keycloak that imported realm hookrelay
    String source = KeycloakTestContainer.instance().database().name();
    String restored =
        "keycloak_restored_" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    JdbcTemplate targetServer = targetJdbc(null);

    try {
      // When: pg_dump -Fc of the whole database, as scripts/backup/pg-dump.sh dumps keycloak, and
      // pg_restore into a new database of the fresh server
      ExecResult dump =
          postgres.execInContainer(
              "pg_dump",
              "-Fc",
              "--no-owner",
              "--no-acl",
              "-U",
              postgres.getUsername(),
              "-d",
              source,
              "-f",
              DUMP_IN_CONTAINER);
      assertThat(dump.getExitCode()).as("pg_dump: %s", dump.getStderr()).isZero();
      copyDumpToTarget();
      // The database name is generated by this test, never external input.
      targetServer.execute("CREATE DATABASE " + restored);
      ExecResult restore =
          target.execInContainer(
              "pg_restore",
              "--no-owner",
              "--no-acl",
              "--exit-on-error",
              "-U",
              target.getUsername(),
              "-d",
              restored,
              DUMP_IN_CONTAINER);
      assertThat(restore.getExitCode()).as("pg_restore: %s", restore.getStderr()).isZero();

      // Then: the realm row and the realm's signing keys, which live in the database, so tokens
      // issued before the backup stay verifiable after the restore (A.1 H.6)
      JdbcTemplate keycloak = targetDatabase(restored);
      assertThat(
              keycloak.queryForObject(
                  "SELECT count(*) FROM realm WHERE name = 'hookrelay'", Integer.class))
          .isEqualTo(1);
      assertThat(
              keycloak.queryForObject(
                  """
                  SELECT count(*) FROM component c JOIN realm r ON r.id = c.realm_id
                  WHERE r.name = 'hookrelay' AND c.provider_type = 'org.keycloak.keys.KeyProvider'
                  """,
                  Integer.class))
          .isPositive();
      assertThat(
              keycloak.queryForObject(
                  """
                  SELECT count(*) FROM client c JOIN realm r ON r.id = c.realm_id
                  WHERE r.name = 'hookrelay' AND c.client_id = 'hookrelay-dashboard'
                  """,
                  Integer.class))
          .isEqualTo(1);
    } finally {
      target.execInContainer("rm", "-f", DUMP_IN_CONTAINER);
      targetServer.execute("DROP DATABASE IF EXISTS " + restored + " WITH (FORCE)");
    }
  }

  // ==================== HELPERS ====================

  /** Dumps {@code dumpedSchema} on the source server and restores it into the fresh target. */
  private void dumpAndRestore(String dumpedSchema) throws IOException, InterruptedException {
    // The schema name is generated by this test, never external input.
    ExecResult dump =
        postgres.execInContainer(
            "pg_dump",
            "-Fc",
            "--no-owner",
            "--no-acl",
            "-n",
            dumpedSchema,
            "-U",
            postgres.getUsername(),
            "-d",
            postgres.getDatabaseName(),
            "-f",
            DUMP_IN_CONTAINER);
    assertThat(dump.getExitCode()).as("pg_dump: %s", dump.getStderr()).isZero();
    copyDumpToTarget();
    ExecResult restore =
        target.execInContainer(
            "pg_restore",
            "--no-owner",
            "--no-acl",
            "--exit-on-error",
            "-U",
            target.getUsername(),
            "-d",
            target.getDatabaseName(),
            DUMP_IN_CONTAINER);
    assertThat(restore.getExitCode()).as("pg_restore: %s", restore.getStderr()).isZero();
    restoredSchemas.add(dumpedSchema);
  }

  /** Moves the dump file from the source server's container to the fresh target's. */
  private void copyDumpToTarget() throws IOException, InterruptedException {
    Path local = Files.createTempFile("hookrelay-drill", ".dump");
    try {
      postgres.copyFileFromContainer(DUMP_IN_CONTAINER, local.toString());
      assertThat(Files.size(local)).isPositive();
      target.copyFileToContainer(Transferable.of(Files.readAllBytes(local)), DUMP_IN_CONTAINER);
    } finally {
      Files.deleteIfExists(local);
      postgres.execInContainer("rm", "-f", DUMP_IN_CONTAINER);
    }
  }

  /** A template on another database of the fresh target server. */
  private JdbcTemplate targetDatabase(String database) {
    String url = target.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    return new JdbcTemplate(
        new DriverManagerDataSource(url, target.getUsername(), target.getPassword()));
  }

  private DriverManagerDataSource sourceSource(String schemaName) {
    return new DriverManagerDataSource(
        postgres.getJdbcUrl()
            + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
            + "currentSchema="
            + schemaName,
        postgres.getUsername(),
        postgres.getPassword());
  }

  private DriverManagerDataSource targetSource(String schemaName) {
    String url = target.getJdbcUrl();
    if (schemaName != null) {
      url += (url.contains("?") ? "&" : "?") + "currentSchema=" + schemaName;
    }
    return new DriverManagerDataSource(url, target.getUsername(), target.getPassword());
  }

  private JdbcTemplate targetJdbc(String schemaName) {
    return new JdbcTemplate(targetSource(schemaName));
  }

  /** Row count of every base table of the schema, by table name. */
  private static Map<String, Long> countsPerTable(JdbcTemplate template, String schemaName) {
    List<String> tables =
        template.queryForList(
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY table_name
            """,
            String.class,
            schemaName);
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table : tables) {
      // Names come from the catalog of a schema this test created.
      counts.put(
          table,
          template.queryForObject(
              "SELECT count(*) FROM \"" + schemaName + "\".\"" + table + "\"", Long.class));
    }
    return counts;
  }

  /** The newest migration on the classpath, so adding a migration does not break this test. */
  private String latestMigrationVersion() {
    MigrationInfo[] migrations =
        Flyway.configure()
            .dataSource(targetSource(null))
            .schemas(schema)
            .defaultSchema(schema)
            .load()
            .info()
            .all();
    return migrations[migrations.length - 1].getVersion().getVersion();
  }

  private record FlywayHead(int installedRank, String version) {}

  private static FlywayHead flywayHead(JdbcTemplate template, String schemaName) {
    return template.queryForObject(
        "SELECT max(installed_rank), max(version::int)::text FROM \""
            + schemaName
            + "\".flyway_schema_history WHERE success",
        (rs, row) -> new FlywayHead(rs.getInt(1), rs.getString(2)));
  }

  private static Map<String, Object> deliveryLease(JdbcTemplate template, UUID delivery) {
    return template.queryForMap(
        "SELECT status, lease_owner, lease_token, lease_expires_at FROM deliveries WHERE id = ?",
        delivery);
  }

  /** One synthetic row in each table the harness can reach; no real payloads or secrets. */
  private void seedEveryReachableTable(
      String schemaName, UUID projectId, UUID endpointId, UUID eventId) {
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'drill',?,?)",
        UUID.randomUUID(),
        projectId,
        "dr" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
        "b".repeat(64));
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,?,?,?,'v1',true)
        """,
        endpointId,
        projectId,
        "https://8.8.8.8/drill-" + endpointId,
        "drill-ciphertext",
        NONCE);
    jdbc.update(
        "INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id) VALUES (?,?)",
        projectId,
        endpointId);
    jdbc.update(
        "INSERT INTO endpoint_subscriptions(id,endpoint_id,event_type) VALUES (?,?,'drill.created')",
        UUID.randomUUID(),
        endpointId);
    jdbc.update(
        """
        INSERT INTO endpoint_audit_events(id,project_id,endpoint_id,action)
        VALUES (?,?,?,'SECRET_ROTATED')
        """,
        UUID.randomUUID(),
        projectId,
        endpointId);
    jdbc.update(
        """
        INSERT INTO project_request_limits(project_id,window_end,requests)
        VALUES (?, now() + interval '1 minute', 3)
        """,
        projectId);
    jdbc.update(
        """
        INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status)
        VALUES (?,?,?,'EVENT_INGESTED','{"synthetic":true}'::jsonb,'PUBLISHED')
        """,
        UUID.randomUUID(),
        projectId,
        eventId);
    jdbc.update(
        """
        INSERT INTO event_fanouts(project_id,event_id,snapshot_at,recipient_count,body_version,body)
        VALUES (?,?,now(),1,'v1',?)
        """,
        projectId,
        eventId,
        "{\"synthetic\":true}".getBytes());
    insertDelivery(UUID.randomUUID(), eventId, "DELIVERED", null, null, null, endpointId);
  }

  private void insertDelivery(
      UUID id,
      UUID eventId,
      String status,
      String leaseOwner,
      UUID leaseToken,
      Timestamp leaseExpires) {
    UUID otherEndpoint = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version,enabled)
        VALUES (?,?,?,?,?,'v1',true)
        """,
        otherEndpoint,
        project,
        "https://8.8.8.8/drill-" + otherEndpoint,
        "drill-ciphertext",
        NONCE);
    jdbc.update(
        "INSERT INTO endpoint_dispatch_controls(project_id,endpoint_id) VALUES (?,?)",
        project,
        otherEndpoint);
    insertDelivery(id, eventId, status, leaseOwner, leaseToken, leaseExpires, otherEndpoint);
  }

  /** A delivery with cycle 0 and one attempt, as the fan-out and the attempt path leave it. */
  private void insertDelivery(
      UUID id,
      UUID eventId,
      String status,
      String leaseOwner,
      UUID leaseToken,
      Timestamp leaseExpires,
      UUID endpointId) {
    boolean terminal = status.equals("DELIVERED");
    Instant started = Instant.now().minusSeconds(300);
    Timestamp deadline = Timestamp.from(Instant.now().plusSeconds(7200));
    tx.executeWithoutResult(transaction -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,
            policy_version,max_attempts,terminal_at,lease_owner,lease_token,lease_expires_at)
          VALUES (?,?,?,?,'https://8.8.8.8/drill',?,1,0,1,?,?,'v2',8,?,?,?,?)
          """,
          id,
          project,
          eventId,
          endpointId,
          status,
          Timestamp.from(started),
          deadline,
          terminal ? Timestamp.from(started.plusSeconds(3)) : null,
          leaseOwner,
          leaseToken,
          leaseExpires);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at)
          VALUES (?,?,0,?,?,'v2',8,?,?)
          """,
          project,
          id,
          Timestamp.from(started),
          deadline,
          terminal ? status : null,
          terminal ? Timestamp.from(started.plusSeconds(3)) : null);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,delivery_id,project_id,cycle_number,attempt_number,
            lease_token,started_at,completed_at,outcome,http_status,duration_ms,attempted_at)
          VALUES (?,?,?,0,1,?,?,?,'RETRYABLE_FAILURE',503,5,?)
          """,
          UUID.randomUUID(),
          id,
          project,
          UUID.randomUUID(),
          Timestamp.from(started),
          Timestamp.from(started.plusMillis(5)),
          Timestamp.from(started));
    });
  }
}
