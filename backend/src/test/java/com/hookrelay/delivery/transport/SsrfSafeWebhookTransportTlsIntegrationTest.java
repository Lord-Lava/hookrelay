package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.hookrelay.common.Brand;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TestCertificates;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import org.apache.hc.core5.http.MessageConstraintException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;

/**
 * Mock-free tests of {@link SsrfSafeWebhookTransport} over real TLS on the loopback interface.
 *
 * <p>The transport is built through its public constructor, so {@code buildHttpClient} runs and a
 * real Apache HttpClient opens real sockets to the in-process {@link TlsReceiver}. The wiring uses
 * the R0.2 seams only: {@link StaticDnsResolver} maps {@code receiver.test} to {@code 127.0.0.1},
 * {@link LoopbackReceiverAddressPolicy} admits loopback and running receiver ports (everything else
 * keeps the production rules), the production {@link DefaultSsrfUrlValidator} checks the URL, and
 * the {@value #TEST_SSL_BUNDLE} SSL bundle trusts the per-run test certificates. No Docker, no
 * Spring context and no mocks are involved.
 */
class SsrfSafeWebhookTransportTlsIntegrationTest {

  private static final String TEST_SSL_BUNDLE = "webhook-test";
  private static final String HOOK_PATH = "/hook";
  private static final Duration AWAIT = Duration.ofSeconds(5);
  private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(1);
  private static final InetAddress IPV4_LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
  private static final byte[] BODY =
      "{\"type\":\"invoice.paid\",\"amount\":4999}".getBytes(StandardCharsets.UTF_8);
  private static final Map<String, String> SIGNING_HEADERS =
      Map.of(
          "webhook-id", "msg_r12TlsTest",
          "webhook-timestamp", "1795000000",
          "webhook-signature", "v1,c3ludGhldGljLXRlc3Qtc2lnbmF0dXJl");

  private final SsrfAddressPolicy addressPolicy =
      new LoopbackReceiverAddressPolicy(new PublicInternetAddressPolicy());
  // Separate resolver instances let the tests count the transport's own lookups: the URL
  // validator resolves the host once more at delivery time (defence in depth).
  private final StaticDnsResolver registrationDns = StaticDnsResolver.loopbackReceivers();
  private final StaticDnsResolver connectionDns = StaticDnsResolver.loopbackReceivers();
  private final SslBundles sslBundles = webhookTestBundles();
  private final List<SsrfSafeWebhookTransport> transports = new ArrayList<>();

  private TlsReceiver receiver;
  private SsrfSafeWebhookTransport transport;

  @BeforeEach
  void startReceiver() {
    receiver = TlsReceiver.start();
    transport = transport(properties(TEST_SSL_BUNDLE));
  }

  @AfterEach
  void stopReceiver() {
    transports.forEach(SsrfSafeWebhookTransport::destroy);
    receiver.close();
  }

  // ==================== HOSTNAME VERIFICATION TESTS ====================

  @Test
  void givenValidCertificateForOriginalHost_whenSendToPinnedIp_thenReturns2xx() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(200));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.errorCode()).isNull();
    assertThat(receiver.requests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.method()).isEqualTo("POST");
          assertThat(request.body()).isEqualTo(BODY);
          assertThat(request.firstHeader("Content-Type"))
              .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
          assertThat(request.firstHeader("webhook-id")).contains("msg_r12TlsTest");
          assertThat(request.firstHeader("webhook-signature"))
              .contains("v1,c3ludGhldGljLXRlc3Qtc2lnbmF0dXJl");
        });
  }

  @Test
  void
      givenReceiver_whenSend_thenSniAndHostHeaderAreOriginalHostnameAndSocketPeerIsResolvedAddress()
          throws Exception {
    // Given
    String url = receiver.deliveryUrl(HOOK_PATH);

    // When
    transport.send(url, BODY, SIGNING_HEADERS);

    // Then
    RecordedRequest request = singleRequest();
    assertThat(request.sniNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(receiver.handshakeServerNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(request.firstHeader("Host")).contains(TlsReceiver.HOSTNAME);
    assertThat(request.remoteAddress().getAddress()).isEqualTo(IPV4_LOOPBACK);
    assertThat(connectionDns.lookups(TlsReceiver.HOSTNAME)).isEqualTo(1);
  }

  @Test
  void givenCertificateForOtherHost_whenSend_thenTlsFailurePermanentAndNoRequestLineReceived() {
    // Given
    try (TlsReceiver otherHost =
        TlsReceiver.start(TestCertificates.otherKeyStore(), TestCertificates.keyStorePassword())) {
      String url = "https://" + TlsReceiver.HOSTNAME + ":" + otherHost.port() + HOOK_PATH;

      // When
      Throwable thrown = catchThrowable(() -> transport.send(url, BODY, SIGNING_HEADERS));

      // Then
      assertThat(thrown)
          .isInstanceOfSatisfying(
              TransportException.class,
              failure -> {
                assertThat(failure.failureCategory()).isEqualTo("TLS_FAILURE");
                assertThat(failure.isPermanent()).isTrue();
              });
      // With a verifier configured, HttpClient also enables JSSE endpoint identification, which
      // rejects the certificate during the handshake, before HttpClient's own verifier runs. The
      // other.test certificate is trusted, so the rejection names the expected host, not trust.
      assertThat(causes(thrown))
          .anySatisfy(cause -> assertThat(cause).isInstanceOf(SSLHandshakeException.class))
          .anySatisfy(cause ->
              assertThat(cause)
                  .isInstanceOf(CertificateException.class)
                  .hasMessageContaining(TlsReceiver.HOSTNAME));
      assertThat(otherHost.handshakeServerNames()).containsExactly(TlsReceiver.HOSTNAME);
      assertThat(otherHost.requests()).isEmpty();
    }
  }

  @Test
  void givenUntrustedIssuer_whenSend_thenTlsFailurePermanent() {
    // Given: no SSL bundle, so the JDK default trust store, which never contains the per-run
    // receiver certificate (the production configuration).
    SsrfSafeWebhookTransport defaultTrust = transport(properties(null));

    // When
    Throwable thrown =
        catchThrowable(
            () -> defaultTrust.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));

    // Then
    assertThat(thrown)
        .isInstanceOfSatisfying(
            TransportException.class,
            failure -> {
              assertThat(failure.failureCategory()).isEqualTo("TLS_FAILURE");
              assertThat(failure.isPermanent()).isTrue();
            });
    assertThat(causes(thrown))
        .anySatisfy(cause -> assertThat(cause).isInstanceOf(CertificateException.class));
    assertThat(receiver.requests()).isEmpty();
  }

  // ==================== REQUEST TARGET TESTS ====================

  @Test
  void givenPercentEncodedReservedCharacters_whenSend_thenRequestTargetIsSentVerbatim()
      throws Exception {
    // Given
    String target = "/tenants/acme%2Fprod/hook?token=a%26b%3Dc&q=100%25";
    receiver.script().enqueue(ScriptedResponse.status(200));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(target), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(200);
    RecordedRequest request = singleRequest();
    assertThat(request.requestTarget()).isEqualTo(target);
    assertThat(request.rawPath()).isEqualTo("/tenants/acme%2Fprod/hook");
    assertThat(request.rawQuery()).isEqualTo("token=a%26b%3Dc&q=100%25");
  }

  @Test
  void givenEncodedSpaceInPath_whenSend_thenDeliveredInsteadOfTransportFailure() throws Exception {
    // Given
    String target = "/path%20with%20space/hook";
    receiver.script().enqueue(ScriptedResponse.status(200));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(target), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(singleRequest().requestTarget()).isEqualTo(target);
  }

  @Test
  void givenEmptyPath_whenSend_thenRequestTargetIsSlash() throws Exception {
    // Given
    String url = receiver.baseUrl();

    // When
    TransportResult result = transport.send(url, BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(singleRequest().requestTarget()).isEqualTo("/");
  }

  @Test
  void givenPathStartingWithDoubleSlash_whenSend_thenRequestTargetIsSentVerbatim()
      throws Exception {
    // Given: as a relative URI reference "//double/hook" would parse as authority "double".
    // Since JDK 25.0.5 com.sun.net.httpserver answers such a target with 400 before any handler
    // runs, so this test reads the raw request line from a plain TLS socket instead.
    String target = "//double/hook";
    try (RawTlsServer server = RawTlsServer.start()) {
      SsrfSafeWebhookTransport rawTransport =
          transport(
              properties(TEST_SSL_BUNDLE),
              new AdditionalPortPolicy(addressPolicy, server.port()),
              registrationDns,
              connectionDns);
      String url = "https://" + TlsReceiver.HOSTNAME + ":" + server.port() + target;

      // When
      TransportResult result = rawTransport.send(url, BODY, SIGNING_HEADERS);

      // Then
      assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
      assertThat(server.requestLines()).containsExactly("POST " + target + " HTTP/1.1");
    }
  }

  // ==================== TIMING TESTS ====================

  @Test
  void
      givenReceiverDelaysThreeHundredMs_whenSend_thenDurationReflectsTimeToHeadersAndSentAtPrecedesReceipt()
          throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.ok().withHeaderDelay(Duration.ofMillis(300)));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.durationMs()).isNotNull().isGreaterThanOrEqualTo(250L);
    assertThat(result.sentAt()).isBeforeOrEqualTo(singleRequest().receivedAt());
  }

  // ==================== STATUS CLASSIFICATION TESTS ====================

  @ParameterizedTest(name = "HTTP {0} -> {1} / {2}")
  @CsvSource({
    "200, SUCCEEDED,",
    "204, SUCCEEDED,",
    "302, PERMANENT_FAILURE, HTTP_3XX",
    "404, PERMANENT_FAILURE, HTTP_4XX",
    "408, RETRYABLE_FAILURE, HTTP_408",
    "429, RETRYABLE_FAILURE, HTTP_429",
    "503, RETRYABLE_FAILURE, HTTP_5XX"
  })
  void givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch(
      int status, AttemptOutcome expectedOutcome, String expectedErrorCode) throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(status));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(status);
    assertThat(result.outcome()).isEqualTo(expectedOutcome);
    assertThat(result.errorCode()).isEqualTo(expectedErrorCode);
    // DeliveryStore.checkError accepts only null or [A-Z0-9_]{1,80}.
    assertThat(result.errorCode())
        .satisfiesAnyOf(
            code -> assertThat(code).isNull(), code -> assertThat(code).matches("[A-Z0-9_]{1,80}"));
  }

  @Test
  void givenRedirectResponse_whenSend_thenNotFollowed() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.redirect(receiver.deliveryUrl("/second")));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(302);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.PERMANENT_FAILURE);
    assertThat(receiver.requests())
        .singleElement()
        .satisfies(request -> assertThat(request.requestTarget()).isEqualTo(HOOK_PATH));
  }

  // ==================== RETRY-AFTER TESTS ====================

  @Test
  void givenRetryAfterSecondsAfterSlowHeaders_whenSend_thenRetryAtCountsFromResponseReceipt()
      throws Exception {
    // Given: the receiver answers 503 with Retry-After: 120 only after a 2 s header delay
    Duration headerDelay = Duration.ofSeconds(2);
    receiver.script().enqueue(ScriptedResponse.retryAfterSeconds(120).withHeaderDelay(headerDelay));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then: delay-seconds count from when the response was received (RFC 9110 section 10.2.3),
    // not from when the request was sent, so the hint is not shortened by the request's duration
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.durationMs()).isGreaterThanOrEqualTo(headerDelay.toMillis());
    assertThat(result.retryAt())
        .isBetween(
            result.sentAt().plusSeconds(120).plus(headerDelay),
            result.sentAt().plusSeconds(120).plusMillis(result.durationMs() + 1000));
  }

  @Test
  void givenRetryAfterHttpDate_whenSend_thenRetryAtParsed() throws Exception {
    // Given: a date inside the transport's 24-hour sanity bound (HTTP dates have whole seconds).
    Instant retryAt = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
    String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(retryAt.atOffset(ZoneOffset.UTC));
    receiver.script().enqueue(ScriptedResponse.status(503).withHeader("Retry-After", httpDate));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.retryAt()).isEqualTo(retryAt);
  }

  @Test
  void givenRetryAfterGarbage_whenSend_thenRetryAtNull() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(503).withHeader("Retry-After", "soon"));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.retryAt()).isNull();
  }

  @Test
  void givenRetryAfterLongMaxOn429_whenSend_thenStatus429AndRetryAtClampedTo24Hours()
      throws Exception {
    // Given
    receiver
        .script()
        .enqueue(
            ScriptedResponse.status(429).withHeader("Retry-After", String.valueOf(Long.MAX_VALUE)));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(429);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.errorCode()).isEqualTo("HTTP_429");
    assertThat(result.retryAt())
        .isBetween(
            result.sentAt().plus(Duration.ofHours(24)),
            result.sentAt().plus(Duration.ofHours(24)).plusMillis(result.durationMs() + 1000));
  }

  @Test
  void givenRetryAfterTwentyDigitsOn503_whenSend_thenStatus503AndNoRetryAt() throws Exception {
    // Given
    receiver
        .script()
        .enqueue(ScriptedResponse.status(503).withHeader("Retry-After", "12345678901234567890"));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(503);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.errorCode()).isEqualTo("HTTP_5XX");
    assertThat(result.retryAt()).isNull();
  }

  @Test
  void givenRetryAfterPastHttpDateOn503_whenSend_thenNoRetryAt() throws Exception {
    // Given
    String pastDate =
        DateTimeFormatter.RFC_1123_DATE_TIME.format(
            Instant.now().minus(Duration.ofDays(1)).atOffset(ZoneOffset.UTC));
    receiver.script().enqueue(ScriptedResponse.status(503).withHeader("Retry-After", pastDate));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(503);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
    assertThat(result.errorCode()).isEqualTo("HTTP_5XX");
    assertThat(result.retryAt()).isNull();
  }

  @Test
  void givenRetryAfterOn200_whenSend_thenIgnored() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(200).withHeader("Retry-After", "120"));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.errorCode()).isNull();
    assertThat(result.retryAt()).isNull();
  }

  @ParameterizedTest(name = "HTTP {0}, chunked {1} -> Retry-After honoured: {2}")
  @CsvSource({
    "408, false, true",
    "429, false, true",
    "503, false, true",
    "503, true, true",
    "404, false, false"
  })
  void givenRetryAfterAndABodyCutShort_whenSend_thenTheFailedReadKeepsTheHintOfARetriedStatus(
      int status, boolean chunked, boolean retryAtSet) throws Exception {
    // Given: the status line and headers with Retry-After: 120 arrive in full, then the receiver
    // closes the connection 7 bytes into a body that announced 64
    String framing =
        chunked ? "Transfer-Encoding: chunked\r\n\r\n40\r\n" : "Content-Length: 64\r\n\r\n";
    String response =
        "HTTP/1.1 " + status + " Scripted\r\nRetry-After: 120\r\n" + framing + "partial";
    try (RawTlsServer server = RawTlsServer.answering(response)) {

      // When
      TransportResult result = rawTransport(server).send(rawUrl(server), BODY, SIGNING_HEADERS);

      // Then: the read failure keeps the status-derived outcome and, for a retried status, the
      // Retry-After already read, counted from the receipt of the headers
      assertThat(result.statusCode()).isEqualTo(status);
      assertThat(result.outcome()).isEqualTo(TransportResult.outcomeOf(status));
      assertThat(result.errorCode()).isEqualTo(TransportResult.RESPONSE_READ_FAILED);
      assertThat(result.body()).isNull();
      if (retryAtSet) {
        assertThat(result.retryAt())
            .isBetween(
                result.sentAt().plusSeconds(120),
                result.sentAt().plusSeconds(120).plusMillis(result.durationMs() + 1000));
      } else {
        assertThat(result.retryAt()).isNull();
      }
    }
  }

  // ==================== RESPONSE BODY TESTS ====================

  @Test
  void givenOversizedBody_whenSend_thenBodyTruncatedToCapAndStatusPreserved() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.oversized(20_000));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.body()).isEqualTo("x".repeat(8192) + " [truncated]");
  }

  @ParameterizedTest(name = "{0} body bytes, chunked {1} -> cut at the cap: {2}")
  @CsvSource({
    "8191, false, false",
    "8192, false, false",
    "8193, false, true",
    "8191, true, false",
    "8192, true, false",
    "8193, true, true"
  })
  void givenBodyAroundTheCap_whenSend_thenOnlyABodyBeyondTheCapIsCut(
      int bodyBytes, boolean chunked, boolean cut) throws Exception {
    // Given: a 200 whose body is just within, exactly at or just beyond the 8192-byte cap
    ScriptedResponse reply = ScriptedResponse.oversized(bodyBytes);
    receiver.script().enqueue(chunked ? reply.withChunkedTransferEncoding() : reply);

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then: the status decides, and a body is kept whole up to the cap and cut only beyond it
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.errorCode()).isNull();
    assertThat(result.body())
        .isEqualTo(cut ? "x".repeat(8192) + " [truncated]" : "x".repeat(bodyBytes));
  }

  // ==================== CONTENT CODING TESTS ====================

  @ParameterizedTest(name = "HTTP {0}, Content-Encoding {1}, {2} body -> {3} / {4}")
  @CsvSource({
    "200, gzip, GZIP, SUCCEEDED,",
    "200, deflate, DEFLATE, SUCCEEDED,",
    "200, gzip, PLAIN, SUCCEEDED,",
    "200, br, PLAIN, SUCCEEDED,",
    "404, gzip, GZIP, PERMANENT_FAILURE, HTTP_4XX",
    "503, br, PLAIN, RETRYABLE_FAILURE, HTTP_5XX"
  })
  void givenEncodedResponseBody_whenSend_thenBodyIsNotDecodedAndTheStatusDecidesTheOutcome(
      int status,
      String contentEncoding,
      EncodedBody encodedBody,
      AttemptOutcome expectedOutcome,
      String expectedErrorCode)
      throws Exception {
    // Given: an encoded body the request never asked for; decoded, the gzip and deflate bodies
    // would be far longer than the cap
    byte[] wireBody = encodedBody.bytes();
    receiver
        .script()
        .enqueue(
            ScriptedResponse.status(status)
                .withHeader("Content-Encoding", contentEncoding)
                .withBody(wireBody));

    // When
    TransportResult result = transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then: the status alone decides the outcome, and the body is the bytes as received
    assertThat(result.statusCode()).isEqualTo(status);
    assertThat(result.outcome()).isEqualTo(expectedOutcome);
    assertThat(result.errorCode()).isEqualTo(expectedErrorCode);
    assertThat(result.body()).isEqualTo(new String(wireBody, StandardCharsets.UTF_8));
  }

  // ==================== RESPONSE HEADER LIMIT TESTS ====================

  @ParameterizedTest(name = "{0} header fields -> refused: {1}")
  @CsvSource({"100, false", "101, true"})
  void givenResponseHeaderFieldCount_whenSend_thenOnlyMoreFieldsThanTheLimitFailTheAttempt(
      int fieldCount, boolean refused) throws Exception {
    // Given: a 200 whose header block has exactly fieldCount fields
    StringBuilder head = new StringBuilder("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n");
    for (int field = 2; field <= fieldCount; field++) {
      head.append("X-Field-").append(field).append(": ").append(field).append("\r\n");
    }
    String response = head.append("\r\n").toString();

    // When / Then
    assertResponseRefusedAsMalformed(response, refused);
  }

  @ParameterizedTest(name = "{0} line of {1} bytes -> refused: {2}")
  @CsvSource({
    "header, 8192, false",
    "header, 8193, true",
    "status, 8192, false",
    "status, 8193, true"
  })
  void givenResponseLineLength_whenSend_thenOnlyALineLongerThanTheLimitFailsTheAttempt(
      String line, int lineBytes, boolean refused) throws Exception {
    // Given: a 200 whose header line or status line (its reason phrase) is lineBytes long,
    // without its CRLF
    String response =
        "header".equals(line)
            ? "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-Long: "
                + "a".repeat(lineBytes - "X-Long: ".length())
                + "\r\n\r\n"
            : "HTTP/1.1 200 "
                + "a".repeat(lineBytes - "HTTP/1.1 200 ".length())
                + "\r\nContent-Length: 0\r\n\r\n";

    // When / Then
    assertResponseRefusedAsMalformed(response, refused);
  }

  @ParameterizedTest(name = "chunked 503, {0} of {1} -> body read fails: {2}")
  @CsvSource({
    "chunk-size line bytes, 8192, false",
    "chunk-size line bytes, 8193, true",
    "trailer fields, 100, false",
    "trailer fields, 101, true"
  })
  void givenChunkedBodyAroundTheHeadLimits_whenSend_thenOnlyABodyBeyondThemFailsTheRead(
      String part, int size, boolean refused) throws Exception {
    // Given: a 503 with Retry-After: 120 whose head is within the limits, then a chunked body whose
    // chunk-size line (a chunk extension pads it) has size bytes before its CRLF, or whose trailer
    // section has size fields; the head limits apply to a chunked body too, after the head was read
    StringBuilder body = new StringBuilder();
    if ("chunk-size line bytes".equals(part)) {
      body.append("5;").append("x".repeat(size - "5;".length())).append("\r\nhello\r\n0\r\n\r\n");
    } else {
      body.append("5\r\nhello\r\n0\r\n");
      for (int field = 1; field <= size; field++) {
        body.append("X-Trailer-").append(field).append(": ").append(field).append("\r\n");
      }
      body.append("\r\n");
    }
    String response =
        "HTTP/1.1 503 Scripted\r\nRetry-After: 120\r\nTransfer-Encoding: chunked\r\n\r\n" + body;
    try (RawTlsServer server = RawTlsServer.answering(response)) {

      // When
      TransportResult result = rawTransport(server).send(rawUrl(server), BODY, SIGNING_HEADERS);

      // Then: the head was accepted, so the status decides the outcome and the Retry-After of the
      // head is kept; only a body beyond the limits fails its read
      assertThat(result.statusCode()).isEqualTo(503);
      assertThat(result.outcome()).isEqualTo(AttemptOutcome.RETRYABLE_FAILURE);
      assertThat(result.errorCode())
          .isEqualTo(refused ? TransportResult.RESPONSE_READ_FAILED : TransportResult.HTTP_5XX);
      assertThat(result.body()).isEqualTo(refused ? null : "hello");
      assertThat(result.retryAt())
          .isBetween(
              result.sentAt().plusSeconds(120),
              result.sentAt().plusSeconds(120).plusMillis(result.durationMs() + 1000));
    }
  }

  // ==================== HEADER POLICY TESTS ====================

  @Test
  void givenSignedDelivery_whenSend_thenRequestCarriesOnlyTheDocumentedHeaders() throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(200));

    // When
    transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS);

    // Then: no Accept-Encoding, because the client decodes no content coding; the rest are the
    // three signing headers and the headers ADR-026 lists
    RecordedRequest request = singleRequest();
    assertThat(request.headers()).doesNotContainKey("Accept-Encoding");
    assertThat(request.headers().keySet())
        .containsExactlyInAnyOrder(
            "host",
            "content-length",
            "content-type",
            "connection",
            "user-agent",
            "webhook-id",
            "webhook-timestamp",
            "webhook-signature");
    // Then: the fixed User-Agent names neither the HTTP library nor the JDK, and the request
    // announces that the connection closes after the response, because none is ever reused
    // (RFC 9112 section 9.6), instead of asking to keep it alive
    assertThat(request.headers().get("user-agent"))
        .singleElement()
        .isEqualTo(SsrfSafeWebhookTransport.USER_AGENT)
        .isEqualTo(Brand.PRODUCT_NAME + "-Webhooks/1")
        .asString()
        .doesNotContainIgnoringCase("java")
        .doesNotContainIgnoringCase("apache")
        .doesNotContainIgnoringCase("httpclient");
    assertThat(request.headers().get("connection")).containsExactly("close");
    assertThat(request.headers()).doesNotContainKey("keep-alive");
  }

  @ParameterizedTest
  @ValueSource(strings = {"Host", "HOST", "authorization", "Content-Length"})
  void givenReservedHeaderInAnyCase_whenSend_thenRejectedBeforeConnecting(String headerName) {
    // Given
    Map<String, String> headers = Map.of(headerName, "attacker-controlled");

    // When / Then
    assertThatThrownBy(() -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, headers))
        .isInstanceOf(TransportException.class)
        .hasMessageContaining("Reserved header is not allowed: " + headerName);
    assertThat(receiver.handshakeServerNames()).isEmpty();
    assertThat(receiver.requests()).isEmpty();
  }

  // ==================== HANDSHAKE TIMEOUT TESTS ====================

  @Test
  void givenSlowTlsHandshake_whenSend_thenFailsWithinHandshakeTimeout() throws Exception {
    // Given: a TCP listener that accepts and never answers the ClientHello.
    try (SilentTcpServer stall = SilentTcpServer.start()) {
      StaticDnsResolver stallDns =
          new StaticDnsResolver(Map.of("stall.test", List.of(IPV4_LOOPBACK)));
      SsrfAddressPolicy stallPolicy = new AdditionalPortPolicy(addressPolicy, stall.port());
      SsrfSafeWebhookTransport stallTransport =
          transport(
              properties(TEST_SSL_BUNDLE, HANDSHAKE_TIMEOUT), stallPolicy, stallDns, stallDns);
      String url = "https://stall.test:" + stall.port() + HOOK_PATH;

      // When
      long start = System.nanoTime();
      Throwable thrown = catchThrowable(() -> stallTransport.send(url, BODY, SIGNING_HEADERS));
      Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

      // Then
      assertThat(thrown)
          .isInstanceOfSatisfying(
              TransportException.class,
              failure -> {
                assertThat(failure.failureCategory()).isEqualTo("TIMEOUT");
                assertThat(failure.isPermanent()).isFalse();
              });
      assertThat(causes(thrown))
          .anySatisfy(cause -> assertThat(cause).isInstanceOf(SocketTimeoutException.class));
      // The handshake timeout fired (not an immediate error) and bounded the attempt.
      assertThat(elapsed)
          .isBetween(HANDSHAKE_TIMEOUT.minusMillis(100), HANDSHAKE_TIMEOUT.plusSeconds(1));
      Poll.until(
          AWAIT,
          "stall server to accept the TCP connection",
          () -> stall.acceptedConnections() >= 1);
      assertThat(stall.acceptedConnections()).isEqualTo(1);
    }
  }

  // ==================== HELPERS ====================

  /**
   * Sends one delivery to a raw server answering {@code response}: a refused response fails the
   * attempt as a retryable {@code TRANSPORT_FAILURE} without a status, like any other malformed
   * response; an accepted one is delivered.
   */
  private void assertResponseRefusedAsMalformed(String response, boolean refused) throws Exception {
    try (RawTlsServer server = RawTlsServer.answering(response)) {
      SsrfSafeWebhookTransport rawTransport = rawTransport(server);
      String url = rawUrl(server);

      if (refused) {
        Throwable thrown = catchThrowable(() -> rawTransport.send(url, BODY, SIGNING_HEADERS));
        assertThat(thrown)
            .isInstanceOfSatisfying(
                TransportException.class,
                failure -> {
                  assertThat(failure.failureCategory()).isEqualTo("TRANSPORT_FAILURE");
                  assertThat(failure.isPermanent()).isFalse();
                });
        assertThat(causes(thrown))
            .anySatisfy(cause -> assertThat(cause).isInstanceOf(MessageConstraintException.class));
      } else {
        TransportResult result = rawTransport.send(url, BODY, SIGNING_HEADERS);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
        assertThat(result.errorCode()).isNull();
      }
      assertThat(server.requestLines()).containsExactly("POST " + HOOK_PATH + " HTTP/1.1");
    }
  }

  /** A transport that may also connect to {@code server}'s port. */
  private SsrfSafeWebhookTransport rawTransport(RawTlsServer server) {
    return transport(
        properties(TEST_SSL_BUNDLE),
        new AdditionalPortPolicy(addressPolicy, server.port()),
        registrationDns,
        connectionDns);
  }

  private static String rawUrl(RawTlsServer server) {
    return "https://" + TlsReceiver.HOSTNAME + ":" + server.port() + HOOK_PATH;
  }

  private RecordedRequest singleRequest() {
    List<RecordedRequest> requests = receiver.requests();
    assertThat(requests).hasSize(1);
    return requests.getFirst();
  }

  private SsrfSafeWebhookTransport transport(WebhookTransportProperties properties) {
    return transport(properties, addressPolicy, registrationDns, connectionDns);
  }

  private SsrfSafeWebhookTransport transport(
      WebhookTransportProperties properties,
      SsrfAddressPolicy policy,
      StaticDnsResolver validatorDns,
      StaticDnsResolver transportDns) {
    SsrfSafeWebhookTransport created =
        new SsrfSafeWebhookTransport(
            new DefaultSsrfUrlValidator(validatorDns, policy),
            transportDns,
            policy,
            properties,
            sslBundles);
    transports.add(created);
    return created;
  }

  private static WebhookTransportProperties properties(String sslBundle) {
    return properties(sslBundle, Duration.ofSeconds(3));
  }

  private static WebhookTransportProperties properties(
      String sslBundle, Duration handshakeTimeout) {
    return new WebhookTransportProperties(
        Duration.ofSeconds(3),
        Duration.ofSeconds(5),
        Duration.ofSeconds(15),
        8192,
        16,
        4,
        sslBundle,
        handshakeTimeout);
  }

  private static SslBundles webhookTestBundles() {
    JksSslStoreDetails trustStore =
        new JksSslStoreDetails(
            "PKCS12",
            null,
            TestCertificates.truststorePath().toUri().toString(),
            TestCertificates.truststorePassword());
    return new DefaultSslBundleRegistry(
        TEST_SSL_BUNDLE, SslBundle.of(new JksSslStoreBundle(null, trustStore)));
  }

  private static List<Throwable> causes(Throwable failure) {
    List<Throwable> chain = new ArrayList<>();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      chain.add(cause);
    }
    return chain;
  }

  /**
   * Response bodies of the content-coding tests. The gzip and deflate bodies encode 100,000 ASCII
   * {@code x} characters, which is far beyond the 8 KiB cap once decoded; the plain body is not
   * encoded at all, whatever its {@code Content-Encoding} says.
   */
  private enum EncodedBody {
    GZIP,
    DEFLATE,
    PLAIN;

    private static final byte[] DECODED = "x".repeat(100_000).getBytes(StandardCharsets.US_ASCII);

    byte[] bytes() {
      ByteArrayOutputStream encoded = new ByteArrayOutputStream();
      try {
        switch (this) {
          case GZIP -> {
            try (GZIPOutputStream gzip = new GZIPOutputStream(encoded)) {
              gzip.write(DECODED);
            }
          }
          case DEFLATE -> {
            try (DeflaterOutputStream deflate = new DeflaterOutputStream(encoded)) {
              deflate.write(DECODED);
            }
          }
          case PLAIN -> encoded.write("not encoded".getBytes(StandardCharsets.US_ASCII));
        }
      } catch (IOException exception) {
        throw new UncheckedIOException(exception);
      }
      return encoded.toByteArray();
    }
  }

  /** Test-only policy: the delegate's rules plus one extra allowed port. */
  private record AdditionalPortPolicy(SsrfAddressPolicy delegate, int extraPort)
      implements SsrfAddressPolicy {

    @Override
    public void validate(InetAddress address) {
      delegate.validate(address);
    }

    @Override
    public boolean isPortAllowed(int port) {
      return port == extraPort || delegate.isPortAllowed(port);
    }
  }

  /**
   * TLS listener on 127.0.0.1 presenting the receiver.test certificate that records each raw
   * request line and answers with fixed bytes, then closes the connection: by default {@code 200}
   * with an empty body. Unlike {@link TlsReceiver} it does not parse the request target, so targets
   * the JDK HTTP server rejects still reach the test, and it writes a response exactly as given, so
   * a test controls every header line and can end a body early.
   */
  private static final class RawTlsServer implements AutoCloseable {

    private static final int MAX_HEAD_BYTES = 16 * 1024;
    private static final String EMPTY_200 =
        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";

    private final SSLServerSocket serverSocket;
    private final byte[] response;
    private final List<String> requestLines = new CopyOnWriteArrayList<>();
    private final Thread acceptor;

    private RawTlsServer(SSLServerSocket serverSocket, byte[] response) {
      this.serverSocket = serverSocket;
      this.response = response;
      this.acceptor = Thread.ofVirtual().name("raw-tls-acceptor").start(this::acceptForever);
    }

    static RawTlsServer start() {
      return answering(EMPTY_200);
    }

    /** Answers every request with {@code rawResponse} (ISO-8859-1) and closes the connection. */
    static RawTlsServer answering(String rawResponse) {
      try {
        KeyManagerFactory keyManagers =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(TestCertificates.receiverKeyStore(), TestCertificates.keyStorePassword());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return new RawTlsServer(
            (SSLServerSocket)
                context.getServerSocketFactory().createServerSocket(0, 50, IPV4_LOOPBACK),
            rawResponse.getBytes(StandardCharsets.ISO_8859_1));
      } catch (IOException | GeneralSecurityException exception) {
        throw new IllegalStateException("Raw TLS server could not start", exception);
      }
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    List<String> requestLines() {
      return List.copyOf(requestLines);
    }

    private void acceptForever() {
      while (!serverSocket.isClosed()) {
        try (Socket socket = serverSocket.accept()) {
          serve(socket);
        } catch (IOException closedOrBroken) {
          // close() ends accept(); a broken client connection only ends that exchange.
        }
      }
    }

    private void serve(Socket socket) throws IOException {
      InputStream in = socket.getInputStream();
      String head = readHead(in);
      String[] lines = head.split("\r\n");
      requestLines.add(lines[0]);
      in.readNBytes(contentLength(lines));
      socket.getOutputStream().write(response);
      socket.getOutputStream().flush();
    }

    private static String readHead(InputStream in) throws IOException {
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      int matched = 0;
      byte[] terminator = {'\r', '\n', '\r', '\n'};
      while (matched < terminator.length && head.size() < MAX_HEAD_BYTES) {
        int next = in.read();
        if (next < 0) {
          throw new IOException("Connection closed before the end of the request head");
        }
        head.write(next);
        matched = next == terminator[matched] ? matched + 1 : (next == '\r' ? 1 : 0);
      }
      return head.toString(StandardCharsets.ISO_8859_1);
    }

    private static int contentLength(String[] headLines) {
      for (String line : headLines) {
        int colon = line.indexOf(':');
        if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
          return Integer.parseInt(line.substring(colon + 1).trim());
        }
      }
      return 0;
    }

    @Override
    public void close() throws IOException {
      serverSocket.close();
      try {
        acceptor.join(Duration.ofSeconds(5));
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Plain TCP listener on 127.0.0.1 that accepts connections and never writes a byte. */
  private static final class SilentTcpServer implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final List<Socket> accepted = new CopyOnWriteArrayList<>();
    private final Thread acceptor;

    private SilentTcpServer(ServerSocket serverSocket) {
      this.serverSocket = serverSocket;
      this.acceptor = Thread.ofVirtual().name("silent-tcp-acceptor").start(this::acceptForever);
    }

    static SilentTcpServer start() {
      try {
        return new SilentTcpServer(new ServerSocket(0, 50, IPV4_LOOPBACK));
      } catch (IOException exception) {
        throw new UncheckedIOException("Silent TCP server could not bind", exception);
      }
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int acceptedConnections() {
      return accepted.size();
    }

    private void acceptForever() {
      try {
        while (!serverSocket.isClosed()) {
          accepted.add(serverSocket.accept());
        }
      } catch (IOException closed) {
        // close() closes the listener, which ends accept().
      }
    }

    @Override
    public void close() throws IOException {
      serverSocket.close();
      for (Socket socket : accepted) {
        socket.close();
      }
      try {
        acceptor.join(Duration.ofSeconds(5));
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
