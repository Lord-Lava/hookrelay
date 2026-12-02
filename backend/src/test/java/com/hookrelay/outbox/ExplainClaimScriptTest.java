package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The manual claim-plan procedure ({@code scripts/bench/sql/explain_claim.sql}, remediation step
 * R5.4) must explain exactly the statement {@link OutboxStore#claimBatch} issues; otherwise the
 * documented procedure would measure a statement the application no longer runs. Pure text check,
 * no database.
 */
class ExplainClaimScriptTest {

  private static final Path SCRIPT =
      Path.of(System.getProperty("user.dir"))
          .resolve("../scripts/bench/sql/explain_claim.sql")
          .normalize();

  private static final Pattern PREPARED =
      Pattern.compile("PREPARE (\\w+) AS\\s*(.*?);", Pattern.DOTALL);

  // ==================== DRIFT TESTS ====================

  @Test
  void givenExplainClaimScript_whenComparedWithOutboxStore_thenEveryPreparedStatementMatches()
      throws IOException {
    // Given: the store's statement with its JDBC placeholders numbered as PostgreSQL does
    String expected = normalise(numberPlaceholders(OutboxStore.claimStatement()));
    String script = Files.readString(SCRIPT, StandardCharsets.UTF_8);

    // When
    List<String> prepared = new ArrayList<>();
    Matcher matcher = PREPARED.matcher(script);
    while (matcher.find()) {
      prepared.add(normalise(matcher.group(2)));
    }

    // Then: one custom-plan and one generic-plan explain, both of the store's statement
    assertThat(prepared).hasSize(2).allSatisfy(text -> assertThat(text).isEqualTo(expected));
  }

  private static String numberPlaceholders(String sql) {
    StringBuilder numbered = new StringBuilder();
    int parameter = 0;
    for (char character : sql.toCharArray()) {
      if (character == '?') {
        numbered.append('$').append(++parameter);
      } else {
        numbered.append(character);
      }
    }
    assertThat(parameter).isEqualTo(3);
    return numbered.toString();
  }

  private static String normalise(String sql) {
    return sql.strip().replaceAll("\\s+", " ");
  }
}
