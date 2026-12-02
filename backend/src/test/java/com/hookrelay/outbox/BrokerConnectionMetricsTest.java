package com.hookrelay.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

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
 * lifecycle callbacks.
 */
@ExtendWith(MockitoExtension.class)
class BrokerConnectionMetricsTest {

  @Mock private CachingConnectionFactory connectionFactory;
  @Mock private Connection connection;
  @Mock private ShutdownSignalException shutdownSignal;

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

  // ==================== LIFECYCLE TESTS ====================

  @Test
  void givenConnectionCreated_whenNotified_thenGaugeIsOne() {
    // When
    metrics.onCreate(connection);

    // Then
    assertThat(connected()).isEqualTo(1.0);
  }

  @Test
  void givenConnectionClosed_whenNotified_thenGaugeIsZero() {
    // Given
    metrics.onCreate(connection);

    // When
    metrics.onClose(connection);

    // Then
    assertThat(connected()).isZero();
  }

  @Test
  void givenConnectionShutDown_whenNotified_thenGaugeIsZero() {
    // Given
    metrics.onCreate(connection);

    // When
    metrics.onShutDown(shutdownSignal);

    // Then
    assertThat(connected()).isZero();
  }

  @Test
  void givenConnectionFailed_whenNotified_thenGaugeIsZeroUntilRecreated() {
    // Given
    metrics.onCreate(connection);

    // When
    metrics.onFailed(new IOException("connection refused"));
    double afterFailure = connected();
    metrics.onCreate(connection);

    // Then
    assertThat(afterFailure).isZero();
    assertThat(connected()).isEqualTo(1.0);
  }

  // ==================== HELPERS ====================

  private double connected() {
    return registry.get(HookRelayMeters.BROKER_CONNECTED).gauge().value();
  }
}
