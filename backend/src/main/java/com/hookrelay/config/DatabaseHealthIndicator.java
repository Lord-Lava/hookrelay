package com.hookrelay.config;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.util.Credentials;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import javax.sql.DataSource;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/**
 * The {@code db} component of the readiness group: whether PostgreSQL answers, asked on a session
 * of its own (defect R9.2-GD3-GD1-POOL; ADR-022 amendment of 2026-12-27).
 *
 * <p>Spring Boot's indicator borrows a pooled connection. With every connection in use it waits for
 * {@code connection-timeout} and reports {@code DOWN} although PostgreSQL answers. The edge routes
 * only to a ready instance, so one such probe makes it refuse every request until the next probe
 * succeeds: a shortage that costs a few requests becomes an outage for all tenants. This indicator
 * opens a session with the pool's URL, credentials and driver properties and closes it again. A
 * completed login proves that PostgreSQL answers: the server has started a session and reported it
 * ready for a query. Pool exhaustion has its own signals ({@code hikaricp_connections_pending} and
 * {@code hikaricp_connections_timeout_total}, both alerted on).
 *
 * <ul>
 *   <li>{@code DOWN}: PostgreSQL is stopped, starting, unreachable or silent, or refuses the login
 *       for any reason but the next one. That includes a password that was changed while the pool
 *       is still connected (SQLSTATE {@code 28P01}): the pool works until it has to replace a
 *       connection, and the configured credentials are wrong.
 *   <li>{@code UP}: a session was opened, or PostgreSQL refused it because no connection slot is
 *       free (SQLSTATE {@value #TOO_MANY_CONNECTIONS}: {@code max_connections}, or the limit of the
 *       role or the database). It answered, and the pool's connections keep working.
 * </ul>
 *
 * <p>The login takes at most {@value #LOGIN_TIMEOUT_SECONDS} s in total, below the edge's 3 s probe
 * timeout. A {@code loginTimeout}, {@code connectTimeout} or {@code socketTimeout} in the JDBC URL
 * would override the values set here, because pgjdbc lets the URL win. The bean name replaces
 * Spring Boot's {@code dbHealthContributor} and keeps the component's name.
 */
@Component("dbHealthIndicator")
public class DatabaseHealthIndicator extends AbstractHealthIndicator {

  static final int LOGIN_TIMEOUT_SECONDS = 2;

  /** PostgreSQL's {@code too_many_connections}. */
  static final String TOO_MANY_CONNECTIONS = "53300";

  private final DataSource sessions;

  /** Probes the database of {@code pool}, without ever borrowing from it. */
  public DatabaseHealthIndicator(DataSource pool) throws SQLException {
    super("Database health check failed");
    sessions = unpooled(pool.unwrap(HikariDataSource.class));
  }

  @Override
  protected void doHealthCheck(Health.Builder builder) throws SQLException {
    try (Connection session = sessions.getConnection()) {
      builder.up().withDetail("database", session.getMetaData().getDatabaseProductName());
    } catch (SQLException refused) {
      if (!TOO_MANY_CONNECTIONS.equals(refused.getSQLState())) {
        throw refused;
      }
      // PostgreSQL's message can name the role or the database, so the detail is fixed text
      builder.up().withDetail("session", "refused: no free connection slot");
    }
  }

  private static DataSource unpooled(HikariDataSource pool) {
    Properties properties = new Properties();
    properties.putAll(pool.getDataSourceProperties());
    String timeout = Integer.toString(LOGIN_TIMEOUT_SECONDS);
    properties.setProperty("loginTimeout", timeout);
    properties.setProperty("connectTimeout", timeout);
    // Ends the abandoned login of a server that accepts the connection and never answers
    properties.setProperty(DatabaseSocketTimeout.PROPERTY, timeout);
    properties.setProperty("ApplicationName", "hookrelay-health");
    Credentials credentials = pool.getCredentials();
    DriverManagerDataSource source =
        new DriverManagerDataSource(
            pool.getJdbcUrl(), credentials.getUsername(), credentials.getPassword());
    source.setConnectionProperties(properties);
    return source;
  }
}
