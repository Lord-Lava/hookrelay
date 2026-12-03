package com.hookrelay.security.ssrf;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import org.springframework.stereotype.Component;

/**
 * Production SSRF policy: only public, globally routable addresses on port 443.
 *
 * <p>Rejects unspecified, loopback, link-local, multicast and site-local addresses, special-use
 * IPv4 ranges, and every IPv6 address outside global unicast {@code 2000::/3} (minus protocol
 * assignments, documentation, 6to4 and {@code 3fff::/20}).
 */
@Component
public class PublicInternetAddressPolicy implements SsrfAddressPolicy {
  private static final int HTTPS_PORT = 443;

  /**
   * {@inheritDoc}
   *
   * @throws SsrfAddressRejectedException carrying the address class if the address is not public
   */
  @Override
  public void validate(InetAddress address) {
    if (address == null) {
      throw new SsrfValidationException("URL host is not allowed");
    }
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isMulticastAddress()
        || address.isSiteLocalAddress()) reject(address);
    byte[] bytes = address.getAddress();
    int first = bytes[0] & 255;
    int second = bytes[1] & 255;
    if (address instanceof Inet4Address) {
      int third = bytes[2] & 255;
      if (first == 0
          || first >= 224
          || (first == 100 && second >= 64 && second <= 127)
          || (first == 192 && second == 0 && (third == 0 || third == 2))
          || (first == 192 && second == 88 && third == 99)
          || (first == 198 && (second == 18 || second == 19))
          || (first == 198 && second == 51 && third == 100)
          || (first == 203 && second == 0 && third == 113)) reject(address);
    } else if (address instanceof Inet6Address) {
      // Permit global unicast 2000::/3, excluding protocol assignments, documentation,
      // deprecated 6to4 and the 3fff::/20 documentation prefix. This also rejects
      // local/translation/mapped ranges rather than relying on Java's site-local test.
      if ((first & 0xe0) != 0x20
          || (first == 0x20 && second == 0x01 && (bytes[2] & 255) < 2)
          || (first == 0x20
              && second == 0x01
              && (bytes[2] & 255) == 0x0d
              && (bytes[3] & 255) == 0xb8)
          || (first == 0x20 && second == 0x02)
          || (first == 0x3f && second == 0xff && (bytes[2] & 0xf0) == 0)) reject(address);
    } else reject(address);
  }

  @Override
  public boolean isPortAllowed(int port) {
    return port == HTTPS_PORT;
  }

  private static void reject(InetAddress address) {
    throw new SsrfAddressRejectedException(SsrfAddressClass.of(address));
  }
}
