package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.time.Poll;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionListener;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * {@link BrokerConnectionMetrics} against the shared RabbitMQ broker, in a virtual host of its own:
 * the shutdown notification the RabbitMQ client delivers when the broker closes the connection
 * names the connection the factory reported as created, so it clears the gauge; the same
 * notification arriving after the factory opened a newer connection leaves the gauge at 1.
 */
class BrokerConnectionMetricsIntegrationTest {

  private static final Duration NOTIFICATION_TIMEOUT = Duration.ofSeconds(15);

  private final AtomicReference<ShutdownSignalException> lastShutdown = new AtomicReference<>();
  private RabbitMQContainer broker;
  private String vhost;
  private CachingConnectionFactory factory;
  private SimpleMeterRegistry registry;

  @BeforeEach
  void setUp() {
    broker = SharedContainers.rabbitmq();
    vhost = SharedContainers.newVhost("brokermetrics");
    factory = new CachingConnectionFactory(broker.getHost(), broker.getAmqpPort());
    factory.setUsername(broker.getAdminUsername());
    factory.setPassword(broker.getAdminPassword());
    factory.setVirtualHost(vhost);
    factory.setConnectionTimeout(5000);
    registry = new SimpleMeterRegistry();
    new BrokerConnectionMetrics(factory, registry);
    factory.addConnectionListener(
        new ConnectionListener() {
          @Override
          public void onCreate(Connection connection) {
            // only shutdown signals are recorded
          }

          @Override
          public void onShutDown(ShutdownSignalException signal) {
            lastShutdown.set(signal);
          }
        });
  }

  @AfterEach
  void tearDown() {
    factory.destroy();
  }

  // ==================== BROKER CLOSE TESTS ====================

  @Test
  void givenOpenConnection_whenBrokerClosesIt_thenGaugeIsZero() throws Exception {
    // Given
    factory.createConnection();
    assertThat(connected()).isEqualTo(1.0);

    // When
    closeVhostConnectionsOnBroker();

    // Then
    Poll.until(
        NOTIFICATION_TIMEOUT,
        "gauge cleared by the shutdown notification",
        () -> connected() == 0.0);
  }

  @Test
  void givenNewerConnectionOpen_whenOlderConnectionsShutdownNotificationArrivesLate_thenGaugeIsOne()
      throws Exception {
    // Given: the broker closed the first connection and the factory opened a newer one
    factory.createConnection();
    closeVhostConnectionsOnBroker();
    ShutdownSignalException olderShutdown =
        Poll.untilPresent(
            NOTIFICATION_TIMEOUT,
            Poll.DEFAULT_INTERVAL,
            "shutdown notification of the first connection",
            () -> Optional.ofNullable(lastShutdown.get()));
    Connection newer = factory.createConnection();
    assertThat(newer.isOpen()).isTrue();
    assertThat(connected()).isEqualTo(1.0);

    // When: the factory relays the older connection's notification once more, after the newer
    // connection opened
    factory.shutdownCompleted(olderShutdown);

    // Then: the gauge reports the newer, open connection
    assertThat(olderShutdown.getReference()).isNotSameAs(newer.getDelegate());
    assertThat(connected()).isEqualTo(1.0);
  }

  // ==================== HELPERS ====================

  private void closeVhostConnectionsOnBroker() throws Exception {
    ExecResult result =
        broker.execInContainer(
            "rabbitmqctl", "close_all_connections", "--vhost", vhost, "broker metrics test");
    assertThat(result.getExitCode()).as(result.getStderr()).isZero();
  }

  private double connected() {
    return registry.get(HookRelayMeters.BROKER_CONNECTED).gauge().value();
  }
}
