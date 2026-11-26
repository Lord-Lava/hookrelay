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
import org.springframework.jdbc.datasource.DriverManagerDataSource;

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
        .isEqualTo(13);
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
