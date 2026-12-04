package com.hookrelay.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.containers.SharedContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Proves, on every build, that each SQL statement in {@code docs/runbooks/*.md} is valid against
 * the latest Flyway schema (remediation step R8.6). PostgreSQL plans a statement under {@code
 * EXPLAIN} without running it, also for {@code UPDATE}, so an unknown table or column fails here
 * and a mutating runbook statement never changes the (empty) test schema. A schema change that
 * invalidates a runbook query therefore fails the pull request that makes it; the runbook is fixed
 * in the same change, never excluded.
 */
class RunbookQueriesIntegrationTest {

  private static final Path RUNBOOKS = Path.of("../docs/runbooks");
  private static final Pattern SQL_BLOCK = Pattern.compile("```sql\\n(.*?)```", Pattern.DOTALL);
  private static final Pattern PAYLOAD_COLUMN =
      Pattern.compile("\\b(payload|body|request_body|response_body)\\b", Pattern.CASE_INSENSITIVE);
  private static final PostgreSQLContainer postgres = SharedContainers.postgres();

  private static String schema;
  private static JdbcTemplate jdbc;

  @BeforeAll
  static void migrateLatestSchema() {
    schema = "runbooks_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl()
                + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema="
                + schema,
            postgres.getUsername(),
            postgres.getPassword());
    jdbc = new JdbcTemplate(source);
    // The schema name is generated here, never derived from external input.
    jdbc.execute("CREATE SCHEMA " + schema);
    Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
  }

  @AfterAll
  static void dropSchema() {
    jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
  }

  // ==================== VALID STATEMENTS ====================

  @TestFactory
  Stream<DynamicTest>
      givenRunbookSqlBlocks_whenExplainedAgainstMigratedSchema_thenEveryStatementIsValid() {
    // Given
    List<RunbookStatement> statements = runbookStatements();

    // When & Then
    assertThat(statements).as("runbook SQL statements found").hasSizeGreaterThanOrEqualTo(25);
    return statements.stream()
        .map(
            statement -> DynamicTest.dynamicTest(statement.name(), () -> explain(statement.sql())));
  }

  // ==================== DRIFT DETECTION ====================

  @Test
  void givenRunbookSqlBlockWithUnknownColumn_whenExplained_thenFails() {
    // Given
    String driftedStatement = "SELECT no_such_column FROM outbox_messages WHERE status = 'PENDING'";

    // When & Then
    assertThatThrownBy(() -> explain(driftedStatement)).isInstanceOf(BadSqlGrammarException.class);
  }

  @Test
  void givenRunbookSqlBlockWithUnknownTable_whenExplained_thenFails() {
    // Given
    String driftedStatement = "UPDATE deliveries_renamed SET status = 'PENDING'";

    // When & Then
    assertThatThrownBy(() -> explain(driftedStatement)).isInstanceOf(BadSqlGrammarException.class);
  }

  // ==================== EVIDENCE HYGIENE ====================

  @Test
  void givenRunbookSqlBlocks_whenScanned_thenNoneSelectsPayloadColumns() {
    // Given
    List<RunbookStatement> statements = runbookStatements();

    // When
    List<String> offenders =
        statements.stream()
            .filter(statement -> PAYLOAD_COLUMN.matcher(withoutComments(statement.sql())).find())
            .map(RunbookStatement::name)
            .toList();

    // Then
    assertThat(offenders).as("statements that reference a payload or body column").isEmpty();
  }

  @Test
  void givenStatementWithPayloadColumn_whenScanned_thenDetected() {
    // Given
    String statement =
        "SELECT payload FROM events WHERE id = '00000000-0000-0000-0000-000000000000'";

    // When & Then
    assertThat(PAYLOAD_COLUMN.matcher(withoutComments(statement)).find()).isTrue();
  }

  // ==================== HELPERS ====================

  private static void explain(String statement) {
    String trimmed = withoutComments(statement).stripLeading().toUpperCase();
    jdbc.execute(trimmed.startsWith("EXPLAIN") ? statement : "EXPLAIN " + statement);
  }

  private static String withoutComments(String sql) {
    return sql.lines()
        .filter(line -> !line.strip().startsWith("--"))
        .reduce("", (a, b) -> a + b + "\n");
  }

  private static List<RunbookStatement> runbookStatements() {
    List<RunbookStatement> statements = new ArrayList<>();
    try (Stream<Path> files = Files.list(RUNBOOKS)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
        String runbook = file.getFileName().toString().replaceFirst("\\.md$", "");
        Matcher block = SQL_BLOCK.matcher(Files.readString(file));
        int index = 0;
        while (block.find()) {
          for (String statement : block.group(1).split(";\\s*(\\n|$)")) {
            if (!withoutComments(statement).isBlank()) {
              statements.add(new RunbookStatement(runbook + "#" + (++index), statement.strip()));
            }
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read " + RUNBOOKS.toAbsolutePath(), e);
    }
    return statements;
  }

  private record RunbookStatement(String name, String sql) {}
}
