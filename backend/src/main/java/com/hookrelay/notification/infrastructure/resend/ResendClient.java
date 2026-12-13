package com.hookrelay.notification.infrastructure.resend;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.core5.concurrent.Cancellable;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * The HTTP transport of the Resend adapter ({@code docs/EMAIL_PLAN.md} Section 7.3, decision
 * D-E17): {@code POST <base-url>/emails} with a prepared JSON body, separate from the webhook
 * transport and from every other HTTP client of the backend.
 *
 * <ul>
 *   <li><b>Transport.</b> A synchronous {@link RestClient} over Apache HttpClient 5: connect and
 *       TLS-handshake bound {@code connect-timeout}, socket read bound {@code response-timeout}, no
 *       redirect, no proxy, no automatic retry, no cookies, at most {@code max-connections}
 *       connections, TLS verified with the given {@link SSLContext} (the JVM default in production)
 *       and the client's hostname verifier.
 *   <li><b>Total deadline.</b> One daemon watchdog thread cancels the request when {@code
 *       total-timeout} passes, whatever phase it is in (connect, handshake, waiting for headers,
 *       reading the body): the request factory hands each request to the deadline of the calling
 *       thread ({@link DeadlineRequestFactory}).
 *   <li><b>Answer.</b> The status, the {@code retry-after} header and at most {@code
 *       max-response-bytes} of the body; the body is parsed for Resend's {@code id} (2xx) or error
 *       {@code name} (otherwise) only. An oversized or unparseable body leaves both unknown.
 *   <li><b>Secrets.</b> The API key exists only here; neither it nor the {@code Authorization}
 *       header is ever logged. The client logs nothing; its caller logs outcomes.
 *   <li><b>No call inside a transaction</b> (AGENTS.md rule 9): {@link #send} refuses to run while
 *       the calling thread has an active database transaction.
 * </ul>
 */
public final class ResendClient implements AutoCloseable {

  /** The send endpoint of Resend's API. */
  public static final String SEND_PATH = "/emails";

  /** The request header Resend deduplicates on. */
  public static final String IDEMPOTENCY_KEY = "Idempotency-Key";

  static final String WATCHDOG_THREAD_NAME = "resend-deadline";

  /** The deadline of the request the calling thread is preparing; see {@link #send}. */
  private static final ThreadLocal<Deadline> CURRENT_DEADLINE = new ThreadLocal<>();

  private final ResendProperties properties;
  private final String userAgent;
  private final ResendResponseReader reader;
  private final CloseableHttpClient httpClient;
  private final RestClient client;
  private final ScheduledThreadPoolExecutor watchdog;

  /** The production client: the JVM's default trust. */
  public ResendClient(ResendProperties properties, String userAgent) {
    this(properties, userAgent, defaultSslContext());
  }

  /**
   * A client that verifies TLS with {@code sslContext}; tests pass their own trust material. No
   * configuration property selects this: production always uses {@link
   * #ResendClient(ResendProperties, String)}.
   */
  public ResendClient(ResendProperties properties, String userAgent, SSLContext sslContext) {
    this.properties = Objects.requireNonNull(properties, "properties");
    if (userAgent == null || userAgent.isBlank()) {
      throw new IllegalArgumentException(
          "A User-Agent is required (Resend refuses requests without)");
    }
    this.userAgent = userAgent;
    this.reader = new ResendResponseReader(properties.maxResponseBytes());
    this.httpClient = httpClient(properties, Objects.requireNonNull(sslContext, "sslContext"));
    DeadlineRequestFactory requestFactory = new DeadlineRequestFactory(httpClient);
    requestFactory.setConnectionRequestTimeout(properties.connectTimeout());
    requestFactory.setReadTimeout(properties.responseTimeout());
    this.client =
        RestClient.builder().requestFactory(requestFactory).baseUrl(properties.baseUrl()).build();
    this.watchdog =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name(WATCHDOG_THREAD_NAME).daemon().factory());
    this.watchdog.setRemoveOnCancelPolicy(true);
  }

  /**
   * Sends one prepared request.
   *
   * @param body the JSON body, sent as given
   * @param idempotencyKey the message's key
   * @return the answer, or why there was none
   * @throws IllegalStateException inside a database transaction, or without an API key
   */
  public ResendExchange send(byte[] body, String idempotencyKey) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("A Resend call must not run inside a database transaction");
    }
    if (!properties.configured()) {
      throw new IllegalStateException("hookrelay.notification.email.resend.api-key is not set");
    }
    Objects.requireNonNull(body, "body");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Deadline deadline = new Deadline(watchdog, properties.totalTimeout());
    CURRENT_DEADLINE.set(deadline);
    try {
      ResendResponse response =
          client
              .post()
              .uri(SEND_PATH)
              .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey())
              .header(IDEMPOTENCY_KEY, idempotencyKey)
              .header(HttpHeaders.USER_AGENT, userAgent)
              .contentType(MediaType.APPLICATION_JSON)
              .accept(MediaType.APPLICATION_JSON)
              .body(body)
              .exchange((request, answer) -> read(answer));
      return new ResendExchange.Answered(response);
    } catch (RestClientException failed) {
      return new ResendExchange.Unanswered(category(failed, deadline.fired()));
    } finally {
      deadline.cancel();
      CURRENT_DEADLINE.remove();
    }
  }

  @Override
  public void close() throws IOException {
    watchdog.shutdownNow();
    httpClient.close();
  }

  /** Watchdog tasks still scheduled; for tests. */
  int scheduledDeadlines() {
    return watchdog.getQueue().size();
  }

  private ResendResponse read(ClientHttpResponse answer) throws IOException {
    int status = answer.getStatusCode().value();
    String retryAfter = answer.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
    byte[] bytes;
    try {
      bytes = answer.getBody().readNBytes(properties.maxResponseBytes() + 1);
    } catch (IOException unreadable) {
      // A body cut off (deadline, reset): the status still decides (status first).
      bytes = null;
    }
    if (bytes != null && bytes.length > properties.maxResponseBytes()) {
      // Oversized: abort the request, so closing the response does not read the rest of the body
      // (HttpClient consumes an entity on close); the connection is discarded, not reused
      Deadline deadline = CURRENT_DEADLINE.get();
      if (deadline != null) {
        deadline.abort();
      }
    }
    return reader.response(status, retryAfter, bytes);
  }

  /**
   * Why a request got no answer. A failure before the connection was set up means the request was
   * not written; any other means it may have been written and accepted (core re-review N1), so the
   * fallback for an unknown cause is the conservative {@code CONNECTION_LOST}. Of the TLS failures
   * only a failed handshake or an unverified peer come before the write; any other {@code
   * SSLException} (a bad record, a closed session) can follow it and falls through to the other
   * causes or to {@code CONNECTION_LOST} (core final review R3-2).
   */
  static ResendExchange.Failure category(Throwable failure, boolean deadlineFired) {
    if (deadlineFired) {
      return ResendExchange.Failure.DEADLINE;
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SSLHandshakeException || cause instanceof SSLPeerUnverifiedException) {
        return ResendExchange.Failure.TLS;
      }
      if (cause instanceof ConnectTimeoutException) {
        return ResendExchange.Failure.CONNECT_TIMEOUT;
      }
      if (cause instanceof InterruptedIOException) {
        return ResendExchange.Failure.TIMEOUT;
      }
      if (cause instanceof UnknownHostException
          || cause instanceof ConnectException
          || cause instanceof NoRouteToHostException) {
        return ResendExchange.Failure.CONNECTION;
      }
    }
    return ResendExchange.Failure.CONNECTION_LOST;
  }

  private static CloseableHttpClient httpClient(ResendProperties properties, SSLContext context) {
    Timeout connect = Timeout.of(properties.connectTimeout());
    Timeout response = Timeout.of(properties.responseTimeout());
    return HttpClients.custom()
        .setConnectionManager(
            PoolingHttpClientConnectionManagerBuilder.create()
                .setTlsSocketStrategy(
                    new DefaultClientTlsStrategy(
                        context, HttpsSupport.getDefaultHostnameVerifier()))
                .setDefaultTlsConfig(TlsConfig.custom().setHandshakeTimeout(connect).build())
                .setDefaultConnectionConfig(
                    ConnectionConfig.custom()
                        .setConnectTimeout(connect)
                        .setSocketTimeout(response)
                        .build())
                .setMaxConnTotal(properties.maxConnections())
                .setMaxConnPerRoute(properties.maxConnections())
                .build())
        .setDefaultRequestConfig(
            RequestConfig.custom()
                .setConnectionRequestTimeout(connect)
                .setResponseTimeout(response)
                .setRedirectsEnabled(false)
                .build())
        .disableAutomaticRetries()
        .disableRedirectHandling()
        .disableCookieManagement()
        .disableAuthCaching()
        .evictExpiredConnections()
        .build();
  }

  private static SSLContext defaultSslContext() {
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("The default SSLContext is unavailable", unavailable);
    }
  }

  /**
   * Arms the calling thread's deadline on the HttpClient request the factory creates, so that the
   * watchdog can cancel it. Spring creates the request on the thread that calls {@link #send}.
   */
  private static final class DeadlineRequestFactory extends HttpComponentsClientHttpRequestFactory {

    DeadlineRequestFactory(HttpClient httpClient) {
      super(httpClient);
    }

    @Override
    protected void postProcessHttpRequest(ClassicHttpRequest request) {
      Deadline deadline = CURRENT_DEADLINE.get();
      if (deadline != null && request instanceof Cancellable cancellable) {
        deadline.arm(cancellable);
      }
    }
  }

  /** The total deadline of one request. */
  private static final class Deadline {

    private final ScheduledThreadPoolExecutor watchdog;
    private final Duration timeout;
    private final AtomicBoolean fired = new AtomicBoolean();
    private ScheduledFuture<?> scheduled;
    private Cancellable request;

    Deadline(ScheduledThreadPoolExecutor watchdog, Duration timeout) {
      this.watchdog = watchdog;
      this.timeout = timeout;
    }

    void arm(Cancellable request) {
      this.request = request;
      scheduled =
          watchdog.schedule(
              () -> {
                fired.set(true);
                request.cancel();
              },
              timeout.toNanos(),
              TimeUnit.NANOSECONDS);
    }

    boolean fired() {
      return fired.get();
    }

    /** Aborts the request at once, without counting as the deadline. */
    void abort() {
      if (request != null) {
        request.cancel();
      }
    }

    void cancel() {
      if (scheduled != null) {
        scheduled.cancel(false);
      }
    }
  }
}
