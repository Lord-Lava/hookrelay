package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * {@link DatabaseHealthIndicator} when PostgreSQL answers but refuses the probe's session, while
 * the pool's own session keeps working. A role of this test, with a connection limit, stands for
 * the application's: PostgreSQL reports a role's limit and {@code max_connections} with the same
 * SQLSTATE.
 */
class DatabaseHealthIndicatorIntegrationTest {

  private IsolatedDatabase database;
  private JdbcTemplate admin;
  private String role;
  private String password;

  @BeforeEach
  void createRole() {
    database = SharedContainers.newDatabase("health");
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    role = "health_" + UUID.randomUUID().toString().substring(0, 8);
    password = UUID.randomUUID().toString();
    admin.execute("CREATE ROLE " + role + " LOGIN CONNECTION LIMIT 1 PASSWORD '" + password + "'");
  }

  @AfterEach
  void dropRole() {
    admin.execute("DROP ROLE " + role);
    SharedContainers.dropDatabase(database);
  }

  @Test
  void givenNoFreeConnectionSlot_whenProbed_thenUpBecausePostgresAnswered() throws Exception {
    // Given: the pool holds the role's only connection
    try (HikariDataSource pool = pool();
        Connection pooled = pool.getConnection()) {
      SQLException refusal =
          catchThrowableOfType(
              SQLException.class,
              () -> DriverManager.getConnection(database.jdbcUrl(), role, password).close());
      assertThat(refusal.getSQLState()).as("the driver's own SQLSTATE").isEqualTo("53300");

      // When
      Health health = new DatabaseHealthIndicator(pool).health();

      // Then: ready, and the detail names neither the role nor the server
      assertThat(health.getStatus()).isEqualTo(Status.UP);
      assertThat(health.getDetails().toString())
          .contains("no free connection slot")
          .doesNotContain(role, SharedContainers.postgres().getHost(), database.name());
      assertThat(pooled.isValid(1)).isTrue();
    }
  }

  @Test
  void givenPasswordChangedWhilePoolIsConnected_whenProbed_thenDown() throws Exception {
    // Given: a pooled session outlives the password it was opened with
    admin.execute("ALTER ROLE " + role + " CONNECTION LIMIT 5");
    try (HikariDataSource pool = pool();
        Connection pooled = pool.getConnection()) {
      admin.execute("ALTER ROLE " + role + " PASSWORD '" + UUID.randomUUID() + "'");

      // When
      Health health = new DatabaseHealthIndicator(pool).health();

      // Then: the instance could not replace a lost connection
      assertThat(health.getStatus()).isEqualTo(Status.DOWN);
      assertThat(pooled.isValid(1)).isTrue();
    }
  }

  private HikariDataSource pool() {
    HikariDataSource pool = new HikariDataSource();
    pool.setJdbcUrl(database.jdbcUrl());
    pool.setUsername(role);
    pool.setPassword(password);
    pool.setMaximumPoolSize(1);
    return pool;
  }
}
