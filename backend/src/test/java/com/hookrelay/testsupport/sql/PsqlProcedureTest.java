package com.hookrelay.testsupport.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the parsing half of {@link PsqlProcedure}: the {@code sql} blocks of one Markdown
 * section, and their statements without comments, each ending with {@code ;} or {@code \gset}.
 * Running statements is proven against PostgreSQL by the tests that run the documented procedures.
 */
class PsqlProcedureTest {

  @TempDir private Path directory;

  // ==================== BLOCK TESTS ====================

  @Test
  void givenMarkdownSections_whenSqlBlocksRead_thenOnlyThatSectionsSqlBlocksInOrder()
      throws IOException {
    // Given
    Path markdown = directory.resolve("procedures.md");
    Files.writeString(
        markdown,
        """
        # Procedures

        ## First

        ```text
        \\set id '1'
        ```

        ```sql
        SELECT 1;
        ```

        Then:

        ```sql
        SELECT 2;
        ```

        ## Second

        ```sql
        SELECT 3;
        ```
        """);

    // When
    List<String> blocks = PsqlProcedure.sqlBlocks(markdown, "First");

    // Then
    assertThat(blocks).containsExactly("SELECT 1;\n", "SELECT 2;\n");
  }

  @Test
  void givenUnknownHeading_whenSqlBlocksRead_thenIllegalArgument() throws IOException {
    // Given
    Path markdown = directory.resolve("procedures.md");
    Files.writeString(markdown, "# Procedures\n\n## First\n");

    // When / Then
    assertThatThrownBy(() -> PsqlProcedure.sqlBlocks(markdown, "Fir"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ==================== STATEMENT TESTS ====================

  @Test
  void givenBlockWithCommentsAndGset_whenSplit_thenStatementsWithoutComments() {
    // Given
    String block =
        """
        BEGIN;
        -- (a) a comment line, with a quote ' that does not open a string
        SELECT id AS user_id -- a trailing comment
        FROM users
        WHERE note = 'not -- a comment' \\gset
        UPDATE users SET status = 'ACTIVE';
        COMMIT;
        """;

    // When
    List<String> statements = PsqlProcedure.statements(block);

    // Then
    assertThat(statements)
        .containsExactly(
            "BEGIN;",
            "SELECT id AS user_id\nFROM users\nWHERE note = 'not -- a comment' \\gset",
            "UPDATE users SET status = 'ACTIVE';",
            "COMMIT;");
  }

  @Test
  void givenUnterminatedStatement_whenSplit_thenIllegalArgument() {
    // When / Then
    assertThatThrownBy(() -> PsqlProcedure.statements("SELECT 1\n"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
