package com.hookrelay.delivery.transport;

import com.hookrelay.common.Brand;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.WebhookHeaders;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.SsrfAddressClass;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import com.hookrelay.security.ssrf.SsrfAddressRejectedException;
import com.hookrelay.security.ssrf.SsrfUrlValidator;
import com.hookrelay.security.ssrf.SsrfValidationException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HeaderElements;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.stereotype.Component;

/**
 * SSRF-safe outbound webhook transport.
 *
 * <p>Validates DNS at connection time: every resolved address must pass the {@link
 * SsrfAddressPolicy} before a socket is opened, and the connection is pinned to a validated address
 * (the route target is the IP literal, so HttpClient performs no DNS lookup of its own). TLS runs
 * against the original hostname: it is the SNI server name, and the certificate is verified for it
 * twice, by JSSE endpoint identification during the handshake and by HttpClient's {@code
 * DefaultHostnameVerifier} afterwards. The request target is sent exactly as registered
 * (percent-encoding preserved). No redirects, no cookies, no automatic retries, no connection reuse
 * (every request carries {@code Connection: close}), no content compression (no {@code
 * Accept-Encoding} header, and a response body is never decoded), a fixed {@code User-Agent}
 * ({@link #USER_AGENT}), bounded connect/handshake/read timeouts, explicit response-head limits
 * ({@link #MAX_RESPONSE_HEADER_FIELDS} header fields, {@link #MAX_RESPONSE_LINE_BYTES} bytes per
 * line) and bounded response-body consumption: at most {@code maxResponseBodyBytes} of a body are
 * read, and the exchange is aborted, without reading the rest, once a body exceeds them.
 *
 * <p>Total deadline (audit H-04): per-read timeouts cannot stop a receiver that answers slowly but
 * steadily, and a worker thread blocked in socket I/O is not interruptible. Immediately before the
 * request is executed, a single daemon watchdog thread ({@value #WATCHDOG_THREAD_NAME}) schedules a
 * task at {@code totalTimeout} that marks the attempt's deadline as expired and calls {@link
 * HttpPost#abort()}; the schedule is cancelled when the attempt ends. {@code abort()} closes the
 * connection, so a blocked connect, handshake, header wait or body read fails at once. An aborted
 * attempt without a status line throws {@code TOTAL_DEADLINE_EXCEEDED} (retryable); an attempt
 * aborted while its body was being read keeps the status-derived outcome and the {@code
 * Retry-After} hint of its headers, with error code {@code TOTAL_DEADLINE_EXCEEDED} and no body.
 *
 * <p>Server certificates are verified against the JDK default trust store unless {@code
 * hookrelay.delivery.transport.ssl-bundle} names a Spring Boot SSL bundle, whose trust material is
 * then used instead.
 *
 * <p>The transport is a {@link MeterBinder} (remediation step R6.1, ADR-022): Spring Boot binds the
 * {@code httpcomponents.httpclient.pool.*} gauges of its connection pool (tag {@code
 * httpclient=webhook}; maximum, available, leased and pending connections and the per-route
 * maximum), which show saturation on the transport side. They keep the names of Micrometer's {@code
 * PoolingHttpClientConnectionManagerMetricsBinder}, which Micrometer 1.17 deprecated with the rest
 * of its Apache HttpClient 5 instrumentation, and read the pool's public {@code PoolStats} on each
 * scrape. A transport built with an injected client has no pool of its own and binds nothing.
 */
@Component
@EnableConfigurationProperties(WebhookTransportProperties.class)
public class SsrfSafeWebhookTransport implements WebhookTransport, DisposableBean, MeterBinder {

  private static final Logger log = LoggerFactory.getLogger(SsrfSafeWebhookTransport.class);

  static final String WATCHDOG_THREAD_NAME = "webhook-deadline";

  /**
   * Prefix of the connection-pool gauges, as Micrometer's Apache HttpClient 5 binder named them.
   */
  static final String POOL_METER_PREFIX = "httpcomponents.httpclient.pool.";

  /** Tag naming the client whose pool a gauge reads. */
  private static final String POOL_CLIENT_TAG = "httpclient";

  /**
   * The {@code User-Agent} of every delivery: the product name ({@link Brand#PRODUCT_NAME}) and the
   * major version of the webhook request format, which changes only with an incompatible change to
   * the request a receiver gets. It names no library and no JDK version.
   */
  public static final String USER_AGENT = Brand.PRODUCT_NAME + "-Webhooks/1";

  /**
   * The most header fields a response head may have; a head with more is a transport failure. A
   * chunked body's trailer section has the same limit and fails the body read instead.
   */
  public static final int MAX_RESPONSE_HEADER_FIELDS = 100;

  /**
   * The longest status line or header line of a response, in bytes before the line's CRLF; a longer
   * one is a transport failure. A chunked body's chunk-size and trailer lines have the same limit
   * and fail the body read instead.
   */
  public static final int MAX_RESPONSE_LINE_BYTES = 8192;

  private final CloseableHttpClient httpClient;

  /** The pool of the production client; {@code null} for an injected client. */
  private final PoolingHttpClientConnectionManager connectionPool;

  private final SsrfUrlValidator urlValidator;
  private final DnsResolver dnsResolver;
  private final SsrfAddressPolicy addressPolicy;
  private final WebhookTransportProperties properties;
  private final ScheduledThreadPoolExecutor deadlineWatchdog = newDeadlineWatchdog();

  private static final String ORIGINAL_HOSTNAME_ATTR = "hookrelay.ssl.originalHostname";

  /** Transport sanity bound for {@code Retry-After}; the retry policy clamps further. */
  private static final Duration MAX_RETRY_AFTER = Duration.ofHours(24);

  /** Logged class of a rejection by a URL rule (scheme, port, credentials, fragment, host name). */
  static final String URL_POLICY = "url_policy";

  private static final int MAX_DELTA_SECONDS_DIGITS = 19;
  private static final int MAX_EXACT_DIGITS = 9;
  private static final Pattern DELTA_SECONDS =
      Pattern.compile("[0-9]{1," + MAX_DELTA_SECONDS_DIGITS + "}");

  @Autowired
  public SsrfSafeWebhookTransport(
      SsrfUrlValidator urlValidator,
      DnsResolver dnsResolver,
      SsrfAddressPolicy addressPolicy,
      WebhookTransportProperties properties,
      SslBundles sslBundles) {
    this.connectionPool = buildConnectionManager(properties, sslContext(properties, sslBundles));
    this.httpClient = buildHttpClient(properties, connectionPool);
    this.urlValidator = urlValidator;
    this.dnsResolver = dnsResolver;
    this.addressPolicy = addressPolicy;
    this.properties = properties;
  }

  /** Package-visible constructor for testing with an injected HttpClient. */
  SsrfSafeWebhookTransport(
      CloseableHttpClient httpClient,
      SsrfUrlValidator urlValidator,
      DnsResolver dnsResolver,
      SsrfAddressPolicy addressPolicy,
      WebhookTransportProperties properties) {
    this.httpClient = httpClient;
    this.connectionPool = null;
    this.urlValidator = urlValidator;
    this.dnsResolver = dnsResolver;
    this.addressPolicy = addressPolicy;
    this.properties = properties;
  }

  private static SSLContext sslContext(
      WebhookTransportProperties properties, SslBundles sslBundles) {
    if (properties.sslBundle() != null) {
      return sslBundles.getBundle(properties.sslBundle()).createSslContext();
    }
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Default SSLContext unavailable", e);
    }
  }

  /**
   * One daemon thread runs every deadline; cancelled schedules are removed at once, so completed
   * attempts leave nothing queued.
   */
  private static ScheduledThreadPoolExecutor newDeadlineWatchdog() {
    ScheduledThreadPoolExecutor watchdog =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name(WATCHDOG_THREAD_NAME).daemon().factory());
    watchdog.setRemoveOnCancelPolicy(true);
    return watchdog;
  }

  /** Builds the production client; package-visible so tests can decorate the real client. */
  static CloseableHttpClient buildHttpClient(
      WebhookTransportProperties properties, SSLContext sslContext) {
    return buildHttpClient(properties, buildConnectionManager(properties, sslContext));
  }

  /**
   * The production connection pool: hostname-verifying TLS against the original hostname, the
   * handshake timeout and the connection bounds.
   */
  static PoolingHttpClientConnectionManager buildConnectionManager(
      WebhookTransportProperties properties, SSLContext sslContext) {
    // HttpClient's own verifier (RFC 2818/6125 rules with public-suffix matching). With a verifier
    // and no explicit policy the strategy uses HostnameVerificationPolicy.BOTH: JSSE endpoint
    // identification during the handshake plus this verifier afterwards. Either rejection throws
    // an SSLException before any request byte is written.
    TlsSocketStrategy verifyingStrategy =
        new DefaultClientTlsStrategy(sslContext, HttpsSupport.getDefaultHostnameVerifier());
    // The route target is the pinned IP literal, so the operator passes that literal as
    // "hostname". Substitute the original URL hostname so SNI and certificate verification use it;
    // the TCP connection stays on the validated address. The attachment carries the TlsConfig.
    TlsSocketStrategy tlsSocketStrategy =
        (socket, hostname, port, attachment, context) -> {
          String tlsPeerName = (String) context.getAttribute(ORIGINAL_HOSTNAME_ATTR);
          if (tlsPeerName == null || tlsPeerName.isBlank()) {
            tlsPeerName = hostname;
          }
          return verifyingStrategy.upgrade(socket, tlsPeerName, port, attachment, context);
        };
    // The connection operator applies the handshake timeout as the socket timeout around the
    // TLS upgrade and restores the previous timeout afterwards.
    TlsConfig tlsConfig =
        TlsConfig.custom()
            .setHandshakeTimeout(Timeout.ofMilliseconds(properties.handshakeTimeout().toMillis()))
            .build();
    return PoolingHttpClientConnectionManagerBuilder.create()
        .setTlsSocketStrategy(tlsSocketStrategy)
        .setDefaultTlsConfig(tlsConfig)
        .setConnectionFactory(
            ManagedHttpClientConnectionFactory.builder().http1Config(responseHeadLimits()).build())
        .setMaxConnTotal(properties.maxConnections())
        .setMaxConnPerRoute(properties.maxConnectionsPerRoute())
        .build();
  }

  /**
   * The response-head limits, explicit instead of the library's defaults: {@value
   * #MAX_RESPONSE_HEADER_FIELDS} header fields and {@value #MAX_RESPONSE_LINE_BYTES} bytes per
   * status or header line before its CRLF. The parser throws {@code MessageConstraintException} (an
   * {@code IOException}) for a head beyond them before {@code execute} returns, so the attempt
   * fails as {@code TRANSPORT_FAILURE}, like any other response that is not valid HTTP. The same
   * limits apply to a chunked body's chunk-size lines and trailer fields, where they fail the body
   * read ({@code RESPONSE_READ_FAILED}).
   *
   * <p>httpcore5 (5.4.4) refuses a head as soon as its field count reaches the configured count,
   * and a line as soon as its bytes before the LF, the CR included, reach the configured length (a
   * line ending in a bare LF may therefore have one byte more, and an obsolete folded field is
   * limited as a whole, to 8194 characters once unfolded). Each setting is therefore the documented
   * bound plus one, and plus two for the line; the wire tests pin both edges of both bounds for
   * CRLF lines, so a library change that moves them fails the build.
   */
  private static Http1Config responseHeadLimits() {
    return Http1Config.custom()
        .setMaxHeaderCount(MAX_RESPONSE_HEADER_FIELDS + 1)
        .setMaxLineLength(MAX_RESPONSE_LINE_BYTES + 2)
        .build();
  }

  /** The production client over {@code connectionManager}. */
  private static CloseableHttpClient buildHttpClient(
      WebhookTransportProperties properties, PoolingHttpClientConnectionManager connectionManager) {
    RequestConfig requestConfig =
        RequestConfig.custom()
            .setConnectionRequestTimeout(
                Timeout.ofMilliseconds(properties.connectTimeout().toMillis()))
            .setConnectTimeout(Timeout.ofMilliseconds(properties.connectTimeout().toMillis()))
            .setResponseTimeout(Timeout.ofMilliseconds(properties.responseTimeout().toMillis()))
            .build();

    // No content compression: the request carries no Accept-Encoding header, and a response body
    // is never decoded, so the byte cap counts the bytes as received. A connection is never
    // reused, so every request says so with Connection: close (RFC 9112 section 9.6); with a
    // Connection header present, HttpClient adds no keep-alive of its own.
    return HttpClients.custom()
        .setConnectionManager(connectionManager)
        .setDefaultRequestConfig(requestConfig)
        .setUserAgent(USER_AGENT)
        .setDefaultHeaders(List.of(new BasicHeader(HttpHeaders.CONNECTION, HeaderElements.CLOSE)))
        .setConnectionReuseStrategy((request, response, context) -> false)
        .disableContentCompression()
        .disableAutomaticRetries()
        .disableRedirectHandling()
        .disableCookieManagement()
        .disableAuthCaching()
        .evictExpiredConnections()
        .evictIdleConnections(TimeValue.ofMilliseconds(0))
        .build();
  }

  /** Lower-case names: header names are compared after {@code toLowerCase(Locale.ROOT)}. */
  private static final Set<String> RESERVED_HEADERS =
      Set.of(
          "host",
          "authorization",
          "cookie",
          "content-length",
          "content-type",
          "transfer-encoding",
          "te",
          "trailer",
          "upgrade",
          "connection",
          "keep-alive",
          "proxy-authorization",
          "proxy-connection",
          "sec-websocket-key",
          "sec-websocket-version",
          "sec-websocket-accept",
          "sec-websocket-extensions",
          "sec-websocket-protocol");

  private static final Set<String> SIGNING_HEADERS = Set.copyOf(WebhookHeaders.ALL);

  @Override
  public TransportResult send(String url, byte[] body) throws TransportException {
    return send(url, body, Map.of());
  }

  /**
   * Sends an HTTP POST request with additional headers.
   *
   * <p>The result's {@code sentAt} is the instant the request was handed to the HTTP client and
   * {@code durationMs} the time until the status line and headers arrived (time to headers); the
   * bounded body read is not included.
   *
   * @param url the destination URL (HTTPS only, port 443)
   * @param body the request body bytes
   * @param headers additional HTTP headers to include in the request; only {@code webhook-id},
   *     {@code webhook-timestamp} and {@code webhook-signature} are accepted, and
   *     reserved/transport headers are rejected
   * @return the transport result with the status code and the bounded body
   * @throws TransportException if the request cannot be sent safely or fails
   */
  public TransportResult send(String url, byte[] body, Map<String, String> headers)
      throws TransportException {
    try {
      // Defense in depth: validate URL at delivery time too.
      urlValidator.validate(url);

      // Resolve DNS at connection time. Every resolved address must pass the public-address
      // policy before we connect. This prevents DNS rebinding: we never re-resolve the hostname.
      URI uri = new URI(url);
      String host = uri.getHost();
      if (host == null || host.isBlank()) {
        throw new TransportException("URL host is required");
      }
      int port = uri.getPort() == -1 ? 443 : uri.getPort();

      InetAddress[] addresses;
      try {
        addresses = dnsResolver.resolve(host);
      } catch (UnknownHostException e) {
        throw new TransportException("Unable to resolve endpoint hostname: " + host, e);
      }
      if (addresses == null || addresses.length == 0) {
        throw new TransportException("No addresses resolved for " + host);
      }
      // Validate every DNS answer; a single unsafe address rejects the hostname entirely.
      for (InetAddress address : addresses) {
        addressPolicy.validate(address);
      }

      // Pin the connection to the first validated address. The route target is the IP literal,
      // so HttpClient connects to it without resolving DNS again. TLS SNI and certificate
      // verification use the original hostname (context attribute) and complete before the
      // request, whose Host header carries the same hostname, is written.
      InetAddress selectedAddress = selectAddress(addresses);
      HttpHost target = new HttpHost("https", selectedAddress.getHostAddress(), port);

      HttpPost httpPost = new HttpPost("/");
      // Set the raw target as is. Parsing it as a relative URI reference would read a leading
      // "//" as an authority and drop that segment from the request line.
      httpPost.setPath(requestTarget(uri));
      httpPost.setHeader("Host", uri.getHost());
      httpPost.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
      if (headers != null) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
          String lower = entry.getKey().toLowerCase(Locale.ROOT);
          if (RESERVED_HEADERS.contains(lower)) {
            throw new TransportException("Reserved header is not allowed: " + entry.getKey());
          }
          if (!SIGNING_HEADERS.contains(lower)) {
            throw new TransportException("Header is not allowed: " + entry.getKey());
          }
          httpPost.setHeader(entry.getKey(), entry.getValue());
        }
      }

      HttpClientContext context = HttpClientContext.create();
      context.setAttribute(ORIGINAL_HOSTNAME_ATTR, uri.getHost());

      return executeWithinDeadline(target, httpPost, context);
    } catch (SsrfValidationException e) {
      TransportException failure =
          TransportException.classify("URL validation failed: " + e.getMessage(), e);
      if (TransportException.SSRF_REJECTED.equals(failure.failureCategory())) {
        logSsrfRejection(rejectionClass(e));
      }
      throw failure;
    } catch (UnknownHostException e) {
      throw TransportException.classify("Unable to resolve endpoint hostname", e);
    } catch (SSLException e) {
      throw TransportException.classify("TLS failed: " + e.getMessage(), e);
    } catch (IOException e) {
      throw TransportException.classify("Transport I/O failure: " + e.getMessage(), e);
    } catch (Exception e) {
      throw TransportException.classify("Transport failure: " + e.getMessage(), e);
    }
  }

  /**
   * Logs an SSRF rejection at delivery time (ADR-022) with the class of the rejected address only:
   * never the URL, host name or IP address, which are customer data and could reveal internal
   * topology. The delivery's identifiers are in the worker's MDC. Called only for failures that
   * classify as {@code SSRF_REJECTED}: a resolver failure the validator wraps is a retryable {@code
   * DNS_*} failure, not a policy decision, and is not logged here.
   */
  private static void logSsrfRejection(String addressClass) {
    log.atWarn()
        .setMessage("Destination rejected by SSRF policy")
        .addKeyValue("errorCode", TransportException.SSRF_REJECTED)
        .addKeyValue("addressClass", addressClass)
        .log();
  }

  /**
   * The class to log for a rejection: the {@link SsrfAddressClass} of a rejected literal host or
   * DNS answer (from the validator or from the connection-time check), else {@value #URL_POLICY}
   * for a scheme, port, credential, fragment or host-name rule.
   */
  static String rejectionClass(SsrfValidationException rejection) {
    return rejection instanceof SsrfAddressRejectedException addressRejection
        ? addressRejection.addressClass().label()
        : URL_POLICY;
  }

  /**
   * Executes the request under the total deadline. The watchdog's abort surfaces as whatever the
   * interrupted phase throws ({@code RequestFailedException}, {@code SocketException}, {@code
   * SSLException}, ...), so the watchdog's own flag is checked before any other classification. The
   * flag, not {@link HttpPost#isAborted()}, marks the deadline: {@link #readBounded} also aborts
   * the request, once a body exceeds the cap.
   */
  private TransportResult executeWithinDeadline(
      HttpHost target, HttpPost httpPost, HttpClientContext context)
      throws IOException, TransportException {
    Duration totalTimeout = properties.totalTimeout();
    Instant sentAt = Instant.now();
    long startNanos = System.nanoTime();
    AtomicBoolean deadlineExpired = new AtomicBoolean();
    ScheduledFuture<?> deadline =
        deadlineWatchdog.schedule(
            () -> {
              deadlineExpired.set(true);
              httpPost.abort();
            },
            totalTimeout.toNanos(),
            TimeUnit.NANOSECONDS);
    try {
      CloseableHttpResponse response;
      try {
        // execute returns once the status line and headers were received.
        response = httpClient.execute(target, httpPost, context);
      } catch (IOException | RuntimeException e) {
        if (deadlineExpired.get()) {
          log.warn(
              "Webhook attempt exceeded its total deadline before a response; totalTimeoutMs={}",
              totalTimeout.toMillis());
          throw TransportException.deadlineExceeded(
              "Total deadline of " + totalTimeout.toMillis() + " ms exceeded", e);
        }
        throw e;
      }
      // Retry-After delay-seconds count from the receipt of the response (RFC 9110 10.2.3).
      Instant receivedAt = Instant.now();
      try {
        return readResponse(response, httpPost, deadlineExpired, sentAt, receivedAt, startNanos);
      } finally {
        closeResponse(response);
      }
    } finally {
      deadline.cancel(false);
    }
  }

  /**
   * Builds the result from a received status line; the bounded body read may still be aborted.
   * {@code sentAt} is the attempt's start; {@code receivedAt}, when the status line and headers
   * arrived, anchors a delay-seconds Retry-After. The retry hint comes from the headers alone, so
   * it is read before the body and kept when the body read fails or outlasts the total deadline.
   */
  private TransportResult readResponse(
      CloseableHttpResponse response,
      HttpPost httpPost,
      AtomicBoolean deadlineExpired,
      Instant sentAt,
      Instant receivedAt,
      long startNanos) {
    long durationMs = elapsedMillis(startNanos);
    int statusCode = response.getCode();
    AttemptOutcome outcome = TransportResult.outcomeOf(statusCode);
    Instant retryAt =
        outcome == AttemptOutcome.RETRYABLE_FAILURE
            ? retryAfter(response.getFirstHeader("Retry-After"), receivedAt)
            : null;
    String responseBody;
    try {
      responseBody = readBounded(response.getEntity(), properties.maxResponseBodyBytes(), httpPost);
    } catch (TransportException e) {
      if (deadlineExpired.get()) {
        // The receiver answered; the deadline expired while its body was read. The status-derived
        // outcome and retry hint stand, the partial body is dropped, and the duration covers the
        // whole attempt.
        log.warn(
            "Webhook response body exceeded the total deadline; statusCode={} totalTimeoutMs={}",
            statusCode,
            properties.totalTimeout().toMillis());
        return new TransportResult(
            statusCode,
            null,
            sentAt,
            outcome,
            elapsedMillis(startNanos),
            TransportException.TOTAL_DEADLINE_EXCEEDED,
            retryAt);
      }
      // Read failure after the HTTP response: keep the status-based outcome and retry hint.
      return new TransportResult(
          statusCode,
          null,
          sentAt,
          outcome,
          durationMs,
          TransportResult.RESPONSE_READ_FAILED,
          retryAt);
    }
    return new TransportResult(
        statusCode,
        responseBody,
        sentAt,
        outcome,
        durationMs,
        TransportResult.errorCodeOf(statusCode),
        retryAt);
  }

  /**
   * Releases the exchange once its outcome is known, without reading from it again. Connections are
   * never reused, so the close is {@link CloseMode#IMMEDIATE}: a graceful close would read the rest
   * of an unread body to its end (after an abort, at least the plaintext already buffered). {@code
   * close(CloseMode)} reports no I/O failure, so a failure to close cannot replace the outcome the
   * receiver already returned.
   */
  private static void closeResponse(CloseableHttpResponse response) {
    response.close(CloseMode.IMMEDIATE);
  }

  private static long elapsedMillis(long startNanos) {
    return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
  }

  /** Number of deadlines still scheduled; zero once every attempt has ended. */
  int pendingDeadlines() {
    return deadlineWatchdog.getQueue().size();
  }

  /** Raw (still percent-encoded) path and query; an empty path becomes {@code /}. */
  private static String requestTarget(URI uri) {
    String rawPath = uri.getRawPath();
    String path = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
    return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
  }

  /**
   * Retry hint for a retryable response, or {@code null} without a usable header. Delay-seconds
   * count from {@code receivedAt}, the receipt of the response (RFC 9110 section 10.2.3), so a slow
   * response does not shorten the receiver's requested delay.
   */
  private static Instant retryAfter(Header retryAfterHeader, Instant receivedAt) {
    if (retryAfterHeader == null) {
      return null;
    }
    return parseRetryAfter(retryAfterHeader.getValue(), receivedAt).orElse(null);
  }

  /**
   * Parses a {@code Retry-After} value as delta-seconds or an RFC 1123 HTTP date. Total: never
   * throws, whatever the value.
   *
   * <p>Delta-seconds are 1 to {@value #MAX_DELTA_SECONDS_DIGITS} ASCII digits (the width of a
   * signed 64-bit value); longer digit strings, signs, fractions and anything that is not an HTTP
   * date are ignored. A result at or before {@code now} is ignored. A result beyond {@code now}
   * plus {@link #MAX_RETRY_AFTER} is clamped to that bound, a transport sanity limit; the retry
   * policy applies its own, tighter clamp downstream.
   *
   * @param headerValue the raw header value, possibly {@code null}
   * @param now the instant the hint is relative to
   * @return the hinted retry instant, or empty when the value is unusable
   */
  static Optional<Instant> parseRetryAfter(String headerValue, Instant now) {
    if (headerValue == null) {
      return Optional.empty();
    }
    String value = headerValue.trim();
    Instant bound = now.plus(MAX_RETRY_AFTER);
    Optional<Instant> hinted =
        DELTA_SECONDS.matcher(value).matches()
            ? Optional.of(deltaSecondsAfter(value, now, bound))
            : httpDate(value);
    return hinted
        .filter(retryAt -> retryAt.isAfter(now))
        .map(retryAt -> retryAt.isAfter(bound) ? bound : retryAt);
  }

  /**
   * Values with more significant digits than {@value #MAX_EXACT_DIGITS} exceed the bound in any
   * case, so only short values are converted, and an {@code int} holds every one of them.
   */
  private static Instant deltaSecondsAfter(String digits, Instant now, Instant bound) {
    int firstSignificant = 0;
    while (firstSignificant < digits.length() - 1 && digits.charAt(firstSignificant) == '0') {
      firstSignificant++;
    }
    String significant = digits.substring(firstSignificant);
    if (significant.length() > MAX_EXACT_DIGITS) {
      return bound;
    }
    return now.plusSeconds(Integer.parseInt(significant));
  }

  private static Optional<Instant> httpDate(String value) {
    try {
      return Optional.of(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value)));
    } catch (DateTimeException e) {
      return Optional.empty();
    }
  }

  private static InetAddress selectAddress(InetAddress[] addresses) {
    // Prefer IPv4 over IPv6 for compatibility; fall back to the first address.
    for (InetAddress address : addresses) {
      if (address instanceof Inet4Address) {
        return address;
      }
    }
    return addresses[0];
  }

  /**
   * Reads at most {@code maxBytes} of the response body, as received (it is never decoded). A body
   * that ends within the cap is read to its end. A longer one is cut at the cap and {@code
   * exchange} is aborted without closing the stream first: closing it would read the rest of the
   * body to its end (httpcore5's {@code ContentLengthInputStream} and {@code ChunkedInputStream}
   * drain on close). The abort closes the connection at once and releases it to the pool as not
   * reusable; the status line and headers already received are unaffected. The abort happens only
   * after the last read, so a failure this method throws is never caused by it. {@link
   * #closeResponse} then releases the exchange without reading from it, also after a read failure.
   */
  private static String readBounded(HttpEntity entity, int maxBytes, HttpPost exchange)
      throws TransportException {
    if (entity == null) {
      return "";
    }
    try {
      InputStream inputStream = entity.getContent();
      if (inputStream == null) {
        return "";
      }
      byte[] buffer = new byte[maxBytes + 1];
      int length = inputStream.readNBytes(buffer, 0, buffer.length);
      if (length > maxBytes) {
        exchange.abort();
        return new String(buffer, 0, maxBytes, StandardCharsets.UTF_8) + " [truncated]";
      }
      // The end of the body was reached, so closing reads nothing more.
      inputStream.close();
      return new String(buffer, 0, length, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new TransportException("Failed to read response body: " + e.getMessage(), e);
    }
  }

  /**
   * Runs after the dispatcher's drain (bean destruction follows the lifecycle stop): attempts still
   * connected have outlived the shutdown budget, so their sockets are closed at once and their
   * leases are left to recovery.
   */
  @Override
  public void destroy() {
    httpClient.close(CloseMode.IMMEDIATE);
    deadlineWatchdog.shutdownNow();
  }

  /** Binds the connection pool's gauges; nothing for an injected client. */
  @Override
  public void bindTo(MeterRegistry registry) {
    if (connectionPool == null) {
      return;
    }
    poolGauge("total.max", null, pool -> pool.getTotalStats().getMax())
        .description("The configured maximum number of connections for all routes")
        .register(registry);
    poolGauge("total.connections", "available", pool -> pool.getTotalStats().getAvailable())
        .description("Persistent and available connections for all routes")
        .register(registry);
    poolGauge("total.connections", "leased", pool -> pool.getTotalStats().getLeased())
        .description("Persistent and leased connections for all routes")
        .register(registry);
    poolGauge("total.pending", null, pool -> pool.getTotalStats().getPending())
        .description("Connection requests waiting for a free connection, all routes")
        .register(registry);
    poolGauge("route.max.default", null, PoolingHttpClientConnectionManager::getDefaultMaxPerRoute)
        .description("The configured default maximum number of connections per route")
        .register(registry);
  }

  /** A gauge of the pool, without a base unit, as Micrometer's binder registered it. */
  private Gauge.Builder<PoolingHttpClientConnectionManager> poolGauge(
      String name, String state, ToDoubleFunction<PoolingHttpClientConnectionManager> value) {
    Gauge.Builder<PoolingHttpClientConnectionManager> builder =
        Gauge.builder(POOL_METER_PREFIX + name, connectionPool, value)
            .tag(POOL_CLIENT_TAG, HookRelayMeters.WEBHOOK_HTTP_CLIENT);
    return state == null ? builder : builder.tag("state", state);
  }
}
