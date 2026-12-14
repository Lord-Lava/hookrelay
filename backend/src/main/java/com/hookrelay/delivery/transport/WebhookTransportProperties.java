package com.hookrelay.delivery.transport;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration for the SSRF-safe outbound webhook transport.
 *
 * <p>Timeouts. {@code connectTimeout} bounds the TCP connect (and waiting for a pooled connection).
 * {@code handshakeTimeout} is the socket read timeout while the TLS handshake runs (default 3 s).
 * {@code responseTimeout} is the socket read timeout for the HTTP exchange once the request was
 * sent. These three are per-read bounds enforced by the HTTP client; a zero duration disables one
 * (HttpClient semantics), so production configuration must use positive values. {@code
 * totalTimeout} (default 10 s, must be positive) bounds the whole attempt from the moment the
 * request is handed to the client: a watchdog aborts the request when it expires, whatever phase it
 * is in, because a receiver that drips bytes never trips a per-read timeout. The dispatcher refuses
 * to start unless {@code connectTimeout + handshakeTimeout + totalTimeout + 5 s} (the attempt
 * budget) plus a preparation margin fits into the delivery lease and {@code responseTimeout <=
 * totalTimeout} ({@code DeliveryTimingInvariants}).
 *
 * <p>Connections. The transport never reuses a connection, so the pool only limits concurrency:
 * {@code maxConnections} (default 16) must be at least the dispatcher's {@code
 * maxConcurrentClaims}. A route is one pinned {@code IP:port}, and several endpoints can share an
 * IP address; a per-route cap below {@code maxConnections} would make them wait for each other (and
 * fail with a connection-request timeout) without any reuse benefit. {@code maxConnectionsPerRoute}
 * therefore defaults to {@code maxConnections}.
 *
 * <p>{@code sslBundle} optionally names a Spring Boot SSL bundle ({@code spring.ssl.bundle.*})
 * whose trust material verifies receiver certificates. When it is absent or blank the JDK default
 * trust store is used. Hostname verification is unaffected by this setting.
 *
 * <p>{@code maxResponseBodyBytes} (default 8192, at most 1 MiB) bounds how much of a response body
 * the transport reads and holds, counted as received (a body is never decoded); the exchange of a
 * longer body is aborted without reading the rest. No response body is stored.
 */
@ConfigurationProperties("hookrelay.delivery.transport")
public record WebhookTransportProperties(
    Duration connectTimeout,
    Duration responseTimeout,
    Duration totalTimeout,
    int maxResponseBodyBytes,
    int maxConnections,
    int maxConnectionsPerRoute,
    String sslBundle,
    Duration handshakeTimeout) {

  @ConstructorBinding
  public WebhookTransportProperties {
    connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
    responseTimeout = responseTimeout == null ? Duration.ofSeconds(5) : responseTimeout;
    totalTimeout = totalTimeout == null ? Duration.ofSeconds(10) : totalTimeout;
    maxResponseBodyBytes = maxResponseBodyBytes <= 0 ? 8192 : maxResponseBodyBytes;
    maxConnections = maxConnections <= 0 ? 16 : maxConnections;
    maxConnectionsPerRoute = maxConnectionsPerRoute <= 0 ? maxConnections : maxConnectionsPerRoute;
    sslBundle = sslBundle == null || sslBundle.isBlank() ? null : sslBundle;
    handshakeTimeout = handshakeTimeout == null ? Duration.ofSeconds(3) : handshakeTimeout;

    if (connectTimeout.isNegative()
        || responseTimeout.isNegative()
        || totalTimeout.isNegative()
        || totalTimeout.isZero()
        || handshakeTimeout.isNegative()
        || maxResponseBodyBytes > 1048576
        || maxConnections < 1
        || maxConnectionsPerRoute < 1) {
      throw new IllegalArgumentException("Invalid transport configuration");
    }
  }

  /**
   * Creates properties that use the JDK default trust store (no SSL bundle) and the default
   * handshake timeout.
   */
  public WebhookTransportProperties(
      Duration connectTimeout,
      Duration responseTimeout,
      Duration totalTimeout,
      int maxResponseBodyBytes,
      int maxConnections,
      int maxConnectionsPerRoute) {
    this(
        connectTimeout,
        responseTimeout,
        totalTimeout,
        maxResponseBodyBytes,
        maxConnections,
        maxConnectionsPerRoute,
        null,
        null);
  }
}
