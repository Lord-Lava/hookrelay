package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;

/**
 * Pure unit tests for {@link BrokerConnectionMetrics}: the gauge follows the connection factory's
 * lifecycle callbacks for its current connection, identified by the RabbitMQ client connection.
 *
 * <p>Spring AMQP and the RabbitMQ client both name their connection type {@code Connection}; the
 * client's is written fully qualified here.
 */
@ExtendWith(MockitoExtension.class)
class BrokerConnectionMetricsTest {

  @Mock private CachingConnectionFactory connectionFactory;
  @Mock private Connection connection;
  @Mock private Connection newerConnection;
  @Mock private com.rabbitmq.client.Connection clientConnection;
  @Mock private com.rabbitmq.client.Connection newerClientConnection;

  private MeterRegistry registry;
  private BrokerConnectionMetrics metrics;

  @BeforeEach
  void setUp() {
    registry = new SimpleMeterRegistry();
    metrics = new BrokerConnectionMetrics(connectionFactory, registry);
  }

  // ==================== REGISTRATION TESTS ====================

  @Test
  void givenNewMetrics_whenConstructed_thenListenerRegisteredAndGaugeZero() {
    // Then
    verify(connectionFactory).addConnectionListener(metrics);
    assertThat(connected()).isZero();
  }

  @Test
  void givenOpenConnection_whenGaugeCollected_thenNoConnectionOpenedOrQueried() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    metrics.onCreate(connection);
    clearInvocations(connection);

    // When
    double value = connected();

    // Then
    assertThat(value).isEqualTo(1.0);
    verifyNoInteractions(connection, clientConnection);
    verify(connectionFactory).addConnectionListener(metrics);
    verifyNoMoreInteractions(connectionFactory);
  }

  // ==================== LIFECYCLE TESTS ====================

  @Test
  void givenConnectionCreated_whenNotified_thenGaugeIsOne() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);

    // When
    metrics.onCreate(connection);

    // Then
    assertThat(connected()).isEqualTo(1.0);
  }

  @Test
  void givenConnectionClosed_whenNotified_thenGaugeIsZero() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    metrics.onCreate(connection);

    // When
    metrics.onClose(connection);

    // Then
    assertThat(connected()).isZero();
  }

  @Test
  void givenConnectionShutDown_whenNotified_thenGaugeIsZero() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    metrics.onCreate(connection);

    // When
    metrics.onShutDown(shutdownOf(clientConnection));

    // Then
    assertThat(connected()).isZero();
  }

  @Test
  void givenConnectionFailed_whenNotified_thenGaugeIsZeroUntilRecreated() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    metrics.onCreate(connection);

    // When
    metrics.onFailed(new IOException("connection refused"));
    double afterFailure = connected();
    metrics.onCreate(connection);

    // Then
    assertThat(afterFailure).isZero();
    assertThat(connected()).isEqualTo(1.0);
  }

  // ==================== STALE NOTIFICATION TESTS ====================

  @Test
  void givenNewerConnectionOpen_whenLateShutdownOfOlderConnectionArrives_thenGaugeStaysOne() {
    // Given: the older connection was lost and the factory opened a newer one before the client
    // delivered the older connection's shutdown notification
    when(connection.getDelegate()).thenReturn(clientConnection);
    when(newerConnection.getDelegate()).thenReturn(newerClientConnection);
    metrics.onCreate(connection);
    metrics.onCreate(newerConnection);

    // When
    metrics.onShutDown(shutdownOf(clientConnection));

    // Then: the newer connection is still open
    assertThat(connected()).isEqualTo(1.0);
  }

  @Test
  void givenNewerConnectionOpen_whenLateCloseOfOlderConnectionArrives_thenGaugeStaysOne() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    when(newerConnection.getDelegate()).thenReturn(newerClientConnection);
    metrics.onCreate(connection);
    metrics.onCreate(newerConnection);

    // When
    metrics.onClose(connection);

    // Then
    assertThat(connected()).isEqualTo(1.0);
  }

  @Test
  void givenLateShutdownOfOlderConnectionIgnored_whenNewerConnectionShutsDown_thenGaugeIsZero() {
    // Given
    when(connection.getDelegate()).thenReturn(clientConnection);
    when(newerConnection.getDelegate()).thenReturn(newerClientConnection);
    metrics.onCreate(connection);
    metrics.onCreate(newerConnection);
    metrics.onShutDown(shutdownOf(clientConnection));

    // When
    metrics.onShutDown(shutdownOf(newerClientConnection));

    // Then
    assertThat(connected()).isZero();
  }

  @Test
  void givenNoConnectionEverOpened_whenShutdownNotified_thenGaugeStaysZero() {
    // When
    metrics.onShutDown(shutdownOf(clientConnection));

    // Then
    assertThat(connected()).isZero();
  }

  // ==================== HELPERS ====================

  /** The connection-level shutdown signal the RabbitMQ client delivers for {@code reference}. */
  private static ShutdownSignalException shutdownOf(com.rabbitmq.client.Connection reference) {
    return new ShutdownSignalException(true, false, null, reference);
  }

  private double connected() {
    return registry.get(HookRelayMeters.BROKER_CONNECTED).gauge().value();
  }
}
