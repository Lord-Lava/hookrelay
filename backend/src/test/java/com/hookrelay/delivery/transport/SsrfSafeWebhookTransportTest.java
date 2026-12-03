package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.security.ssrf.SsrfUrlValidator;
import com.hookrelay.security.ssrf.SsrfValidationException;
import java.io.EOFException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.UUID;
import javax.net.ssl.SSLHandshakeException;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

class SsrfSafeWebhookTransportTest {

  private final SsrfAddressPolicy addressPolicy = new PublicInternetAddressPolicy();
  private SsrfUrlValidator urlValidator;
  private DnsResolver dnsResolver;
  private WebhookTransportProperties properties;
  private CloseableHttpClient httpClient;

  @BeforeEach
  void setUp() {
    urlValidator = mock(SsrfUrlValidator.class);
    dnsResolver = mock(DnsResolver.class);
    properties =
        new WebhookTransportProperties(
            Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(15), 8192, 16, 4);
    httpClient = mock(CloseableHttpClient.class);
  }

  @Test
  void givenNonHttpsUrl_whenSend_thenRejectedWithTransportException() {
    doThrow(new SsrfValidationException("URL scheme must be HTTPS"))
        .when(urlValidator)
        .validate("http://evil.com/hook");

    SsrfSafeWebhookTransport transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);

    assertThatThrownBy(() -> transport.send("http://evil.com/hook", new byte[0]))
        .isInstanceOf(TransportException.class)
        .hasMessageContaining("URL scheme must be HTTPS");
  }

  @Test
  void givenNon443Port_whenSend_thenRejectedWithTransportException() {
    doThrow(new SsrfValidationException("Only port 443 is allowed"))
        .when(urlValidator)
        .validate("https://evil.com:8080/hook");

    SsrfSafeWebhookTransport transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);

    assertThatThrownBy(() -> transport.send("https://evil.com:8080/hook", new byte[0]))
        .isInstanceOf(TransportException.class)
        .hasMessageContaining("Only port 443 is allowed");
  }

  @Test
  void givenUserInfoInUrl_whenSend_thenRejectedWithTransportException() {
    doThrow(new SsrfValidationException("URL credentials are not allowed"))
        .when(urlValidator)
        .validate("https://user:pass@evil.com/hook");

    SsrfSafeWebhookTransport transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);

    assertThatThrownBy(() -> transport.send("https://user:pass@evil.com/hook", new byte[0]))
        .isInstanceOf(TransportException.class)
        .hasMessageContaining("URL credentials are not allowed");
  }

  @Test
  void givenFragmentInUrl_whenSend_thenRejectedWithTransportException() {
    doThrow(new SsrfValidationException("URL fragments are not allowed"))
        .when(urlValidator)
        .validate("https://evil.com/hook#fragment");

    SsrfSafeWebhookTransport transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);

    assertThatThrownBy(() -> transport.send("https://evil.com/hook#fragment", new byte[0]))
        .isInstanceOf(TransportException.class)
        .hasMessageContaining("URL fragments are not allowed");
  }

  @Test
  void givenPeerEofDuringTlsUpgrade_whenSend_thenTransportMarksFailureRetryable() throws Exception {
    String url = "https://customer.example/hook";
    when(dnsResolver.resolve("customer.example"))
        .thenReturn(new InetAddress[] {InetAddress.ofLiteral("8.8.8.8")});
    var handshakeFailure = new SSLHandshakeException("Remote host terminated the handshake");
    handshakeFailure.initCause(new EOFException());
    var upgradeFailure = new IllegalStateException("TLS upgrade failed", handshakeFailure);
    when(httpClient.execute(
            any(HttpHost.class), any(ClassicHttpRequest.class), any(HttpClientContext.class)))
        .thenThrow(upgradeFailure);
    var transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);

    assertThatThrownBy(() -> transport.send(url, new byte[0]))
        .isInstanceOfSatisfying(
            TransportException.class,
            failure -> {
              assertThat(failure.isPermanent()).isFalse();
              assertThat(failure.failureCategory()).isEqualTo("TRANSPORT_FAILURE");
              assertThat(failure.getCause()).isSameAs(upgradeFailure);
            });
  }

  // ==================== SSRF REJECTION LOGGING TESTS ====================

  @Test
  void givenPrivateDnsAnswerAtDeliveryTime_whenSend_thenWarnCarriesAddressClassButNoUrlOrAddress()
      throws Exception {
    // Given: the endpoint's host now resolves to a metadata-service address
    when(dnsResolver.resolve("rebound.example"))
        .thenReturn(new InetAddress[] {InetAddress.ofLiteral("169.254.169.254")});
    var transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);
    ListAppender<ILoggingEvent> logs = captureTransportLogs();
    try {
      // When
      assertThatThrownBy(() -> transport.send("https://rebound.example/hook", new byte[0]))
          .isInstanceOfSatisfying(
              TransportException.class,
              failure -> assertThat(failure.failureCategory()).isEqualTo("SSRF_REJECTED"));

      // Then: one WARN with the error code and the address class; never the host, URL or IP
      assertThat(logs.list).hasSize(1);
      ILoggingEvent warning = logs.list.getFirst();
      assertThat(warning.getLevel()).isEqualTo(Level.WARN);
      assertThat(warning.getFormattedMessage()).isEqualTo("Destination rejected by SSRF policy");
      assertThat(warning.getKeyValuePairs())
          .extracting(pair -> pair.key + "=" + pair.value)
          .containsExactly("errorCode=SSRF_REJECTED", "addressClass=link_local");
      assertThat(warning.toString() + warning.getKeyValuePairs())
          .doesNotContain("rebound.example")
          .doesNotContain("169.254.169.254");
    } finally {
      releaseTransportLogs(logs);
    }
  }

  @Test
  void givenUrlRejectedByValidatorAtDeliveryTime_whenSend_thenWarnCarriesUrlPolicyClass() {
    // Given
    doThrow(new SsrfValidationException("Only port 443 is allowed"))
        .when(urlValidator)
        .validate("https://internal.example:8443/hook");
    var transport =
        new SsrfSafeWebhookTransport(
            httpClient, urlValidator, dnsResolver, addressPolicy, properties);
    ListAppender<ILoggingEvent> logs = captureTransportLogs();
    try {
      // When
      assertThatThrownBy(() -> transport.send("https://internal.example:8443/hook", new byte[0]))
          .isInstanceOf(TransportException.class);

      // Then
      assertThat(logs.list)
          .singleElement()
          .satisfies(warning ->
              assertThat(warning.getKeyValuePairs())
                  .extracting(pair -> pair.key + "=" + pair.value)
                  .containsExactly("errorCode=SSRF_REJECTED", "addressClass=url_policy"));
    } finally {
      releaseTransportLogs(logs);
    }
  }

  // ==================== PRODUCTION VALIDATOR WIRING TESTS ====================

  @ParameterizedTest
  @CsvSource({
    "https://rebound.example/hook, 10.1.2.3, 10.1.2.3, private",
    "https://rebound.example/hook, 169.254.169.254, 169.254.169.254, link_local",
    "https://rebound.example/hook, ::1, '::1', loopback",
    "https://rebound.example/hook, 224.0.0.1, 224.0.0.1, multicast",
    "https://rebound.example/hook, 100.64.0.1, 100.64.0.1, reserved",
    "https://10.0.0.7/hook, , 10.0.0.7, private",
    "https://[fe80::1]/hook, , fe80, link_local",
    "https://[::ffff:10.0.0.7]/hook, , 10.0.0.7, reserved",
    "https://localhost/hook, , localhost, url_policy",
    "https://hooks.example:8443/hook, , hooks.example, url_policy"
  })
  void givenProductionValidatorRejectingDestination_whenSend_thenWarnCarriesAddressClassOnly(
      String url, String dnsAnswer, String sensitiveFragment, String expectedClass) {
    // Given: the production validator and policy, sharing the transport's resolver
    DnsResolver resolver = host -> new InetAddress[] {InetAddress.ofLiteral(dnsAnswer)};
    var transport = productionWiredTransport(resolver);
    ListAppender<ILoggingEvent> logs = captureTransportLogs();
    try {
      // When
      assertThatThrownBy(() -> transport.send(url, new byte[0]))
          .isInstanceOfSatisfying(
              TransportException.class,
              failure -> assertThat(failure.failureCategory()).isEqualTo("SSRF_REJECTED"));

      // Then: one WARN with the bounded class; never the URL, host name or address
      assertThat(logs.list).hasSize(1);
      ILoggingEvent warning = logs.list.getFirst();
      assertThat(warning.getLevel()).isEqualTo(Level.WARN);
      assertThat(warning.getFormattedMessage()).isEqualTo("Destination rejected by SSRF policy");
      assertThat(warning.getKeyValuePairs())
          .extracting(pair -> pair.key + "=" + pair.value)
          .containsExactly("errorCode=SSRF_REJECTED", "addressClass=" + expectedClass);
      assertThat(warning.toString() + warning.getKeyValuePairs())
          .doesNotContain(url)
          .doesNotContain(sensitiveFragment);
    } finally {
      releaseTransportLogs(logs);
    }
  }

  @Test
  void givenDnsFailureInProductionValidator_whenSend_thenRetryableDnsFailureWithoutSsrfWarn() {
    // Given: the resolver the production validator uses cannot resolve the host
    DnsResolver resolver =
        host -> {
          throw new UnknownHostException(host);
        };
    var transport = productionWiredTransport(resolver);
    ListAppender<ILoggingEvent> logs = captureTransportLogs();
    try {
      // When
      assertThatThrownBy(() -> transport.send("https://flaky-dns.example/hook", new byte[0]))
          .isInstanceOfSatisfying(
              TransportException.class,
              failure -> {
                // Then: classified as a retryable DNS failure ...
                assertThat(failure.failureCategory()).isEqualTo("DNS_FAILURE");
                assertThat(failure.isPermanent()).isFalse();
              });

      // ... and never reported as an SSRF rejection
      assertThat(logs.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .doesNotContain("Destination rejected by SSRF policy");
    } finally {
      releaseTransportLogs(logs);
    }
  }

  private SsrfSafeWebhookTransport productionWiredTransport(DnsResolver resolver) {
    return new SsrfSafeWebhookTransport(
        httpClient,
        new DefaultSsrfUrlValidator(resolver, addressPolicy),
        resolver,
        addressPolicy,
        properties);
  }

  private static ListAppender<ILoggingEvent> captureTransportLogs() {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    ((Logger) LoggerFactory.getLogger(SsrfSafeWebhookTransport.class)).addAppender(appender);
    return appender;
  }

  private static void releaseTransportLogs(ListAppender<ILoggingEvent> appender) {
    ((Logger) LoggerFactory.getLogger(SsrfSafeWebhookTransport.class)).detachAppender(appender);
    appender.stop();
  }

  @Test
  void givenTwoRandomUuids_whenGenerated_thenTheyAreDistinct() {
    UUID id1 = UUID.randomUUID();
    UUID id2 = UUID.randomUUID();
    assertThat(id1).isNotEqualTo(id2);
  }
}
