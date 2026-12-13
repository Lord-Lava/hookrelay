package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.notification.application.EmailErrorCodes;
import com.hookrelay.notification.application.OutgoingEmail;
import com.hookrelay.notification.application.SendOutcome;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import com.hookrelay.testsupport.email.FakeResendServer;
import com.hookrelay.testsupport.email.FakeResendServer.Answer;
import com.hookrelay.testsupport.email.FakeResendServer.RecordedRequest;
import com.hookrelay.testsupport.tls.TestCertificates;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLProtocolException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;

/**
 * Tests of {@link ResendClient} and {@link ResendEmailSender} against {@link FakeResendServer} over
 * real loopback TLS ({@code docs/EMAIL_PLAN.md} Section 18, E1): headers, idempotency, timeouts,
 * the total deadline, redirects, bounded bodies and log hygiene.
 */
class ResendClientTest {

  /** A synthetic key the fake accepts; it opens nothing. */
  private static final String API_KEY = "re_synthetic_key_for_tests_only";

  private FakeResendServer resend;
  private ResendClient client;
  private ResendEmailSender sender;

  @BeforeEach
  void setUp() {
    resend = FakeResendServer.start(API_KEY);
    client = client(Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(4));
    sender = new ResendEmailSender(client);
  }

  @AfterEach
  void tearDown() throws IOException {
    client.close();
    resend.close();
  }

  // ==================== REQUEST ====================

  @Test
  void givenAccepted_whenSend_thenProviderIdReturnedAndHeadersSent() {
    // Given
    OutgoingEmail email = email();

    // When
    SendOutcome outcome = sender.send(email);

    // Then
    assertThat(outcome).isInstanceOf(SendOutcome.Accepted.class);
    assertThat(((SendOutcome.Accepted) outcome).providerMessageId())
        .isEqualTo(resend.mailbox().getFirst().id());
    RecordedRequest request = resend.requests().getFirst();
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.path()).isEqualTo("/emails");
    assertThat(request.header("authorization")).isEqualTo("Bearer " + API_KEY);
    assertThat(request.header("idempotency-key")).isEqualTo(email.idempotencyKey());
    assertThat(request.header("user-agent")).isEqualTo("HookRelay/test");
    assertThat(request.header("content-type")).startsWith("application/json");
  }

  @Test
  void givenSameKeyTwice_whenSend_thenOneMailboxEntrySameIdAndIdenticalBytes() {
    // Given
    OutgoingEmail email = email();

    // When
    SendOutcome first = sender.send(email);
    SendOutcome second = sender.send(email);

    // Then
    assertThat(second).isEqualTo(first);
    assertThat(resend.mailbox()).hasSize(1);
    List<RecordedRequest> requests = resend.requests();
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).body()).isEqualTo(requests.get(0).body());
    assertThat(requests.get(1).header("idempotency-key"))
        .isEqualTo(requests.get(0).header("idempotency-key"));
  }

  @Test
  void givenActiveTransaction_whenSend_thenIllegalStateAndNoRequest() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      // When / Then
      assertThatThrownBy(() -> sender.send(email()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("transaction");
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    assertThat(resend.requests()).isEmpty();
  }

  @Test
  void givenNoApiKey_whenSend_thenIllegalState() throws IOException {
    // Given
    try (ResendClient unconfigured =
        new ResendClient(
            new ResendProperties(resend.baseUrl(), null, null, null, null, null, null),
            "HookRelay/test",
            TestCertificates.clientSslContext())) {

      // When / Then
      assertThatThrownBy(() -> unconfigured.send(new byte[] {'{', '}'}, "key"))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  // ==================== ANSWERS ====================

  @Test
  void givenWrongKey_whenSend_thenProviderAuthFailure() throws IOException {
    // Given
    try (ResendClient wrong =
        new ResendClient(
            new ResendProperties(resend.baseUrl(), "re_other", null, null, null, null, null),
            "HookRelay/test",
            TestCertificates.clientSslContext())) {

      // When
      SendOutcome outcome = new ResendEmailSender(wrong).send(email());

      // Then
      assertThat(outcome).isEqualTo(new SendOutcome.ProviderAuthFailure(401));
    }
  }

  @Test
  void givenRateLimitedWithRetryAfter_whenSend_thenRateLimitedWithTheDelay() {
    // Given
    resend.script(Answer.error(429, "rate_limit_exceeded").withHeader("Retry-After", "3"));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.RateLimited(Duration.ofSeconds(3)));
  }

  @Test
  void givenDailyQuotaExceeded_whenSend_thenQuotaExhaustedForTheDay() {
    // Given
    resend.script(Answer.error(429, "daily_quota_exceeded"));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.QuotaExhausted(SendOutcome.QuotaWindow.DAY));
  }

  @Test
  void givenServerError_whenSend_thenCountedRetry() {
    // Given
    resend.script(Answer.error(503, "service_unavailable"));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.HTTP_5XX));
  }

  @Test
  void givenUnprocessable_whenSend_thenPermanentRejected() {
    // Given
    resend.script(Answer.error(422, "missing_required_field"));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Rejected(EmailErrorCodes.VALIDATION_REJECTED));
  }

  @Test
  void givenRedirect_whenSend_thenNotFollowedAndRetryable() {
    // Given
    resend.script(Answer.json(302, "{}").withHeader("Location", resend.baseUrl() + "/elsewhere"));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.HTTP_3XX));
    assertThat(resend.requests()).hasSize(1);
  }

  @Test
  void givenOversizedAcceptedBody_whenSend_thenAcceptedWithoutProviderId() {
    // Given
    resend.script(Answer.oversized(200, 70_000));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Accepted(null));
  }

  @Test
  void givenOversizedBodyStillStreaming_whenSend_thenRequestAbortedWithoutReadingTheRest()
      throws IOException {
    // Given: 70 KB at once, then a last byte withheld for 20 s; deadlines far beyond the test's
    // bound, so only the abort can end the request early
    resend.script(Answer.oversized(200, 70_000).stallingAfterBody(Duration.ofSeconds(20)));
    try (ResendClient patient =
        client(Duration.ofSeconds(1), Duration.ofSeconds(25), Duration.ofSeconds(30))) {
      ResendEmailSender oversized = new ResendEmailSender(patient);

      // When
      long started = System.nanoTime();
      SendOutcome outcome = oversized.send(email());
      Duration took = Duration.ofNanos(System.nanoTime() - started);

      // Then: accepted without an ID (status first), and closing did not wait for the rest
      assertThat(outcome).isEqualTo(new SendOutcome.Accepted(null));
      assertThat(took).isLessThan(Duration.ofSeconds(10));
    }
  }

  @Test
  void givenOversizedErrorBody_whenSend_thenClassifiedByStatus() {
    // Given
    resend.script(Answer.oversized(401, 70_000));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.ProviderAuthFailure(401));
  }

  // ==================== TIMEOUTS AND FAILURES ====================

  @Test
  void givenSlowHeaders_whenResponseTimeoutPasses_thenTimeoutRetryable() {
    // Given
    resend.script(Answer.ok("late").after(Duration.ofSeconds(3)));

    // When
    SendOutcome outcome = sender.send(email());

    // Then
    assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.TIMEOUT));
  }

  @Test
  void givenSlowDripBody_whenTotalDeadlinePasses_thenAbortedAndRetryable() throws IOException {
    // Given: every read is quick, the whole answer is not
    resend.script(Answer.error(500, "application_error").dripping(Duration.ofMillis(200)));
    long started = System.nanoTime();

    // When
    SendOutcome outcome = sender.send(email());

    // Then: the status line came, so the status decides; the deadline cut the body off
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
    assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.HTTP_5XX));
    assertThat(elapsedMillis).isLessThan(9_000);
    assertThat(client.scheduledDeadlines()).isZero();
  }

  @Test
  void givenHeldAnswer_whenDeadlineEqualsReadTimeout_thenTimedOutWithinTheBound()
      throws IOException {
    // Given
    resend.script(Answer.ok("late").after(Duration.ofSeconds(10)));
    long started = System.nanoTime();
    try (ResendClient bounded =
        client(Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(3))) {

      // When
      SendOutcome outcome = new ResendEmailSender(bounded).send(email());

      // Then
      assertThat(outcome)
          .isIn(
              new SendOutcome.Retryable(EmailErrorCodes.TOTAL_DEADLINE_EXCEEDED),
              new SendOutcome.Retryable(EmailErrorCodes.TIMEOUT));
      assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(8_000);
      assertThat(bounded.scheduledDeadlines()).isZero();
    }
  }

  /** Failures before the request is written versus after (core re-review N1). */
  static Stream<Arguments> unansweredFailures() {
    return Stream.of(
        Arguments.of(new ConnectException("refused"), ResendExchange.Failure.CONNECTION),
        Arguments.of(new UnknownHostException("api.resend.com"), ResendExchange.Failure.CONNECTION),
        Arguments.of(
            new ConnectTimeoutException("connect"), ResendExchange.Failure.CONNECT_TIMEOUT),
        Arguments.of(new SSLHandshakeException("handshake"), ResendExchange.Failure.TLS),
        Arguments.of(new SSLPeerUnverifiedException("peer"), ResendExchange.Failure.TLS),
        // A TLS failure after the handshake (a bad record, a closed session) may follow the write
        Arguments.of(new SSLException("Tag mismatch"), ResendExchange.Failure.CONNECTION_LOST),
        Arguments.of(
            new SSLProtocolException("unexpected record"), ResendExchange.Failure.CONNECTION_LOST),
        Arguments.of(new SocketTimeoutException("read"), ResendExchange.Failure.TIMEOUT),
        Arguments.of(
            new SocketException("Connection reset"), ResendExchange.Failure.CONNECTION_LOST),
        Arguments.of(new IOException("closed early"), ResendExchange.Failure.CONNECTION_LOST));
  }

  @ParameterizedTest
  @MethodSource("unansweredFailures")
  void givenAnUnansweredRequest_whenCategorized_thenOnlyAFailureBeforeTheWriteIsDefinitive(
      IOException cause, ResendExchange.Failure expected) {
    // When
    ResendExchange.Failure failure =
        ResendClient.category(new ResourceAccessException("I/O error", cause), false);

    // Then
    assertThat(failure).isEqualTo(expected);
  }

  @Test
  void givenTheDeadlineFired_whenCategorized_thenDeadlineWhateverTheCause() {
    // When / Then
    assertThat(
            ResendClient.category(new ResourceAccessException("x", new ConnectException()), true))
        .isEqualTo(ResendExchange.Failure.DEADLINE);
  }

  @Test
  void givenDroppedConnection_whenSend_thenConnectionFailureRetryable() {
    // Given
    resend.script(Answer.drop());

    // When
    SendOutcome outcome = sender.send(email());

    // Then: a transient failure whose outcome is unknown (the request had been written)
    assertThat(outcome).isInstanceOf(SendOutcome.Retryable.class);
    assertThat(EmailErrorCodes.TRANSIENT).contains(outcome.errorCode());
    assertThat(EmailErrorCodes.OUTCOME_UNKNOWN).contains(outcome.errorCode());
  }

  @Test
  void givenUntrustedCertificate_whenSend_thenTlsFailure() throws Exception {
    // Given: the JVM's default trust does not include the test certificates
    try (ResendClient untrusting =
        new ResendClient(
            new ResendProperties(resend.baseUrl(), API_KEY, null, null, null, null, null),
            "HookRelay/test")) {

      // When
      SendOutcome outcome = new ResendEmailSender(untrusting).send(email());

      // Then
      assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.TLS_FAILURE));
      assertThat(resend.requests()).isEmpty();
    }
  }

  @Test
  void givenNothingListening_whenSend_thenConnectionFailure() throws IOException {
    // Given
    String closedBaseUrl = resend.baseUrl();
    resend.close();
    try (ResendClient toNowhere =
        new ResendClient(
            new ResendProperties(closedBaseUrl, API_KEY, null, null, null, null, null),
            "HookRelay/test",
            TestCertificates.clientSslContext())) {

      // When
      SendOutcome outcome = new ResendEmailSender(toNowhere).send(email());

      // Then
      assertThat(outcome).isEqualTo(new SendOutcome.Retryable(EmailErrorCodes.CONNECTION_FAILED));
    }
  }

  // ==================== LOG HYGIENE ====================

  @Test
  void givenDebugLogging_whenSend_thenNoKeyOrAddressLogged() {
    // Given: the application's loggers at DEBUG (HttpClient's own header loggers stay off; the
    // production guard refuses DEBUG for them, CFG-07)
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger application = context.getLogger("com.hookrelay");
    Level previous = application.getLevel();
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.setContext(context);
    appender.start();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    root.addAppender(appender);
    application.setLevel(Level.DEBUG);
    try {
      // When
      sender.send(email());
      resend.script(Answer.error(401, "validation_error"));
      sender.send(email());
    } finally {
      application.setLevel(previous);
      root.detachAppender(appender);
    }

    // Then
    assertThat(appender.list)
        .allSatisfy(event -> {
          String line = event.getFormattedMessage();
          assertThat(line).doesNotContain(API_KEY).doesNotContain("invitee@example.com");
        });
  }

  // ==================== HELPERS ====================

  private ResendClient client(Duration connect, Duration response, Duration total) {
    return new ResendClient(
        new ResendProperties(resend.baseUrl(), API_KEY, connect, response, total, null, null),
        "HookRelay/test",
        TestCertificates.clientSslContext());
  }

  private static OutgoingEmail email() {
    return new OutgoingEmail(
        UUID.fromString("7a1c2e9e-3b0d-4e51-9a7f-1d2c3b4a5e6f"),
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            null,
            "invitee@example.com",
            "HookRelay: You're invited to join Acme",
            "Hello",
            "<p>Hello</p>",
            List.of(new EmailTag("kind", "invitation"))));
  }
}
