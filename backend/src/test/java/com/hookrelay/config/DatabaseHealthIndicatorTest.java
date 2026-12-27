package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

/**
 * {@link DatabaseHealthIndicator} against addresses where no PostgreSQL answers. The {@code UP}
 * answers are in {@code HealthGroupsIntegrationTest} (also with an exhausted pool) and {@link
 * DatabaseHealthIndicatorIntegrationTest} (no free connection slot).
 */
class DatabaseHealthIndicatorTest {

  /** The bound is far below the pool's 60 s {@code socketTimeout}, which would otherwise apply. */
  @Test
  @Timeout(20)
  void givenServerThatNeverAnswers_whenProbed_thenDownWithinTheLoginTimeout() throws Exception {
    // Given: the kernel accepts the connection into the backlog, and nobody ever reads it
    try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      // When
      Health health = probe(silent.getLocalPort());

      // Then
      assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    }
  }

  @Test
  void givenNoServer_whenProbed_thenDown() throws Exception {
    // Given
    int closedPort = closedLoopbackPort();

    // When
    Health health = probe(closedPort);

    // Then
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
  }

  private static Health probe(int port) throws SQLException {
    // A pool that is configured but never started: the indicator must not borrow from it
    try (HikariDataSource pool = new HikariDataSource()) {
      pool.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + port + "/absent");
      pool.setUsername("synthetic-user");
      pool.setPassword("synthetic-password");
      pool.addDataSourceProperty(DatabaseSocketTimeout.PROPERTY, "60");
      Health health = new DatabaseHealthIndicator(pool).health();
      assertThat(pool.getHikariPoolMXBean()).as("the pool was not started").isNull();
      return health;
    }
  }

  private static int closedLoopbackPort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }
}
