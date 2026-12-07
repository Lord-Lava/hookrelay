package com.hookrelay.testsupport.sql;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the operator SQL of a Markdown procedure ({@code docs/identity-operations.md}) as {@code
 * psql} would, so a test proves the documented statements, not a copy of them (step A.7 of {@code
 * docs/AUTH_PLAN.md}). Only the subset those procedures use is supported:
 *
 * <ul>
 *   <li>{@code ```sql} blocks of one {@code ## } section, statements ending with {@code ;} or with
 *       {@code \gset}, {@code --} comments outside quotes;
 *   <li>{@code :'name'} variables, sent as text parameters (the procedures cast them, for example
 *       {@code CAST(:'user_id' AS uuid)}); an unset variable fails, as in {@code psql};
 *   <li>{@code \gset}: exactly one row, whose columns become variables (a NULL unsets one);
 *       otherwise the statement fails, as {@code psql} refuses it;
 *   <li>{@code BEGIN}, {@code COMMIT} and {@code ROLLBACK} on the given connection.
 * </ul>
 */
public final class PsqlProcedure {

  private static final Pattern SQL_BLOCK = Pattern.compile("```sql\\n(.*?)```", Pattern.DOTALL);
  private static final Pattern VARIABLE = Pattern.compile(":'([a-z_]+)'");
  private static final String GSET = "\\gset";

  private PsqlProcedure() {}

  /** The {@code ```sql} blocks of the section headed exactly {@code ## heading}, in order. */
  public static List<String> sqlBlocks(Path markdown, String heading) {
    String text;
    try {
      text = Files.readString(markdown);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    int start = text.indexOf("\n## " + heading + "\n");
    if (start < 0) {
      throw new IllegalArgumentException("No section " + heading + " in " + markdown);
    }
    int end = text.indexOf("\n## ", start + 1);
    String section = text.substring(start, end < 0 ? text.length() : end);
    List<String> blocks = new ArrayList<>();
    Matcher matcher = SQL_BLOCK.matcher(section);
    while (matcher.find()) {
      blocks.add(matcher.group(1));
    }
    return blocks;
  }

  /**
   * Runs {@code block} on {@code connection} with the {@code psql} variables {@code variables},
   * which {@code \gset} extends.
   *
   * @return one result per statement, in order
   */
  public static List<Result> run(Connection connection, String block, Map<String, String> variables)
      throws SQLException {
    List<Result> results = new ArrayList<>();
    for (String statement : statements(block)) {
      results.add(execute(connection, statement, variables));
    }
    return results;
  }

  private static Result execute(
      Connection connection, String statement, Map<String, String> variables) throws SQLException {
    boolean gset = statement.endsWith(GSET);
    String sql =
        gset ? statement.substring(0, statement.length() - GSET.length()).strip() : statement;
    switch (sql.toUpperCase(Locale.ROOT)) {
      case "BEGIN;" -> {
        connection.setAutoCommit(false);
        return new Result(sql, List.of(), 0);
      }
      case "COMMIT;" -> {
        connection.commit();
        connection.setAutoCommit(true);
        return new Result(sql, List.of(), 0);
      }
      case "ROLLBACK;" -> {
        connection.rollback();
        connection.setAutoCommit(true);
        return new Result(sql, List.of(), 0);
      }
      default -> {
        // Fall through to the parameterized statement below.
      }
    }
    List<String> names = new ArrayList<>();
    Matcher matcher = VARIABLE.matcher(sql);
    StringBuilder parameterized = new StringBuilder();
    while (matcher.find()) {
      String name = matcher.group(1);
      if (!variables.containsKey(name)) {
        throw new IllegalStateException("psql variable " + name + " is not set");
      }
      names.add(name);
      matcher.appendReplacement(parameterized, "?");
    }
    matcher.appendTail(parameterized);
    String text = parameterized.toString().replaceAll(";\\s*$", "");
    try (PreparedStatement prepared = connection.prepareStatement(text)) {
      for (int index = 0; index < names.size(); index++) {
        prepared.setString(index + 1, variables.get(names.get(index)));
      }
      if (!prepared.execute()) {
        return new Result(sql, List.of(), prepared.getUpdateCount());
      }
      List<Map<String, String>> rows = rows(prepared.getResultSet());
      if (gset) {
        if (rows.size() != 1) {
          throw new IllegalStateException("\\gset needs exactly one row, got " + rows.size());
        }
        rows.getFirst()
            .forEach((column, value) -> {
              if (value == null) {
                variables.remove(column);
              } else {
                variables.put(column, value);
              }
            });
      }
      return new Result(sql, rows, -1);
    }
  }

  private static List<Map<String, String>> rows(ResultSet resultSet) throws SQLException {
    List<Map<String, String>> rows = new ArrayList<>();
    ResultSetMetaData metadata = resultSet.getMetaData();
    while (resultSet.next()) {
      Map<String, String> row = new LinkedHashMap<>();
      for (int column = 1; column <= metadata.getColumnCount(); column++) {
        row.put(metadata.getColumnLabel(column), resultSet.getString(column));
      }
      rows.add(row);
    }
    return rows;
  }

  /** The block's statements without comments, each ending with {@code ;} or {@code \gset}. */
  static List<String> statements(String block) {
    List<String> statements = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String line : block.split("\n", -1)) {
      String code = withoutComment(line).strip();
      if (code.isEmpty()) {
        continue;
      }
      current.append(current.isEmpty() ? "" : "\n").append(code);
      if (code.endsWith(";") || code.endsWith(GSET)) {
        statements.add(current.toString());
        current.setLength(0);
      }
    }
    if (!current.isEmpty()) {
      throw new IllegalArgumentException("Unterminated statement: " + current);
    }
    return statements;
  }

  private static String withoutComment(String line) {
    boolean quoted = false;
    for (int index = 0; index < line.length(); index++) {
      char character = line.charAt(index);
      if (character == '\'') {
        quoted = !quoted;
      } else if (!quoted && line.startsWith("--", index)) {
        return line.substring(0, index);
      }
    }
    return line;
  }

  /**
   * A statement's outcome.
   *
   * @param statement the statement as documented
   * @param rows its rows, column label to text value; empty without a result set
   * @param updateCount the update count, or -1 for a query
   */
  public record Result(String statement, List<Map<String, String>> rows, int updateCount) {}
}
