package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.hookrelay.security.ssrf.SsrfValidationException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLProtocolException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.HttpHostConnectException;
import org.apache.hc.core5.http.ConnectionClosedException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.MalformedChunkCodingException;
import org.apache.hc.core5.http.NoHttpResponseException;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the transport failure classification table in {@link
 * TransportException#classify(String, Throwable)}. Every row of the table is covered; every
 * assertion also checks that the category is a valid {@code error_code} and that the original
 * failure is preserved as the cause.
 */
@ExtendWith(MockitoExtension.class)
class TransportExceptionTest {

  private static final String MESSAGE = "Transport failure";
  private static final String ERROR_CODE_PATTERN = "[A-Z0-9_]{1,80}";

  // ==================== DNS TESTS ====================

  @ParameterizedTest
  @MethodSource("plainResolverFailures")
  void givenResolverFailureWithoutTransientCause_whenClassified_thenDnsFailureRetryable(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "DNS_FAILURE", false);
  }

  @ParameterizedTest
  @MethodSource("ssrfWrappedResolverFailures")
  void givenSsrfWrappedUnknownHost_whenClassified_thenDnsFailureRetryable(Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "DNS_FAILURE", false);
  }

  @ParameterizedTest
  @MethodSource("transientResolverFailures")
  void givenDnsInterruptedTimeoutOrSaturation_whenClassified_thenDedicatedRetryableCodes(
      Throwable failure, String expectedCategory) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, expectedCategory, false);
  }

  // ==================== TIMEOUT TESTS ====================

  @ParameterizedTest
  @MethodSource("timeoutFailures")
  void givenSocketTimeoutOrHttpClientConnectTimeout_whenClassified_thenTimeoutRetryable(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TIMEOUT", false);
  }

  @Test
  void givenTimeoutDuringTlsHandshake_whenClassified_thenTimeoutRetryable() {
    // Given
    Throwable failure =
        new SSLHandshakeException(
            "Handshake timed out", new SocketTimeoutException("Read timed out"));

    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TIMEOUT", false);
  }

  // ==================== TLS TESTS ====================

  @ParameterizedTest
  @MethodSource("handshakeIoFailures")
  void givenHandshakeEofOrResetWithoutCertificateCause_whenClassified_thenTransportFailureRetryable(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TRANSPORT_FAILURE", false);
  }

  @ParameterizedTest
  @MethodSource("postHandshakeSslFailures")
  void givenPostHandshakeSslException_whenClassified_thenTransportFailureRetryable(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TRANSPORT_FAILURE", false);
  }

  @ParameterizedTest
  @MethodSource("certificateFailures")
  void givenCertificateOrPathValidatorCause_whenClassified_thenTlsFailurePermanent(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TLS_FAILURE", true);
  }

  @ParameterizedTest
  @MethodSource("hostnameMismatchFailures")
  void givenHostnameMismatch_whenClassified_thenTlsFailurePermanent(Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TLS_FAILURE", true);
  }

  @ParameterizedTest
  @MethodSource("handshakeAlertFailures")
  void givenHandshakeAlertWithoutIoCause_whenClassified_thenTlsFailurePermanent(Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TLS_FAILURE", true);
  }

  // ==================== SSRF AND INHERITANCE TESTS ====================

  @ParameterizedTest
  @MethodSource("ssrfRejections")
  void givenSsrfRejection_whenClassified_thenPermanent(Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "SSRF_REJECTED", true);
  }

  @ParameterizedTest
  @CsvSource({
    "SSRF_REJECTED, true",
    "TLS_FAILURE, true",
    "DNS_TIMEOUT, false",
    "TIMEOUT, false",
    "TRANSPORT_FAILURE, false"
  })
  void givenCategorizedTransportExceptionInChain_whenClassified_thenCategoryInherited(
      String category, boolean permanent) {
    // Given: the categorized failure wraps a cause that would classify differently on its own.
    var categorized =
        new TransportException(
            "Classified at the boundary",
            new UnknownHostException("servfail"),
            permanent,
            category);
    Throwable failure = new IllegalStateException("Wrapped", categorized);

    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, category, permanent);
  }

  // ==================== CONNECTION AND I/O TESTS ====================

  @ParameterizedTest
  @MethodSource("connectionFailures")
  void givenHostConnectOrNoHttpResponse_whenClassified_thenTransportFailureRetryable(
      Throwable failure) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, "TRANSPORT_FAILURE", false);
  }

  @ParameterizedTest
  @MethodSource("decisiveCausesBelowGenericIo")
  void givenGenericIoExceptionWrappingDecisiveCause_whenClassified_thenInnerRuleWins(
      Throwable failure, String expectedCategory, boolean expectedPermanent) {
    // When
    TransportException classified = TransportException.classify(MESSAGE, failure);

    // Then
    assertClassified(classified, failure, expectedCategory, expectedPermanent);
  }

  @Test
  void givenNullFailure_whenClassified_thenTransportFailureRetryable() {
    // When
    TransportException classified = TransportException.classify(MESSAGE, null);

    // Then
    assertThat(classified.failureCategory()).isEqualTo("TRANSPORT_FAILURE");
    assertThat(classified.isPermanent()).isFalse();
    assertThat(classified.getCause()).isNull();
  }

  // ==================== HELPERS ====================

  private static void assertClassified(
      TransportException classified,
      Throwable failure,
      String expectedCategory,
      boolean expectedPermanent) {
    assertThat(classified.failureCategory()).isEqualTo(expectedCategory);
    assertThat(classified.failureCategory()).matches(ERROR_CODE_PATTERN);
    assertThat(classified.isPermanent()).isEqualTo(expectedPermanent);
    assertThat(classified.getMessage()).isEqualTo(MESSAGE);
    assertThat(classified.getCause()).isSameAs(failure);
  }

  private static <T extends Throwable> T withCause(T failure, Throwable cause) {
    failure.initCause(cause);
    return failure;
  }

  private static Named<Throwable> named(String name, Throwable failure) {
    return Named.of(name, failure);
  }

  static Stream<Named<Throwable>> plainResolverFailures() {
    return Stream.of(
        named("plain UnknownHostException", new UnknownHostException("no such host")),
        named(
            "SystemDnsResolver rewrap of the platform failure",
            withCause(
                new UnknownHostException("DNS lookup unavailable"),
                new UnknownHostException("servfail.example"))),
        named(
            "transport rewrap of a resolver failure",
            new TransportException(
                "Unable to resolve endpoint hostname: customer.example",
                new UnknownHostException("servfail"))));
  }

  static Stream<Named<Throwable>> ssrfWrappedResolverFailures() {
    return Stream.of(
        named(
            "validator wrap",
            new SsrfValidationException(
                "Unable to resolve endpoint hostname", new UnknownHostException("servfail"))),
        named(
            "validator wrap of the SystemDnsResolver rewrap",
            new SsrfValidationException(
                "Unable to resolve endpoint hostname",
                withCause(
                    new UnknownHostException("DNS lookup unavailable"),
                    new UnknownHostException("nxdomain.example")))));
  }

  static Stream<Arguments> transientResolverFailures() {
    return Stream.of(
        arguments(
            named(
                "interrupted",
                withCause(
                    new UnknownHostException("DNS lookup interrupted"),
                    new InterruptedException())),
            "DNS_INTERRUPTED"),
        arguments(
            named(
                "timed out",
                withCause(
                    new UnknownHostException("DNS lookup timed out"), new TimeoutException())),
            "DNS_TIMEOUT"),
        arguments(
            named(
                "executor saturated",
                withCause(
                    new UnknownHostException("DNS capacity unavailable"),
                    new RejectedExecutionException())),
            "DNS_CAPACITY_UNAVAILABLE"),
        arguments(
            named(
                "timed out, wrapped by the URL validator",
                new SsrfValidationException(
                    "Unable to resolve endpoint hostname",
                    withCause(
                        new UnknownHostException("DNS lookup timed out"), new TimeoutException()))),
            "DNS_TIMEOUT"));
  }

  static Stream<Named<Throwable>> timeoutFailures() {
    return Stream.of(
        named("SocketTimeoutException", new SocketTimeoutException("Read timed out")),
        named(
            "HttpClient ConnectTimeoutException",
            new ConnectTimeoutException("Connect to https://203.0.113.10:443 timed out")),
        named(
            "HttpCore ConnectionRequestTimeoutException",
            new ConnectionRequestTimeoutException("Timeout deadline: 3000 MILLISECONDS")),
        named("other InterruptedIOException", new InterruptedIOException("I/O interrupted")),
        named(
            "wrapped SocketTimeoutException",
            new IllegalStateException(
                "Send failed", new SocketTimeoutException("Read timed out"))));
  }

  static Stream<Named<Throwable>> handshakeIoFailures() {
    return Stream.of(
        named(
            "peer EOF during handshake",
            withCause(
                new SSLHandshakeException("Remote host terminated the handshake"),
                new EOFException("SSL peer shut down incorrectly"))),
        named(
            "connection reset during handshake",
            withCause(
                new SSLHandshakeException("Connection reset"),
                new SocketException("Connection reset"))),
        named(
            "wrapped peer EOF during handshake",
            new IllegalStateException(
                "TLS upgrade failed",
                withCause(
                    new SSLHandshakeException("Remote host terminated the handshake"),
                    new EOFException()))));
  }

  static Stream<Named<Throwable>> postHandshakeSslFailures() {
    return Stream.of(
        named("SSLException without cause", new SSLException("Tag mismatch")),
        named(
            "SSLException over a reset socket",
            new SSLException("Connection reset", new SocketException("Connection reset"))),
        named("SSLProtocolException", new SSLProtocolException("Input record too big")));
  }

  static Stream<Named<Throwable>> certificateFailures() {
    return Stream.of(
        named(
            "handshake with CertificateException",
            withCause(
                new SSLHandshakeException("PKIX path building failed"),
                new CertificateException("unable to find valid certification path"))),
        named(
            "handshake with CertPathValidatorException",
            withCause(
                new SSLHandshakeException("PKIX path validation failed"),
                new CertPathValidatorException("validity check failed"))),
        named(
            "certificate failure that also carries an EOF",
            withCause(
                new SSLHandshakeException("certificate failed"),
                new CertificateException("untrusted", new EOFException()))),
        named(
            "post-handshake SSLException with a certificate cause",
            new SSLException("renegotiation failed", new CertificateException("revoked"))));
  }

  static Stream<Named<Throwable>> hostnameMismatchFailures() {
    return Stream.of(
        named(
            "HttpClient verifier rejection",
            new SSLPeerUnverifiedException(
                "Certificate for <customer.example> doesn't match any of the subject alternative"
                    + " names")),
        named(
            "handshake wrapping a verifier rejection",
            withCause(
                new SSLHandshakeException("hostname verification failed"),
                new SSLPeerUnverifiedException("hostname mismatch"))),
        named(
            "wrapped verifier rejection",
            new IllegalStateException(
                "TLS upgrade failed", new SSLPeerUnverifiedException("hostname mismatch"))));
  }

  static Stream<Named<Throwable>> handshakeAlertFailures() {
    return Stream.of(
        named(
            "fatal handshake_failure alert",
            new SSLHandshakeException("Received fatal alert: handshake_failure")),
        named(
            "no common protocol",
            new SSLHandshakeException(
                "No appropriate protocol (protocol is disabled or cipher suites are"
                    + " inappropriate)")),
        named(
            "protocol_version alert with a non-I/O cause",
            new SSLHandshakeException(
                "Received fatal alert: protocol_version",
                new IllegalArgumentException("unsupported"))));
  }

  static Stream<Named<Throwable>> ssrfRejections() {
    return Stream.of(
        named("prohibited address", new SsrfValidationException("prohibited address")),
        named(
            "prohibited address wrapped by the transport",
            new TransportException(
                "URL validation failed", new SsrfValidationException("prohibited address"))),
        named(
            "rejection with a non-DNS cause",
            new SsrfValidationException(
                "Invalid URL", new IllegalArgumentException("Illegal character"))));
  }

  static Stream<Named<Throwable>> connectionFailures() {
    return Stream.of(
        named(
            "HttpHostConnectException",
            new HttpHostConnectException("Connect to https://203.0.113.10:443 failed")),
        named("ConnectException", new ConnectException("Connection refused")),
        named("NoRouteToHostException", new NoRouteToHostException("No route to host")),
        named("SocketException", new SocketException("Connection reset")),
        named(
            "NoHttpResponseException",
            new NoHttpResponseException("203.0.113.10:443 failed to respond")),
        named(
            "ConnectionClosedException",
            new ConnectionClosedException("Premature end of chunk coded message body")),
        named("MalformedChunkCodingException", new MalformedChunkCodingException("Bad chunk")),
        named("plain IOException", new IOException("connection reset")),
        named("non-I/O failure", new IllegalStateException("unexpected")));
  }

  static Stream<Arguments> decisiveCausesBelowGenericIo() {
    return Stream.of(
        arguments(
            named(
                "IOException over a certificate failure",
                new IOException(
                    "TLS upgrade failed",
                    withCause(
                        new SSLHandshakeException("PKIX path building failed"),
                        new CertificateException("untrusted")))),
            "TLS_FAILURE",
            true),
        arguments(
            named(
                "IOException over a resolver failure",
                new IOException("lookup failed", new UnknownHostException("servfail"))),
            "DNS_FAILURE",
            false),
        arguments(
            named(
                "IOException over an SSRF rejection",
                new IOException("rejected", new SsrfValidationException("prohibited address"))),
            "SSRF_REJECTED",
            true));
  }
}
