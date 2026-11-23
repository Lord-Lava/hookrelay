package com.hookrelay.delivery.transport;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration for the SSRF-safe outbound webhook transport.
 *
 * <p>All timeouts are enforced by the underlying HTTP client. The transport does not retain
 * response bodies beyond the configured byte cap.
 *
 * <p>{@code sslBundle} optionally names a Spring Boot SSL bundle ({@code spring.ssl.bundle.*})
 * whose trust material verifies receiver certificates. When it is absent or blank the JDK default
 * trust store is used. Hostname verification is unaffected by this setting.
 */
@ConfigurationProperties("hookrelay.delivery.transport")
public record WebhookTransportProperties(
    Duration connectTimeout,
    Duration responseTimeout,
    Duration totalTimeout,
    int maxResponseBodyBytes,
    int maxConnections,
    int maxConnectionsPerRoute,
    String sslBundle) {

  @ConstructorBinding
  public WebhookTransportProperties {
    connectTimeout = connectTimeout == null ? Duration.ofSeconds(3) : connectTimeout;
    responseTimeout = responseTimeout == null ? Duration.ofSeconds(5) : responseTimeout;
    totalTimeout = totalTimeout == null ? Duration.ofSeconds(15) : totalTimeout;
    maxResponseBodyBytes = maxResponseBodyBytes <= 0 ? 8192 : maxResponseBodyBytes;
    maxConnections = maxConnections <= 0 ? 16 : maxConnections;
    maxConnectionsPerRoute = maxConnectionsPerRoute <= 0 ? 4 : maxConnectionsPerRoute;
    sslBundle = sslBundle == null || sslBundle.isBlank() ? null : sslBundle;

    if (connectTimeout.isNegative()
        || responseTimeout.isNegative()
        || totalTimeout.isNegative()
        || maxResponseBodyBytes > 1048576
        || maxConnections < 1
        || maxConnectionsPerRoute < 1) {
      throw new IllegalArgumentException("Invalid transport configuration");
    }
  }

  /** Creates properties that use the JDK default trust store (no SSL bundle). */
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
        null);
  }
}
