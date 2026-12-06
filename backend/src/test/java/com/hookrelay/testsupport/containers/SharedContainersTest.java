package com.hookrelay.testsupport.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Proves the isolation that {@link SharedContainers} promises on the real shared PostgreSQL server
 * and RabbitMQ broker: databases and virtual hosts created for different contexts never see each
 * other's rows or queues.
 */
class SharedContainersTest {

  // ==================== DATABASE ISOLATION TESTS ====================

  @Test
  void givenTwoIsolatedDatabases_whenMigratedAndSeededIndependently_thenRowsDoNotLeak() {
    // Given
    IsolatedDatabase first = SharedContainers.newDatabase("isolation");
    IsolatedDatabase second = SharedContainers.newDatabase("isolation");
    JdbcTemplate firstJdbc = migrated(first);
    JdbcTemplate secondJdbc = migrated(second);
    UUID organization = UUID.randomUUID();

    // When
    firstJdbc.update(
        "INSERT INTO organizations(id,name) VALUES (?, 'first-context')", organization);

    // Then
    assertThat(first.name()).isNotEqualTo(second.name()).startsWith("hr_isolation_");
    assertThat(countOrganizations(firstJdbc, organization)).isEqualTo(1);
    assertThat(countOrganizations(secondJdbc, organization)).isZero();
    assertThat(secondJdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class))
        .isZero();
  }

  @Test
  void
      givenAnalyzedTemplate_whenCopied_thenCopyHasItsRowsAndPlannerStatisticsAndChangesStayInCopy() {
    // Given: a migrated database with 5,000 rows and their statistics
    IsolatedDatabase template = SharedContainers.newDatabase("template");
    JdbcTemplate templateJdbc = migrated(template);
    // No background analyze may change the template's statistics while the test compares them
    templateJdbc.execute("ALTER TABLE organizations SET (autovacuum_enabled = false)");
    templateJdbc.update(
        "INSERT INTO organizations(id,name) SELECT gen_random_uuid(), 'org-' || g"
            + " FROM generate_series(1, 5000) g");
    templateJdbc.execute("ANALYZE organizations");
    List<Map<String, Object>> templateStatistics = plannerStatistics(templateJdbc);

    // When
    IsolatedDatabase copy = SharedContainers.copyDatabase("copy", template);
    JdbcTemplate copyJdbc = jdbc(copy);
    List<Map<String, Object>> copyStatistics = plannerStatistics(copyJdbc);
    copyJdbc.update("DELETE FROM organizations WHERE name = 'org-1'");

    // Then: the same rows and statistics; a change to the copy never reaches the template
    assertThat(copy.name()).startsWith("hr_copy_").isNotEqualTo(template.name());
    assertThat(templateStatistics).hasSizeGreaterThan(1);
    assertThat(copyStatistics).isEqualTo(templateStatistics);
    assertThat(copyJdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class))
        .isEqualTo(4_999);
    assertThat(templateJdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class))
        .isEqualTo(5_000);

    // Then: dropping removes the database
    SharedContainers.dropDatabase(copy);
    assertThat(
            templateJdbc.queryForObject(
                "SELECT count(*) FROM pg_database WHERE datname = ?", Integer.class, copy.name()))
        .isZero();
    SharedContainers.dropDatabase(template);
  }

  // ==================== VIRTUAL HOST ISOLATION TESTS ====================

  @Test
  void givenTwoVhosts_whenQueueDeclaredInFirst_thenAbsentInSecond() {
    // Given
    String firstVhost = SharedContainers.newVhost("isolation");
    String secondVhost = SharedContainers.newVhost("isolation");
    String queue = "hookrelay.isolation.probe." + UUID.randomUUID();
    CachingConnectionFactory firstConnections = connections(firstVhost);
    CachingConnectionFactory secondConnections = connections(secondVhost);
    RabbitAdmin firstAdmin = new RabbitAdmin(firstConnections);
    try {
      // When (RabbitMQ 4.x rejects transient non-exclusive queues, so the probe is durable)
      firstAdmin.declareQueue(new Queue(queue, true, false, false));

      // Then
      assertThat(firstVhost).isNotEqualTo(secondVhost);
      assertThat(firstAdmin.getQueueProperties(queue)).isNotNull();
      RabbitTemplate secondTemplate = new RabbitTemplate(secondConnections);
      assertThatThrownBy(
              () -> secondTemplate.execute(channel -> channel.queueDeclarePassive(queue)))
          .isInstanceOf(AmqpException.class)
          .hasStackTraceContaining("NOT_FOUND");
    } finally {
      firstAdmin.deleteQueue(queue);
      firstConnections.destroy();
      secondConnections.destroy();
    }
  }

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenPrefixWithSqlMetacharacters_whenNewDatabase_thenRejectedBeforeAnyStatement() {
    // When / Then
    assertThatThrownBy(() -> SharedContainers.newDatabase("x; DROP DATABASE test"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Prefix must match");
  }

  @Test
  void givenDatabaseNameNotGenerated_whenCopyOrDrop_thenRejectedBeforeAnyStatement() {
    // Given
    IsolatedDatabase foreign =
        new IsolatedDatabase("test; DROP DATABASE test", "jdbc:postgresql://x/test", "u", "p");

    // When / Then
    assertThatThrownBy(() -> SharedContainers.copyDatabase("copy", foreign))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Not a generated test database name");
    assertThatThrownBy(() -> SharedContainers.dropDatabase(foreign))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Not a generated test database name");
  }

  /** Row estimates and column statistics the planner reads for {@code organizations}. */
  private static List<Map<String, Object>> plannerStatistics(JdbcTemplate jdbc) {
    List<Map<String, Object>> rows = new ArrayList<>();
    rows.addAll(
        jdbc.queryForList(
            "SELECT relpages, reltuples, relallvisible FROM pg_class"
                + " WHERE relname = 'organizations' AND relkind = 'r'"));
    rows.addAll(
        jdbc.queryForList(
            "SELECT attname, null_frac, avg_width, n_distinct, most_common_vals::text AS mcv,"
                + " histogram_bounds::text AS histogram, correlation FROM pg_stats"
                + " WHERE tablename = 'organizations' ORDER BY attname"));
    return rows;
  }

  private static JdbcTemplate jdbc(IsolatedDatabase database) {
    return new JdbcTemplate(
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password()));
  }

  private static JdbcTemplate migrated(IsolatedDatabase database) {
    var source =
        new DriverManagerDataSource(database.jdbcUrl(), database.username(), database.password());
    Flyway.configure().dataSource(source).load().migrate();
    return new JdbcTemplate(source);
  }

  private static int countOrganizations(JdbcTemplate jdbc, UUID organization) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM organizations WHERE id = ?", Integer.class, organization);
  }

  private static CachingConnectionFactory connections(String virtualHost) {
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    CachingConnectionFactory factory =
        new CachingConnectionFactory(broker.getHost(), broker.getAmqpPort());
    factory.setUsername(broker.getAdminUsername());
    factory.setPassword(broker.getAdminPassword());
    factory.setVirtualHost(virtualHost);
    return factory;
  }
}
