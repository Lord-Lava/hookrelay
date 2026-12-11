package com.hookrelay.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.stereotype.Component;

/**
 * Gives Flyway's migration connections their own socket read timeout, {@code
 * hookrelay.database.migration-socket-timeout-seconds} (defect R9.1-D1, step R3.4 follow-up).
 *
 * <p>Flyway migrates through the application's Hikari pool, whose pgjdbc {@code socketTimeout}
 * bounds the runtime's statements (default 60 seconds). A migration is not bounded by it: its index
 * builds and backfills grow with the data, and a migration cut off by the runtime bound would fail
 * every start. Each connection Flyway obtains therefore gets the migration bound through {@link
 * Connection#setNetworkTimeout}, which pgjdbc applies as the socket's read timeout; Hikari restores
 * the pool's value when Flyway returns the connection. 0 means no client-side bound.
 */
@Component
public class FlywayMigrationSocketTimeout implements FlywayConfigurationCustomizer {

  /** Largest bound {@link Connection#setNetworkTimeout} can take, in whole seconds. */
  static final int MAX_SECONDS = DatabaseSocketTimeout.MAX_SECONDS;

  /** pgjdbc and HikariCP set the socket timeout on the calling thread; the executor is unused. */
  private static final Executor CALLING_THREAD = Runnable::run;

  private final int timeoutMillis;

  /**
   * @param timeoutSeconds the migration bound, 0 to {@value #MAX_SECONDS}; 0 is no bound
   * @throws IllegalStateException when the bound is out of range
   */
  public FlywayMigrationSocketTimeout(
      @Value("${hookrelay.database.migration-socket-timeout-seconds}") int timeoutSeconds) {
    if (timeoutSeconds < 0 || timeoutSeconds > MAX_SECONDS) {
      throw new IllegalStateException(
          "hookrelay.database.migration-socket-timeout-seconds"
              + " (DB_MIGRATION_SOCKET_TIMEOUT_SECONDS) is %d but must be 0 to %d"
                  .formatted(timeoutSeconds, MAX_SECONDS));
    }
    timeoutMillis = Math.toIntExact(TimeUnit.SECONDS.toMillis(timeoutSeconds));
  }

  @Override
  public void customize(FluentConfiguration configuration) {
    configuration.dataSource(new MigrationDataSource(configuration.getDataSource(), timeoutMillis));
  }

  /** Sets the migration bound on every connection it hands out. */
  static final class MigrationDataSource extends DelegatingDataSource {

    private final int timeoutMillis;

    MigrationDataSource(DataSource target, int timeoutMillis) {
      super(target);
      this.timeoutMillis = timeoutMillis;
    }

    @Override
    public Connection getConnection() throws SQLException {
      return withMigrationTimeout(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
      return withMigrationTimeout(super.getConnection(username, password));
    }

    private Connection withMigrationTimeout(Connection connection) throws SQLException {
      try {
        connection.setNetworkTimeout(CALLING_THREAD, timeoutMillis);
        return connection;
      } catch (SQLException failure) {
        try {
          connection.close();
        } catch (SQLException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
    }
  }
}
