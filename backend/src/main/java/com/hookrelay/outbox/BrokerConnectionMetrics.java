package com.hookrelay.outbox;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicReference;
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
 * <p>The gauge follows the factory's current connection, identified by its RabbitMQ client
 * connection ({@link Connection#getDelegate()}, the object a connection-level {@link
 * ShutdownSignalException#getReference()} names). A close or shutdown notification clears the gauge
 * only when it belongs to that connection: the client notifies its shutdown listeners after it
 * marked the connection closed, so the factory may already have opened a newer connection when the
 * notification of the older one arrives, and that newer connection must keep the gauge at 1. The
 * gauge reads only this tracked state; collecting it never opens or queries a connection. The
 * identity holds because the client's automatic recovery is off (Spring AMQP's default, set by
 * {@code RabbitConnectionFactoryBean}): with recovery on, the delegate would be a recovering
 * wrapper rather than the connection a shutdown signal names, and the gauge would not clear.
 *
 * <p>The listener is registered on the {@link CachingConnectionFactory} in the constructor; the
 * factory calls {@link #onCreate} at once when its connection is already open. The factory runs in
 * its default {@code CHANNEL} cache mode, with one shared connection at a time.
 */
@Component
public final class BrokerConnectionMetrics implements ConnectionListener {

  /** The client connection of the current open connection, or null while none is open. */
  private final AtomicReference<Object> currentConnection = new AtomicReference<>();

  public BrokerConnectionMetrics(
      CachingConnectionFactory connectionFactory, MeterRegistry meterRegistry) {
    Gauge.builder(
            HookRelayMeters.BROKER_CONNECTED,
            currentConnection,
            current -> current.get() == null ? 0.0 : 1.0)
        .description("1 while the application's RabbitMQ connection is open, otherwise 0")
        .register(meterRegistry);
    connectionFactory.addConnectionListener(this);
  }

  @Override
  public void onCreate(Connection connection) {
    currentConnection.set(connection.getDelegate());
  }

  @Override
  public void onClose(Connection connection) {
    currentConnection.compareAndSet(connection.getDelegate(), null);
  }

  @Override
  public void onShutDown(ShutdownSignalException signal) {
    currentConnection.compareAndSet(signal.getReference(), null);
  }

  /** A failed attempt to open a connection: the factory opens one only while none is open. */
  @Override
  public void onFailed(Exception exception) {
    currentConnection.set(null);
  }
}
