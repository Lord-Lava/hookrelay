package com.hookrelay.security.ssrf;

import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Bounded classification of a destination address the SSRF policy rejected, safe to log and to use
 * as a metric tag: it never carries the address itself, which is customer data and could reveal
 * internal topology.
 */
public enum SsrfAddressClass {
  /** {@code 0.0.0.0} or {@code ::}. */
  UNSPECIFIED("unspecified"),
  /** {@code 127.0.0.0/8} or {@code ::1}. */
  LOOPBACK("loopback"),
  /** {@code 169.254.0.0/16} (including the cloud metadata address) or {@code fe80::/10}. */
  LINK_LOCAL("link_local"),
  /** IPv4 {@code 224.0.0.0/4} or IPv6 {@code ff00::/8}. */
  MULTICAST("multicast"),
  /** RFC 1918, IPv6 site-local {@code fec0::/10} or unique local {@code fc00::/7}. */
  PRIVATE("private"),
  /** Every other special-use or non-global range, and IPv4-mapped IPv6 literals. */
  RESERVED("reserved");

  private final String label;

  SsrfAddressClass(String label) {
    this.label = label;
  }

  /** The lower-case label used in logs. */
  public String label() {
    return label;
  }

  /**
   * Classifies an address the policy rejected. A public address maps to {@link #RESERVED}: it is
   * only ever classified after the policy refused it, so it belongs to a range the policy treats as
   * special-use.
   *
   * @param address a rejected address
   * @return its class
   */
  public static SsrfAddressClass of(InetAddress address) {
    if (address.isAnyLocalAddress()) {
      return UNSPECIFIED;
    }
    if (address.isLoopbackAddress()) {
      return LOOPBACK;
    }
    if (address.isLinkLocalAddress()) {
      return LINK_LOCAL;
    }
    if (address.isMulticastAddress()) {
      return MULTICAST;
    }
    if (address.isSiteLocalAddress()
        || (address instanceof Inet6Address && (address.getAddress()[0] & 0xfe) == 0xfc)) {
      return PRIVATE;
    }
    return RESERVED;
  }
}
