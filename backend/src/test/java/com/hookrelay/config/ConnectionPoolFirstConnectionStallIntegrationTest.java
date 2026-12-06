package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.net.StallingTcpProxy;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Characterises the pool's first start against a database that answers its first connection slowly
 * (v0.1.1, issue 2: the first start on the Azure host failed and Docker restarted the backend).
 *
 * <p>The v0.1.1 decision depends on this behaviour: an initial server stall longer than {@code
 * spring.datasource.hikari.validation-timeout} makes the first start fail fast, and Docker's
 * restart policy recovers it; the timeout is deliberately not raised (docs/configuration.md).
 * HikariCP uses the validation timeout as the socket timeout while it sets up a new connection, so
 * a {@code SHOW TRANSACTION ISOLATION LEVEL} answered later than that closes the connection ({@code
 * 08006}, logged as "Default transaction isolation level detection failed"), the next setup call
 * meets {@code 08003} "This connection has been closed.", and the pool's initial check does not
 * retry a setup failure for any {@code initialization-fail-timeout} of 0 or more (a negative value
 * skips that check; it is not exercised here).
 *
 * <p>The pool is built as Spring Boot builds it: a {@link HikariDataSource} bound to {@code
 * spring.datasource.hikari} of the packaged {@code application.yml} (placeholders resolve to their
 * defaults), started by its first {@code getConnection()} as Flyway does. A {@link
 * StallingTcpProxy} between the pool and the shared PostgreSQL server holds back only the client
 * message carrying that statement. The stalls are a third and twice the configured timeout plus 200
 * ms (1 s and the production 6.2 s with today's 3 s): seconds of margin on either side.
 */
class ConnectionPoolFirstConnectionStallIntegrationTest {

  private static final String ISOLATION_QUERY = "SHOW TRANSACTION ISOLATION LEVEL";
  private static final String POOL_BASE_LOGGER = "com.zaxxer.hikari.pool.PoolBase";

  private static Binder production;
  private static Duration validationTimeout;

  private ListAppender<ILoggingEvent> poolLogs;
  private StallingTcpProxy proxy;

  @BeforeAll
  static void bindProductionConfiguration() throws IOException {
    List<PropertySource<?>> yaml =
        new YamlPropertySourceLoader()
            .load("application.yml", new ClassPathResource("application.yml"));
    MutablePropertySources sources = new MutablePropertySources();
    yaml.forEach(sources::addLast);
    production =
        new Binder(
            ConfigurationPropertySources.from(sources),
            new PropertySourcesPlaceholdersResolver(sources));
    validationTimeout =
        Duration.ofMillis(
            production
                .bind("spring.datasource.hikari.validation-timeout", Long.class)
                .orElseThrow(
                    () -> new AssertionError("application.yml sets no validation-timeout")));
  }

  @BeforeEach
  void captureHikariWarnings() {
    poolLogs = new ListAppender<>();
    poolLogs.start();
    ((Logger) LoggerFactory.getLogger(POOL_BASE_LOGGER)).addAppender(poolLogs);
  }

  @AfterEach
  void release() {
    ((Logger) LoggerFactory.getLogger(POOL_BASE_LOGGER)).detachAppender(poolLogs);
    poolLogs.stop();
    if (proxy != null) {
      proxy.close();
    }
  }

  // ==================== STALL BELOW THE VALIDATION TIMEOUT ====================

  @Test
  void
      givenFirstIsolationQueryStalledWellBelowValidationTimeout_whenPoolStarts_thenStartsWithDefaultIsolation()
          throws Exception {
    // Given
    Duration stall = validationTimeout.dividedBy(3);
    IsolatedDatabase database = stalledDatabase("stallshort", stall);

    // When
    try (HikariDataSource pool = productionPool(database);
        Connection connection = pool.getConnection()) {

      // Then
      assertThat(connection.getTransactionIsolation())
          .isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
      assertThat(proxy.stallsApplied()).isEqualTo(1);
      assertThat(isolationDetectionWarnings()).isEmpty();
    }
  }

  // ==================== STALL ABOVE THE VALIDATION TIMEOUT ====================

  @Test
  void
      givenFirstIsolationQueryStalledWellAboveValidationTimeout_whenPoolStarts_thenFailsFastWithClosedConnectionAfterIoError()
          throws IOException {
    // Given
    Duration stall = validationTimeout.multipliedBy(2).plusMillis(200);
    IsolatedDatabase database = stalledDatabase("stalllong", stall);

    // When
    try (HikariDataSource pool = productionPool(database)) {
      long started = System.nanoTime();
      Throwable failure = catchThrowable(pool::getConnection);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      // Then
      assertProductionSignature(pool, failure, elapsed, stall);
    }
  }

  @Test
  void
      givenLongInitializationFailTimeout_whenFirstIsolationQueryStalledAboveValidationTimeout_thenStillFailsWithoutRetry()
          throws IOException {
    // Given: initialization-fail-timeout does not make the pool retry a connection-setup failure
    Duration stall = validationTimeout.multipliedBy(2).plusMillis(200);
    IsolatedDatabase database = stalledDatabase("stallretry", stall);

    // When
    try (HikariDataSource pool = productionPool(database)) {
      pool.setInitializationFailTimeout(Duration.ofSeconds(30).toMillis());
      long started = System.nanoTime();
      Throwable failure = catchThrowable(pool::getConnection);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      // Then
      assertProductionSignature(pool, failure, elapsed, stall);
    }
  }

  // ==================== HELPERS ====================

  private IsolatedDatabase stalledDatabase(String prefix, Duration stall) throws IOException {
    IsolatedDatabase database = SharedContainers.newDatabase(prefix);
    PostgreSQLContainer server = SharedContainers.postgres();
    proxy =
        StallingTcpProxy.start(
            server.getHost(),
            server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT),
            ISOLATION_QUERY,
            stall);
    return database;
  }

  /** A pool exactly as Spring Boot binds it from {@code spring.datasource.hikari}. */
  private HikariDataSource productionPool(IsolatedDatabase database) {
    HikariDataSource pool = new HikariDataSource();
    production.bind("spring.datasource.hikari", Bindable.ofInstance(pool));
    assertThat(pool.getValidationTimeout()).isEqualTo(validationTimeout.toMillis());
    pool.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + proxy.port() + "/" + database.name());
    pool.setUsername(database.username());
    pool.setPassword(database.password());
    return pool;
  }

  private void assertProductionSignature(
      HikariDataSource pool, Throwable failure, Duration elapsed, Duration stall) {
    assertThat(failure).isInstanceOf(SQLException.class);
    SQLException closed = (SQLException) failure;
    assertThat(closed.getSQLState()).isEqualTo("08003");
    assertThat(closed.getMessage()).isEqualTo("This connection has been closed.");
    assertThat(Arrays.stream(closed.getStackTrace()))
        .anyMatch(frame ->
            frame.getClassName().equals(POOL_BASE_LOGGER)
                && frame.getMethodName().equals("setupConnection"));
    assertThat(isolationDetectionWarnings())
        .containsExactly(
            pool.getPoolName()
                + " - Default transaction isolation level detection failed "
                + "(An I/O error occurred while sending to the backend.).");
    // Fail fast: after the socket timeout, long before the server would have answered.
    assertThat(elapsed)
        .isGreaterThanOrEqualTo(validationTimeout)
        .isLessThan(validationTimeout.plus(stall.minus(validationTimeout).dividedBy(2)));
    // No retry: one connection reached the server side of the proxy, and its statement was held.
    assertThat(proxy.connectionsAccepted()).isEqualTo(1);
    assertThat(proxy.stallsApplied()).isEqualTo(1);
  }

  private List<String> isolationDetectionWarnings() {
    return poolLogs.list.stream()
        .filter(event -> event.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .filter(message -> message.contains("isolation level detection failed"))
        .toList();
  }
}
