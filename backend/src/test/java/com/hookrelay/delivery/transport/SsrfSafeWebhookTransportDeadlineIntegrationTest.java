package com.hookrelay.delivery.transport;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.security.ssrf.DefaultSsrfUrlValidator;
import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TestCertificates;
import com.hookrelay.testsupport.tls.TlsReceiver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;

/**
 * Mock-free proof that {@code totalTimeout} bounds a whole webhook attempt (audit H-04).
 *
 * <p>The transport is built through its public constructor, so a real Apache HttpClient talks real
 * TLS to the in-process {@link TlsReceiver}. Per-read timeouts cannot stop a receiver that answers
 * slowly but steadily; only the transport's deadline watchdog can. Every {@code send} runs on a
 * separate daemon thread with a bounded wait, so a missing deadline fails the test at the bound
 * instead of hanging it; closing the receiver afterwards releases the blocked read.
 */
class SsrfSafeWebhookTransportDeadlineIntegrationTest {

  private static final String TEST_SSL_BUNDLE = "webhook-test";
  private static final String HOOK_PATH = "/deadline";
  private static final Duration GRACE = Duration.ofSeconds(1);

  /** Bound of an attempt that stops reading at the cap: far below the 10 s total deadline. */
  private static final Duration CAP_BOUND = Duration.ofSeconds(3);

  private static final byte[] BODY =
      "{\"type\":\"invoice.paid\",\"amount\":\"49.99\"}".getBytes(StandardCharsets.UTF_8);
  private static final Map<String, String> SIGNING_HEADERS =
      Map.of(
          "webhook-id", "msg_r31DeadlineTest",
          "webhook-timestamp", "1795000000",
          "webhook-signature", "v1,c3ludGhldGljLXRlc3Qtc2lnbmF0dXJl");

  private final SsrfAddressPolicy addressPolicy =
      new LoopbackReceiverAddressPolicy(new PublicInternetAddressPolicy());
  private final StaticDnsResolver dns = StaticDnsResolver.loopbackReceivers();
  private final SslBundles sslBundles = webhookTestBundles();
  private final List<SsrfSafeWebhookTransport> transports = new ArrayList<>();

  private TlsReceiver receiver;

  @BeforeEach
  void startReceiver() {
    receiver = TlsReceiver.start();
  }

  @AfterEach
  void stopReceiver() {
    // Closing the receiver first wakes delayed handlers, so a send that outlived its bound ends.
    receiver.close();
    transports.forEach(SsrfSafeWebhookTransport::destroy);
  }

  // ==================== TOTAL DEADLINE TESTS ====================

  @Test
  void givenSlowDripBody_whenSend_thenAbortedWithinTotalTimeoutPlusGrace() throws Exception {
    // Given: 200 headers at once, then one body byte every 2 s; each read finishes within the 5 s
    // response timeout, so only the 3 s total deadline can end the attempt.
    Duration totalTimeout = Duration.ofSeconds(3);
    byte[] dripBody = new byte[64];
    Arrays.fill(dripBody, (byte) 'x');
    receiver.script().enqueue(ScriptedResponse.slowDrip(dripBody, 1, Duration.ofSeconds(2)));
    SsrfSafeWebhookTransport transport = transport(Duration.ofSeconds(5), totalTimeout);

    // When
    long start = System.nanoTime();
    TransportResult result =
        within(
            totalTimeout.plus(GRACE),
            () -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then: the receiver acknowledged with 200, so the status-derived outcome stands
    assertThat(elapsed)
        .isGreaterThanOrEqualTo(totalTimeout.minusMillis(100))
        .isLessThanOrEqualTo(totalTimeout.plus(GRACE));
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.errorCode()).isEqualTo("TOTAL_DEADLINE_EXCEEDED");
    assertThat(result.body()).isNull();
    assertThat(result.durationMs())
        .isNotNull()
        .isGreaterThanOrEqualTo(totalTimeout.minusMillis(100).toMillis());
    assertThat(receiver.requests()).hasSize(1);
  }

  @ParameterizedTest(name = "HTTP {0} -> {1}, Retry-After honoured: {2}")
  @CsvSource({"503, RETRYABLE_FAILURE, true", "200, SUCCEEDED, false"})
  void givenRetryAfterAndASlowDripBody_whenTheDeadlinePasses_thenTheHeadersRetryHintIsKept(
      int status, AttemptOutcome expectedOutcome, boolean retryAtSet) throws Exception {
    // Given: the status line and headers, with Retry-After: 120, at once, then one body byte
    // every 2 s, so the 3 s total deadline passes while the body is read
    Duration totalTimeout = Duration.ofSeconds(3);
    byte[] dripBody = new byte[64];
    Arrays.fill(dripBody, (byte) 'x');
    receiver
        .script()
        .enqueue(
            ScriptedResponse.slowDrip(dripBody, 1, Duration.ofSeconds(2))
                .withStatus(status)
                .withHeader("Retry-After", "120"));
    SsrfSafeWebhookTransport transport = transport(Duration.ofSeconds(5), totalTimeout);

    // When
    TransportResult result =
        within(
            totalTimeout.plus(GRACE),
            () -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));

    // Then: the status decides the outcome, and a retried status keeps the Retry-After of its
    // headers, counted from their receipt, which came before the deadline
    assertThat(result.statusCode()).isEqualTo(status);
    assertThat(result.outcome()).isEqualTo(expectedOutcome);
    assertThat(result.errorCode()).isEqualTo("TOTAL_DEADLINE_EXCEEDED");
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

  @ParameterizedTest(name = "responseTimeout={0}s totalTimeout={1}s -> {2}")
  @CsvSource({"1, 3, TIMEOUT", "5, 2, TOTAL_DEADLINE_EXCEEDED"})
  void givenHeadersNeverSent_whenSend_thenTotalDeadlineOrResponseTimeoutBoundsAttempt(
      long responseTimeoutSeconds, long totalTimeoutSeconds, String expectedCategory)
      throws Exception {
    // Given: TCP and TLS succeed, the request is read, and no status line ever follows
    receiver.script().enqueue(ScriptedResponse.status(200).withHeaderDelay(Duration.ofMinutes(5)));
    Duration responseTimeout = Duration.ofSeconds(responseTimeoutSeconds);
    Duration totalTimeout = Duration.ofSeconds(totalTimeoutSeconds);
    Duration bound = min(responseTimeout, totalTimeout).plus(GRACE);
    SsrfSafeWebhookTransport transport = transport(responseTimeout, totalTimeout);

    // When
    long start = System.nanoTime();
    Throwable thrown =
        failureWithin(
            bound, () -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then: whichever bound is shorter ends the attempt with a retryable failure
    assertThat(thrown)
        .isInstanceOfSatisfying(
            TransportException.class,
            failure -> {
              assertThat(failure.failureCategory()).isEqualTo(expectedCategory);
              assertThat(failure.isPermanent()).isFalse();
            });
    assertThat(elapsed).isLessThanOrEqualTo(bound);
    assertThat(receiver.requests()).hasSize(1);
  }

  @Test
  void givenFastResponse_whenSend_thenWatchdogCancelledAndNoAbortRecorded() throws Exception {
    // Given: the production client, decorated only to keep a reference to the request it ran
    receiver.script().enqueue(ScriptedResponse.status(200));
    WebhookTransportProperties properties =
        properties(Duration.ofSeconds(5), Duration.ofSeconds(3));
    RequestRecordingClient client =
        new RequestRecordingClient(
            SsrfSafeWebhookTransport.buildHttpClient(
                properties, sslBundles.getBundle(TEST_SSL_BUNDLE).createSslContext()));
    SsrfSafeWebhookTransport transport =
        new SsrfSafeWebhookTransport(
            client,
            new DefaultSsrfUrlValidator(dns, addressPolicy),
            dns,
            addressPolicy,
            properties);
    transports.add(transport);

    // When
    TransportResult result =
        within(
            Duration.ofSeconds(3),
            () -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));

    // Then: the schedule was cancelled with the attempt and never fired
    assertThat(result.statusCode()).isEqualTo(200);
    assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
    assertThat(result.errorCode()).isNull();
    assertThat(transport.pendingDeadlines()).isZero();
    assertThat(client.requests())
        .singleElement()
        .isInstanceOfSatisfying(
            HttpUriRequestBase.class, request -> assertThat(request.isAborted()).isFalse());
  }

  // ==================== RESPONSE BODY CAP TESTS ====================

  @ParameterizedTest(name = "HTTP {0}, chunked {1} -> {2} / {3}, Retry-After honoured: {4}")
  @CsvSource({
    "200, false, SUCCEEDED, , false",
    "200, true, SUCCEEDED, , false",
    "302, false, PERMANENT_FAILURE, HTTP_3XX, false",
    "302, true, PERMANENT_FAILURE, HTTP_3XX, false",
    "404, false, PERMANENT_FAILURE, HTTP_4XX, false",
    "404, true, PERMANENT_FAILURE, HTTP_4XX, false",
    "429, false, RETRYABLE_FAILURE, HTTP_429, true",
    "429, true, RETRYABLE_FAILURE, HTTP_429, true",
    "503, false, RETRYABLE_FAILURE, HTTP_5XX, true",
    "503, true, RETRYABLE_FAILURE, HTTP_5XX, true"
  })
  void givenBodyFarBeyondTheCapStreamedSlowly_whenSend_thenReadStopsAtTheCapAndStatusDecides(
      int status,
      boolean chunked,
      AttemptOutcome expectedOutcome,
      String expectedErrorCode,
      boolean retryAtSet)
      throws Exception {
    // Given: 16 MiB (2,048 times the cap) in 64 KiB pieces 50 ms apart, about 12.8 s on the wire,
    // with a Content-Length or chunked; reading it to its end would outlast the 10 s total
    // deadline, while every read finishes within the 5 s response timeout
    Duration totalTimeout = Duration.ofSeconds(10);
    byte[] body = new byte[16 * 1024 * 1024];
    Arrays.fill(body, (byte) 'x');
    ScriptedResponse reply =
        ScriptedResponse.slowDrip(body, 64 * 1024, Duration.ofMillis(50))
            .withStatus(status)
            .withHeader("Retry-After", "120");
    receiver.script().enqueue(chunked ? reply.withChunkedTransferEncoding() : reply);
    SsrfSafeWebhookTransport transport = transport(Duration.ofSeconds(5), totalTimeout);
    SimpleMeterRegistry poolMeters = new SimpleMeterRegistry();
    transport.bindTo(poolMeters);

    // When
    long start = System.nanoTime();
    TransportResult result =
        within(
            CAP_BOUND,
            () -> transport.send(receiver.deliveryUrl(HOOK_PATH), BODY, SIGNING_HEADERS));
    Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

    // Then: the attempt ended right after the cap, long before the deadline, and the status,
    // classification and Retry-After are those of the status line and headers
    assertThat(elapsed).isLessThan(CAP_BOUND);
    assertThat(result.statusCode()).isEqualTo(status);
    assertThat(result.outcome()).isEqualTo(expectedOutcome);
    assertThat(result.errorCode()).isEqualTo(expectedErrorCode);
    assertThat(result.body()).isEqualTo("x".repeat(8192) + " [truncated]");
    assertThat(result.retryAt() != null).as("Retry-After honoured").isEqualTo(retryAtSet);
    // Then: the aborted connection was neither kept leased nor returned to the pool
    assertThat(poolConnections(poolMeters, "leased")).isZero();
    assertThat(poolConnections(poolMeters, "available")).isZero();
  }

  // ==================== HELPERS ====================

  private static double poolConnections(SimpleMeterRegistry poolMeters, String state) {
    return poolMeters
        .get(SsrfSafeWebhookTransport.POOL_METER_PREFIX + "total.connections")
        .tag("state", state)
        .gauge()
        .value();
  }

  private static WebhookTransportProperties properties(
      Duration responseTimeout, Duration totalTimeout) {
    return new WebhookTransportProperties(
        Duration.ofSeconds(3),
        responseTimeout,
        totalTimeout,
        8192,
        16,
        16,
        TEST_SSL_BUNDLE,
        Duration.ofSeconds(3));
  }

  private SsrfSafeWebhookTransport transport(Duration responseTimeout, Duration totalTimeout) {
    WebhookTransportProperties properties = properties(responseTimeout, totalTimeout);
    SsrfSafeWebhookTransport created =
        new SsrfSafeWebhookTransport(
            new DefaultSsrfUrlValidator(dns, addressPolicy),
            dns,
            addressPolicy,
            properties,
            sslBundles);
    transports.add(created);
    return created;
  }

  /**
   * Runs {@code call} on a daemon thread and waits at most {@code bound}. The thread is not joined
   * on timeout: a send without a deadline stays blocked until the receiver closes.
   */
  private static <T> T within(Duration bound, Callable<T> call) throws Exception {
    FutureTask<T> task = new FutureTask<>(call);
    Thread.ofPlatform().daemon().name("deadline-test-send").start(task);
    try {
      return task.get(bound.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException timeout) {
      throw new AssertionError("send() did not return within " + bound, timeout);
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Exception exception) {
        throw exception;
      }
      throw failure;
    }
  }

  /** Like {@link #within}, but expects {@code call} to throw and returns what it threw. */
  private static Throwable failureWithin(Duration bound, Callable<?> call) throws Exception {
    try {
      Object unexpected = within(bound, call);
      throw new AssertionError("send() returned " + unexpected + " instead of failing");
    } catch (TransportException expected) {
      return expected;
    }
  }

  private static Duration min(Duration first, Duration second) {
    return first.compareTo(second) <= 0 ? first : second;
  }

  /** Delegates to the real client and keeps every request object it executed. */
  private static final class RequestRecordingClient extends CloseableHttpClient {

    private final CloseableHttpClient delegate;
    private final List<ClassicHttpRequest> requests = new CopyOnWriteArrayList<>();

    RequestRecordingClient(CloseableHttpClient delegate) {
      this.delegate = delegate;
    }

    List<ClassicHttpRequest> requests() {
      return List.copyOf(requests);
    }

    @Override
    protected CloseableHttpResponse doExecute(
        HttpHost target, ClassicHttpRequest request, HttpContext context) throws IOException {
      requests.add(request);
      if (delegate.executeOpen(target, request, context)
          instanceof CloseableHttpResponse response) {
        return response;
      }
      throw new IllegalStateException("The production client returned an unclosable response");
    }

    @Override
    public void close(CloseMode closeMode) {
      delegate.close(closeMode);
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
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
}
