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

  // ==================== HELPERS ====================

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
