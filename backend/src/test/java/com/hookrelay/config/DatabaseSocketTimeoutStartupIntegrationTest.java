package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A refused pgjdbc {@code socketTimeout} stops startup before the pool connects and before Flyway
 * migrates (defect R9.1-D1, {@link DatabaseSocketTimeoutValidator}).
 *
 * <p>This class starts the application itself instead of extending {@code
 * AbstractHookRelayIntegrationTest}: the context under test must fail to start, which a cached
 * Spring test context cannot express. It still uses the shared PostgreSQL server with a database of
 * its own, which it drops afterwards. The database is inspected from the server's administrative
 * database: no {@code flyway_schema_history} table means Flyway never ran, and a session count of 0
 * means nothing ever connected to it.
 */
class DatabaseSocketTimeoutStartupIntegrationTest {

  private IsolatedDatabase database;

  @BeforeEach
  void createDatabase() {
    database = SharedContainers.newDatabase("badtimeout");
  }

  @AfterEach
  void dropDatabase() {
    SharedContainers.dropDatabase(database);
  }

  // ==================== STARTUP VALIDATION TESTS ====================

  @Test
  void givenNegativeSocketTimeout_whenApplicationStarts_thenFailsBeforeConnectingOrMigrating()
      throws SQLException {
    // Given: a value pgjdbc would silently ignore, leaving every read unbounded
    SpringApplicationBuilder application =
        new SpringApplicationBuilder(HookRelayApplication.class)
            .web(WebApplicationType.NONE)
            .profiles("test");

    // When: command-line arguments, which win over application.yml
    Throwable failure =
        catchThrowable(() -> {
          try (ConfigurableApplicationContext _ =
              application.run(
                  "--spring.datasource.url=" + database.jdbcUrl(),
                  "--spring.datasource.username=" + database.username(),
                  "--spring.datasource.password=" + database.password(),
                  "--DB_SOCKET_TIMEOUT_SECONDS=-1")) {
            // The context must not start; closing it ends the test if it did.
          }
        });

    // Then: the validator stopped startup, before any connection or migration
    assertThat(failure).as("application start-up").isNotNull();
    assertThat(messages(failure))
        .anySatisfy(message -> assertThat(message).contains(DatabaseSocketTimeout.KEY));
    assertThat(sessionsOpened()).isZero();
    assertThat(flywayHistoryExists()).isFalse();
  }

  private boolean flywayHistoryExists() throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                database.jdbcUrl(), database.username(), database.password());
        PreparedStatement query =
            connection.prepareStatement(
                "SELECT to_regclass('public.flyway_schema_history') IS NOT NULL");
        ResultSet result = query.executeQuery()) {
      result.next();
      return result.getBoolean(1);
    }
  }

  /**
   * Sessions ever established to the test database ({@code pg_stat_database.sessions}), read from
   * the server's administrative database so that the probe itself does not count; call it before
   * any other connection to the test database.
   */
  private long sessionsOpened() throws SQLException {
    PostgreSQLContainer server = SharedContainers.postgres();
    try (Connection connection =
            DriverManager.getConnection(
                server.getJdbcUrl(), server.getUsername(), server.getPassword());
        PreparedStatement query =
            connection.prepareStatement(
                "SELECT coalesce(sum(sessions), 0) FROM pg_stat_database WHERE datname = ?")) {
      query.setString(1, database.name());
      try (ResultSet result = query.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  /** The messages of the cause chain; the validator's names keys only, never values. */
  private static List<String> messages(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable cause = failure;
        cause != null && messages.size() < 32;
        cause = cause.getCause()) {
      messages.add(String.valueOf(cause.getMessage()));
    }
    return messages;
  }
}
