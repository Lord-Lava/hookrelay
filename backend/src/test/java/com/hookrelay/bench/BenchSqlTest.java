package com.hookrelay.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure unit tests for {@link BenchSql}: psql variables of the shared benchmark SQL become JDBC bind
 * parameters, casts and comments survive, and a missing value is refused (remediation step R5.4).
 */
class BenchSqlTest {

  private static final UUID PROJECT = UUID.fromString("8b0c7a5e-5d6f-4c41-9a43-3f6f2f7f0b01");

  // ==================== STATEMENT TESTS ====================

  @Test
  void givenSeedScript_whenSplit_thenThreeStatementsWithoutComments() {
    // Given
    String script = BenchSql.read("seed_outbox.sql");

    // When
    List<String> statements = BenchSql.statements(script);

    // Then
    assertThat(statements).hasSize(3).noneMatch(statement -> statement.contains("--"));
    assertThat(statements.get(2)).startsWith("INSERT INTO outbox_messages");
  }

  @Test
  void givenSeedStatement_whenBound_thenVariablesBecomeParametersInOrderAndCastsSurvive() {
    // Given
    String outboxInsert = BenchSql.statements(BenchSql.read("seed_outbox.sql")).get(2);
    List<Object> arguments = new ArrayList<>();

    // When
    String sql =
        BenchSql.bind(
            outboxInsert,
            Map.of("project_id", PROJECT, "rows", 300_000, "payload_bytes", 1024),
            arguments);

    // Then: no psql syntax remains, the ::uuid and ::integer casts are untouched
    assertThat(sql).doesNotContain(":'").doesNotContainPattern("(?<![:\\w]):[a-z]");
    assertThat(sql).contains("(?)::uuid", "(?)::integer", "::text");
    assertThat(arguments).containsExactly(1024, PROJECT.toString(), 300_000, 300_000);
  }

  @ParameterizedTest(name = "rows = {0}")
  @ValueSource(strings = {"missing", "text"})
  void givenNumberVariableWithoutNumber_whenBound_thenRejected(String kind) {
    // Given
    Map<String, Object> variables = kind.equals("missing") ? Map.of() : Map.of("rows", "10");

    // When & Then
    assertThatThrownBy(() -> BenchSql.bind("SELECT (:rows)::integer", variables, new ArrayList<>()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("rows");
  }

  @Test
  void givenStatementWithoutSemicolon_whenSplit_thenRejected() {
    // When & Then
    assertThatThrownBy(() -> BenchSql.statements("SELECT 1"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("semicolon");
  }
}
