package com.hookrelay.bench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Runs the SQL files of {@code scripts/bench/sql} from the benchmarks, so the manual procedure
 * ({@code psql -v name=value -f ...}) and the automated benchmarks execute the same statements.
 *
 * <p>Each psql variable reference becomes a JDBC bind parameter: {@code :name} binds a number and
 * {@code :'name'} binds a string (the file casts it, for example {@code (:'project_id')::uuid}).
 * Nothing is interpolated into the SQL text. Supported file layout: whole-line {@code --} comments
 * and statements that end with a semicolon at the end of a line; no psql meta-commands.
 */
final class BenchSql {

  /** A psql variable reference, not a {@code ::type} cast: {@code :rows} or {@code :'name'}. */
  private static final Pattern VARIABLE =
      Pattern.compile("(?<![:\\w]):(?:'([a-z_][a-z0-9_]*)'|([a-z_][a-z0-9_]*))");

  private BenchSql() {}

  /** The {@code scripts/bench/sql} directory of the repository (tests run in {@code backend/}). */
  static Path directory() {
    return Path.of(System.getProperty("user.dir")).resolve("../scripts/bench/sql").normalize();
  }

  /** The text of one file of {@link #directory()}. */
  static String read(String file) {
    try {
      return Files.readString(directory().resolve(file), StandardCharsets.UTF_8);
    } catch (IOException unreadable) {
      throw new UncheckedIOException("Cannot read benchmark SQL " + file, unreadable);
    }
  }

  /**
   * Runs every statement of {@code file} with {@code variables} bound in place of the psql
   * variables it references.
   *
   * @param variables {@link Number} values for {@code :name}, {@link String} or {@link UUID} values
   *     for {@code :'name'}
   * @throws IllegalArgumentException when a referenced variable has no value of the right kind
   */
  static void run(JdbcTemplate jdbc, String file, Map<String, Object> variables) {
    for (String statement : statements(read(file))) {
      List<Object> arguments = new ArrayList<>();
      String sql = bind(statement, variables, arguments);
      jdbc.update(sql, arguments.toArray());
    }
  }

  /** The statements of a file: comment lines dropped, split at line-ending semicolons. */
  static List<String> statements(String text) {
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String line : text.split("\n", -1)) {
      String trimmed = line.strip();
      if (trimmed.startsWith("--") || (trimmed.isEmpty() && current.isEmpty())) {
        continue;
      }
      if (trimmed.endsWith(";")) {
        current.append(line, 0, line.lastIndexOf(';'));
        statements.add(current.toString().strip());
        current.setLength(0);
      } else {
        current.append(line).append('\n');
      }
    }
    if (!current.toString().isBlank()) {
      throw new IllegalArgumentException("Statement without a terminating semicolon: " + current);
    }
    return List.copyOf(statements);
  }

  /** Replaces each variable reference with {@code ?} and appends its value to {@code arguments}. */
  static String bind(String statement, Map<String, Object> variables, List<Object> arguments) {
    Matcher matcher = VARIABLE.matcher(statement);
    StringBuilder sql = new StringBuilder();
    while (matcher.find()) {
      boolean quoted = matcher.group(1) != null;
      String name = quoted ? matcher.group(1) : matcher.group(2);
      Object value = variables.get(name);
      if (quoted
          ? !(value instanceof String || value instanceof UUID)
          : !(value instanceof Number)) {
        throw new IllegalArgumentException(
            "Variable " + name + " needs a " + (quoted ? "string or UUID" : "number") + " value");
      }
      arguments.add(quoted ? value.toString() : value);
      matcher.appendReplacement(sql, "?");
    }
    matcher.appendTail(sql);
    return sql.toString();
  }
}
