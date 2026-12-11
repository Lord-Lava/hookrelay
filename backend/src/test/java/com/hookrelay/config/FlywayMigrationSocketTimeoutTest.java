package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executor;
import javax.sql.DataSource;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link FlywayMigrationSocketTimeout} (defect R9.1-D1). */
@ExtendWith(MockitoExtension.class)
class FlywayMigrationSocketTimeoutTest {

  @Mock private DataSource pool;
  @Mock private Connection connection;

  // ==================== CUSTOMIZATION TESTS ====================

  @ParameterizedTest
  @CsvSource({"0, 0", "600, 600000", "2147483, 2147483000"})
  void givenMigrationBound_whenFlywayGetsConnection_thenConnectionCarriesThatNetworkTimeout(
      int seconds, int expectedMillis) throws SQLException {
    // Given
    when(pool.getConnection()).thenReturn(connection);
    FluentConfiguration configuration = new FluentConfiguration().dataSource(pool);

    // When
    new FlywayMigrationSocketTimeout(seconds).customize(configuration);
    Connection migrationConnection = configuration.getDataSource().getConnection();

    // Then
    assertThat(migrationConnection).isSameAs(connection);
    verify(connection).setNetworkTimeout(any(Executor.class), eq(expectedMillis));
  }

  @Test
  void givenCredentials_whenFlywayGetsConnection_thenDelegatesAndSetsNetworkTimeout()
      throws SQLException {
    // Given
    when(pool.getConnection("migrator", "synthetic")).thenReturn(connection);
    FluentConfiguration configuration = new FluentConfiguration().dataSource(pool);

    // When
    new FlywayMigrationSocketTimeout(30).customize(configuration);
    Connection migrationConnection =
        configuration.getDataSource().getConnection("migrator", "synthetic");

    // Then
    assertThat(migrationConnection).isSameAs(connection);
    verify(connection).setNetworkTimeout(any(Executor.class), eq(30_000));
  }

  // ==================== ERROR HANDLING TESTS ====================

  @Test
  void givenDriverRejectsNetworkTimeout_whenFlywayGetsConnection_thenClosesConnectionAndThrows()
      throws SQLException {
    // Given
    when(pool.getConnection()).thenReturn(connection);
    SQLException rejected = new SQLException("network timeout not supported");
    doThrow(rejected).when(connection).setNetworkTimeout(any(Executor.class), anyInt());
    FluentConfiguration configuration = new FluentConfiguration().dataSource(pool);
    new FlywayMigrationSocketTimeout(0).customize(configuration);
    DataSource migrationDataSource = configuration.getDataSource();

    // When & Then
    assertThatThrownBy(migrationDataSource::getConnection).isSameAs(rejected);
    verify(connection).close();
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, Integer.MIN_VALUE, FlywayMigrationSocketTimeout.MAX_SECONDS + 1})
  void givenOutOfRangeBound_whenConstructed_thenThrowsNamingTheKey(int seconds) {
    // When & Then
    assertThatThrownBy(() -> new FlywayMigrationSocketTimeout(seconds))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("hookrelay.database.migration-socket-timeout-seconds")
        .hasMessageContaining("DB_MIGRATION_SOCKET_TIMEOUT_SECONDS")
        .message()
        .doesNotContain(Integer.toString(seconds));
  }
}
