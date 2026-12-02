package com.hookrelay.testsupport.containers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
