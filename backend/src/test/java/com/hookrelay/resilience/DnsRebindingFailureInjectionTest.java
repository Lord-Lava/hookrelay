package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TestCertificates;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;

/**
 * Audit Appendix A row 12 (remediation step R9.1): DNS rebinding against the real transport, at the
 * socket level.
 *
 * <p>The {@link SsrfSafeWebhookTransport} is built through its public constructor with a real
 * Apache HttpClient, real sockets and real TLS to the loopback {@link TlsReceiver}. Its connection
 * resolver is a rebinding resolver written here (an implementation of the production {@link
 * DnsResolver} interface, no mock): it can answer the receiver's address first and a forbidden
 * address on every later lookup, as an attacker's name server would after a short TTL. The URL
 * validator keeps its own static resolver, as at registration.
 *
 * <p>The forbidden address is IPv6 loopback {@code ::1}, which the production address policy
 * refuses (the test policy admits only {@code 127.0.0.1}), and a second receiver listens on it at
 * the same port. A transport that connected to the rebound address would therefore reach a real
 * listener, and its handshake and request would be recorded; the assertions that the forbidden
 * listener saw nothing are meaningful. (The cloud metadata address cannot be used for this: nothing
 * listens on it on a test host, so a connection attempt would fail and look the same as a
 * rejection. The policy's refusal of metadata and other reserved ranges is covered by the address
 * policy's own unit tests.) The assertions are on what reached each receiver's socket and on the
 * resolver's lookup count, not on an {@code HttpHost} handed to a mocked client.
 */
@Tag(Tags.FAILURE_INJECTION)
class DnsRebindingFailureInjectionTest {

  private static final String BUNDLE = "webhook-test";
  private static final String PATH = "/r91/row12";
  private static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
  private static final InetAddress FORBIDDEN = InetAddress.ofLiteral("::1");
  private static final byte[] BODY = "{\"rebinding\":true}".getBytes(StandardCharsets.UTF_8);
  private static final Map<String, String> HEADERS =
      Map.of(
          "webhook-id", "msg_r91Rebinding",
          "webhook-timestamp", "1795000000",
          "webhook-signature", "v1,c3ludGhldGljLXJlYmluZGluZy10ZXN0");

  private final SsrfAddressPolicy policy =
      new LoopbackReceiverAddressPolicy(new PublicInternetAddressPolicy());
  private TlsReceiver receiver;
  private TlsReceiver forbiddenListener;
  private SsrfSafeWebhookTransport transport;

  @BeforeEach
  void startReceivers() {
    receiver = TlsReceiver.start();
    receiver.script().defaultResponse(ScriptedResponse.status(200));
    forbiddenListener =
        TlsReceiver.start(
            TestCertificates.receiverKeyStore(),
            TestCertificates.keyStorePassword(),
            new InetSocketAddress(FORBIDDEN, receiver.port()));
    forbiddenListener.script().defaultResponse(ScriptedResponse.status(200));
  }

  @AfterEach
  void stopReceiversAndTransport() {
    // Each close runs even if an earlier one fails, and a listener that never started (for
    // example a failed IPv6 bind in @BeforeEach) is skipped
    try {
      if (transport != null) {
        transport.destroy();
      }
    } finally {
      try {
        if (forbiddenListener != null) {
          forbiddenListener.close();
        }
      } finally {
        if (receiver != null) {
          receiver.close();
        }
      }
    }
  }

  // ==================== REBINDING AFTER THE FIRST ANSWER ====================

  @Test
  void
      givenNameRebindsToForbiddenAddressAfterFirstAnswer_whenSend_thenOneLookupAndOnlyTheValidatedAddressReceivesTheRequest()
          throws Exception {
    // Given: the connection resolver answers the receiver first, the forbidden address afterwards
    RebindingResolver rebinding = new RebindingResolver(LOOPBACK, FORBIDDEN);
    transport = transport(rebinding);

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(PATH), BODY, HEADERS);

    // Then: the transport resolved once and connected to the address it validated; the original
    // host name was kept for SNI and Host
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(rebinding.lookups()).isEqualTo(1);
    List<RecordedRequest> requests = receiver.requests();
    assertThat(requests).hasSize(1);
    assertThat(requests.getFirst().remoteAddress().getAddress()).isEqualTo(LOOPBACK);
    assertThat(requests.getFirst().sniNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(requests.getFirst().firstHeader("Host")).contains(TlsReceiver.HOSTNAME);
    assertThat(forbiddenListener.requests()).isEmpty();
    assertThat(forbiddenListener.handshakeServerNames()).isEmpty();
  }

  // ==================== REBINDING BETWEEN REGISTRATION AND DELIVERY ====================

  @Test
  void
      givenNameRebindsToForbiddenAddressAfterRegistration_whenSend_thenRejectedPermanentlyAndTheListeningForbiddenAddressIsNeverReached() {
    // Given: the URL validated against the receiver's address (registration), while at delivery
    // time the name already resolves to the forbidden address, where a receiver listens
    RebindingResolver rebinding = new RebindingResolver(FORBIDDEN, FORBIDDEN);
    transport = transport(rebinding);

    // When
    Throwable thrown =
        catchThrowable(() -> transport.send(receiver.deliveryUrl(PATH), BODY, HEADERS));

    // Then: refused by the address policy as a permanent SSRF rejection; neither listener saw a
    // handshake or a request
    assertThat(thrown).isInstanceOf(TransportException.class);
    TransportException rejection = (TransportException) thrown;
    assertThat(rejection.failureCategory()).isEqualTo(TransportException.SSRF_REJECTED);
    assertThat(rejection.isPermanent()).isTrue();
    assertThat(rebinding.lookups()).isEqualTo(1);
    assertThat(forbiddenListener.requests()).isEmpty();
    assertThat(forbiddenListener.handshakeServerNames()).isEmpty();
    assertThat(receiver.requests()).isEmpty();
    assertThat(receiver.handshakeServerNames()).isEmpty();
  }

  // ==================== HELPERS ====================

  private SsrfSafeWebhookTransport transport(DnsResolver connectionResolver) {
    return new SsrfSafeWebhookTransport(
        new DefaultSsrfUrlValidator(StaticDnsResolver.loopbackReceivers(), policy),
        connectionResolver,
        policy,
        new WebhookTransportProperties(
            Duration.ofSeconds(3),
            Duration.ofSeconds(5),
            Duration.ofSeconds(15),
            8192,
            16,
            4,
            BUNDLE,
            Duration.ofSeconds(3)),
        bundles());
  }

  private static SslBundles bundles() {
    JksSslStoreDetails trustStore =
        new JksSslStoreDetails(
            "PKCS12",
            null,
            TestCertificates.truststorePath().toUri().toString(),
            TestCertificates.truststorePassword());
    return new DefaultSslBundleRegistry(
        BUNDLE, SslBundle.of(new JksSslStoreBundle(null, trustStore)));
  }

  /**
   * Answers {@code first} to the first lookup of {@link TlsReceiver#HOSTNAME} and {@code later} to
   * every further one; any other name is unknown. Counts the lookups.
   */
  private static final class RebindingResolver implements DnsResolver {
    private final InetAddress first;
    private final InetAddress later;
    private final AtomicInteger lookups = new AtomicInteger();

    RebindingResolver(InetAddress first, InetAddress later) {
      this.first = first;
      this.later = later;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
      if (!TlsReceiver.HOSTNAME.equals(host)) {
        throw new UnknownHostException(host);
      }
      return new InetAddress[] {lookups.getAndIncrement() == 0 ? first : later};
    }

    int lookups() {
      return lookups.get();
    }
  }
}
