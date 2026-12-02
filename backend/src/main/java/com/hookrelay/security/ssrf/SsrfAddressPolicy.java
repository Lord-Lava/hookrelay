package com.hookrelay.security.ssrf;

import java.net.InetAddress;

/**
 * Network-level SSRF policy shared by endpoint registration and connection-time delivery.
 *
 * <p>{@link DefaultSsrfUrlValidator} applies both rules when a URL is registered or validated;
 * {@code SsrfSafeWebhookTransport} applies {@link #validate(InetAddress)} to every DNS answer
 * before it opens a connection. The production implementation is {@link
 * PublicInternetAddressPolicy}; the application has exactly one policy bean.
 */
public interface SsrfAddressPolicy {

  /**
   * Validates a literal or resolved destination address.
   *
   * @param address the address to check
   * @throws SsrfValidationException if the address is not an allowed destination; implementations
   *     throw {@link SsrfAddressRejectedException} for a non-null address so that delivery-time
   *     logs can name its {@link SsrfAddressClass}
   */
  void validate(InetAddress address);

  /**
   * Reports whether an explicit URL port is an allowed destination port.
   *
   * @param port the explicit port of the URL (never {@code -1})
   * @return {@code true} if the port is allowed
   */
  boolean isPortAllowed(int port);
}
