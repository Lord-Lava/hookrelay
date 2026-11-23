package com.hookrelay.testsupport.ssrf;

import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.net.InetAddress;

/**
 * Test-only SSRF policy: the production policy plus exactly the in-process TLS receiver.
 *
 * <p>{@link #validate(InetAddress)} admits {@code 127.0.0.1} and delegates every other address to
 * the production policy, so {@code ::1}, RFC 1918, link-local and metadata addresses stay rejected
 * and SSRF negative tests keep their meaning. {@link #isPortAllowed(int)} admits the ports of
 * running {@link TlsReceiver} fixtures and otherwise delegates (port 443 only). Registered only by
 * {@code HookRelayTestConfiguration}; production never contains this class.
 */
public final class LoopbackReceiverAddressPolicy implements SsrfAddressPolicy {

  private static final InetAddress IPV4_LOOPBACK = InetAddress.ofLiteral("127.0.0.1");

  private final SsrfAddressPolicy productionPolicy;

  public LoopbackReceiverAddressPolicy(SsrfAddressPolicy productionPolicy) {
    this.productionPolicy = productionPolicy;
  }

  @Override
  public void validate(InetAddress address) {
    if (IPV4_LOOPBACK.equals(address)) {
      return;
    }
    productionPolicy.validate(address);
  }

  @Override
  public boolean isPortAllowed(int port) {
    return TlsReceiver.runningPorts().contains(port) || productionPolicy.isPortAllowed(port);
  }
}
