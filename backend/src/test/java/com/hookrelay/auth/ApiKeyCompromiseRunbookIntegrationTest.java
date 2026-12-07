package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * The break-glass key insert of {@code docs/runbooks/api-key-compromise.md}, run as written against
 * the latest schema on real PostgreSQL: it inserts the replacement key for a project of an active
 * organization and nothing for a deactivated one, whose keys the machine API would otherwise accept
 * (PR #48 review, comment 16).
 */
class ApiKeyCompromiseRunbookIntegrationTest {

  private static final Path RUNBOOK = Path.of("../docs/runbooks/api-key-compromise.md");
  private static final Pattern INSERT =
      Pattern.compile("^ *(INSERT INTO api_keys .*;)$", Pattern.MULTILINE);
  private static final UUID ORGANIZATION = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID PROJECT = UUID.fromString("22222222-2222-4222-8222-222222222222");

  private JdbcTemplate jdbc;

  @BeforeEach
  void migrate() {
    IsolatedDatabase database = SharedContainers.newDatabase("keyrunbook");
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    jdbc = new JdbcTemplate(source);
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'Runbook')", ORGANIZATION);
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, 'Runbook project', 'production')",
        PROJECT,
        ORGANIZATION);
  }

  // ==================== BREAK-GLASS INSERT ====================

  @Test
  void givenActiveOrganization_whenRunbookInsertRuns_thenReplacementKeyInserted() throws Exception {
    // When
    int inserted = jdbc.update(runbookInsert());

    // Then
    assertThat(inserted).isOne();
    assertThat(activeKeys()).isOne();
  }

  @Test
  void givenDeactivatedOrganization_whenRunbookInsertRuns_thenNothingInserted() throws Exception {
    // Given
    jdbc.update("UPDATE organizations SET deactivated_at = now() WHERE id = ?", ORGANIZATION);

    // When
    int inserted = jdbc.update(runbookInsert());

    // Then: INSERT 0 0, so the machine API has no key of the deactivated organization to accept
    assertThat(inserted).isZero();
    assertThat(activeKeys()).isZero();
  }

  private static String runbookInsert() throws IOException {
    Matcher matcher = INSERT.matcher(Files.readString(RUNBOOK));
    assertThat(matcher.find()).as("the runbook's break-glass INSERT").isTrue();
    String statement = matcher.group(1);
    assertThat(matcher.find()).as("exactly one INSERT INTO api_keys in the runbook").isFalse();
    return statement;
  }

  private int activeKeys() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM api_keys WHERE project_id = ? AND revoked_at IS NULL",
        Integer.class,
        PROJECT);
  }
}
