package com.hookrelay.outbox;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionListener;
import org.springframework.stereotype.Component;

/**
 * Broker connectivity as a metric (remediation step R6.1, ADR-022): {@value
 * HookRelayMeters#BROKER_CONNECTED} is 1 while the application's shared RabbitMQ connection is open
 * and 0 before the first connection and after it closed, shut down or failed to open. Spring AMQP
 * opens the connection on demand (the publisher's first send, the fan-out listener, the admin's
 * declarations) and opens a new one on the next demand after a loss, so the gauge returns to 1 when
 * something next needs the broker. Together with {@code rabbitmq.connections} and the outbox gauges
 * it replaces the RabbitMQ health indicator for alerting (audit M-02; remediation step R6.2 owns
 * the health groups).
 *
 * <p>The listener is registered on the {@link CachingConnectionFactory} in the constructor; the
 * factory calls {@link #onCreate} at once when its connection is already open.
 */
@Component
public final class BrokerConnectionMetrics implements ConnectionListener {

  private final AtomicInteger connected = new AtomicInteger();

  public BrokerConnectionMetrics(
      CachingConnectionFactory connectionFactory, MeterRegistry meterRegistry) {
    Gauge.builder(HookRelayMeters.BROKER_CONNECTED, connected, AtomicInteger::doubleValue)
        .description("1 while the application's RabbitMQ connection is open, otherwise 0")
        .register(meterRegistry);
    connectionFactory.addConnectionListener(this);
  }

  @Override
  public void onCreate(Connection connection) {
    connected.set(1);
  }

  @Override
  public void onClose(Connection connection) {
    connected.set(0);
  }

  @Override
  public void onShutDown(ShutdownSignalException signal) {
    connected.set(0);
  }

  @Override
  public void onFailed(Exception exception) {
    connected.set(0);
  }
}
