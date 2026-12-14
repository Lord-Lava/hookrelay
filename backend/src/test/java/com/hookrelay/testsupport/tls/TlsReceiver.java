package com.hookrelay.testsupport.tls;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.time.Poll;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.StandardConstants;

/**
 * In-process HTTPS receiver for delivery tests ({@code com.sun.net.httpserver}, module {@code
 * jdk.httpserver}).
 *
 * <p>Binds {@code 127.0.0.1} on an ephemeral port by default (no privileged port, no sysctl); a
 * bind failure throws, it never skips. While running, the bound port is listed in {@link
 * #runningPorts()}, which the test-only {@code LoopbackReceiverAddressPolicy} consults. Endpoint
 * URLs use the fixed host name {@value #HOSTNAME}, which the test {@code StaticDnsResolver} maps to
 * {@code 127.0.0.1}.
 *
 * <p>Only TLS 1.3 and 1.2 are offered. A recording {@link SNIMatcher} captures the server names of
 * every handshake. Each request is recorded ({@link RecordedRequest}) before it is answered from a
 * {@link ReceiverScript}: the script of its path ({@link #script(String)}) if one was requested,
 * otherwise the receiver-wide {@link #script()}. Handlers run on virtual threads, so slow-drip,
 * header-delay and held replies ({@link ScriptedResponse#heldUntil}) do not block other requests;
 * {@link #close()} wakes every delayed or held handler.
 */
public final class TlsReceiver implements AutoCloseable {

  public static final String HOSTNAME = "receiver.test";
  public static final int MAX_RECORDED_BODY_BYTES = 1024 * 1024;

  private static final InetAddress IPV4_LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
  private static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};
  private static final Set<Integer> RUNNING_PORTS = ConcurrentHashMap.newKeySet();

  /** How often a held handler checks whether the receiver is closing. */
  private static final Duration HOLD_CHECK_INTERVAL = Duration.ofMillis(50);

  private final HttpsServer server;
  private final ExecutorService executor;
  private final int port;
  private final ReceiverScript script = new ReceiverScript();
  private final Map<String, ReceiverScript> pathScripts = new ConcurrentHashMap<>();
  private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
  private final List<String> handshakeServerNames = new CopyOnWriteArrayList<>();
  private final CountDownLatch closed = new CountDownLatch(1);
  private final AtomicBoolean closing = new AtomicBoolean();

  private TlsReceiver(KeyStore keys, char[] password, InetSocketAddress bindAddress)
      throws IOException, GeneralSecurityException {
    SSLContext context = serverContext(keys, password);
    server = HttpsServer.create(bindAddress, 0);
    executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setHttpsConfigurator(new RecordingConfigurator(context));
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
    port = server.getAddress().getPort();
    RUNNING_PORTS.add(port);
  }

  /** Starts a receiver on 127.0.0.1 (ephemeral port) presenting the receiver.test certificate. */
  public static TlsReceiver start() {
    return start(TestCertificates.receiverKeyStore(), TestCertificates.keyStorePassword());
  }

  /** Starts a receiver on 127.0.0.1 (ephemeral port) presenting the given key material. */
  public static TlsReceiver start(KeyStore keys, char[] password) {
    return start(keys, password, new InetSocketAddress(IPV4_LOOPBACK, 0));
  }

  /**
   * Starts a receiver on a caller-chosen address.
   *
   * @throws UncheckedIOException if the address cannot be bound
   */
  public static TlsReceiver start(KeyStore keys, char[] password, InetSocketAddress bindAddress) {
    try {
      return new TlsReceiver(keys, password, bindAddress);
    } catch (IOException exception) {
      throw new UncheckedIOException("TLS receiver could not bind " + bindAddress, exception);
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("TLS receiver key material is unusable", exception);
    }
  }

  /** Ports of every receiver that is currently running in this JVM. */
  public static Set<Integer> runningPorts() {
    return Collections.unmodifiableSet(RUNNING_PORTS);
  }

  public int port() {
    return port;
  }

  /** {@code https://receiver.test:<port>}: reachable through the test DNS resolver. */
  public String baseUrl() {
    return "https://" + HOSTNAME + ":" + port;
  }

  /**
   * {@code https://receiver.test<path>}: the canonical, port-less URL to register through {@code
   * EndpointService} (which drops ports). End-to-end tests then store {@link #deliveryUrl(String)}
   * through the repository so the transport reaches this receiver (ruling X-01).
   */
  public String url(String path) {
    return "https://" + HOSTNAME + requirePath(path);
  }

  /** {@code https://receiver.test:<port><path>}: the URL the transport must connect to. */
  public String deliveryUrl(String path) {
    return baseUrl() + requirePath(path);
  }

  /** {@code https://127.0.0.1:<port><path>}: for clients that do not use the test DNS resolver. */
  public String loopbackUrl(String path) {
    return "https://" + IPV4_LOOPBACK.getHostAddress() + ":" + port + requirePath(path);
  }

  /** The script that answers every request whose path has no script of its own. */
  public ReceiverScript script() {
    return script;
  }

  /**
   * The script that answers requests for {@code path}, created on first use. A request matches when
   * its request target without the query ({@code ?...}) equals {@code path} byte for byte; other
   * requests use {@link #script()}. Path scripts let tests give each endpoint its own replies while
   * several deliveries run concurrently.
   */
  public ReceiverScript script(String path) {
    return pathScripts.computeIfAbsent(requirePath(path), ignored -> new ReceiverScript());
  }

  /** Snapshot of the requests recorded so far, in arrival order. */
  public List<RecordedRequest> requests() {
    return List.copyOf(requests);
  }

  /** Waits until at least {@code count} requests were recorded and returns them. */
  public List<RecordedRequest> awaitRequests(int count, Duration timeout) {
    Poll.until(
        timeout, "TLS receiver to record " + count + " request(s)", () -> requests.size() >= count);
    return requests();
  }

  /** Server names requested via SNI, one entry per handshake that sent SNI, in order. */
  public List<String> handshakeServerNames() {
    return List.copyOf(handshakeServerNames);
  }

  /** Forgets recorded requests and handshakes (the script is unchanged). */
  public void clearRecordings() {
    requests.clear();
    handshakeServerNames.clear();
  }

  /** Stops listening, wakes delayed handlers and removes the port from {@link #runningPorts()}. */
  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    RUNNING_PORTS.remove(port);
    closed.countDown();
    server.stop(0);
    if (!BoundedShutdown.stop(executor, Duration.ofSeconds(10))) {
      throw new IllegalStateException("TLS receiver handlers did not stop within 10 s");
    }
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      byte[] body = readCapped(exchange.getRequestBody());
      SSLSession session = ((HttpsExchange) exchange).getSSLSession();
      // The server builds the URI with new URI(requestTarget), and toString() returns the target
      // as received. Do not rely on it for a target starting with "//": on JDK 25.0.5 (the CI JDK;
      // 25.0.2 still dispatched it) the server answers such a target with 400 before any handler
      // runs. SsrfSafeWebhookTransportTlsIntegrationTest reads it from a raw TLS socket instead.
      String requestTarget = exchange.getRequestURI().toString();
      requests.add(
          new RecordedRequest(
              exchange.getRequestMethod(),
              requestTarget,
              exchange.getProtocol(),
              exchange.getRequestURI().getRawPath(),
              exchange.getRequestURI().getRawQuery(),
              exchange.getRequestHeaders(),
              body,
              Instant.now(),
              requestedServerNames(session),
              session.getProtocol(),
              exchange.getRemoteAddress()));
      respond(exchange, scriptFor(requestTarget).next());
    }
  }

  private ReceiverScript scriptFor(String requestTarget) {
    int query = requestTarget.indexOf('?');
    String path = query < 0 ? requestTarget : requestTarget.substring(0, query);
    return pathScripts.getOrDefault(path, script);
  }

  private void respond(HttpExchange exchange, ScriptedResponse response) throws IOException {
    if (!hold(response.release())
        || !pause(response.headerDelay())
        || response.closeWithoutResponse()) {
      // Closing the exchange before the response headers were sent closes the connection.
      return;
    }
    Headers headers = exchange.getResponseHeaders();
    response.headers().forEach((name, values) -> headers.put(name, new ArrayList<>(values)));
    byte[] body = response.body();
    if (body.length == 0) {
      exchange.sendResponseHeaders(response.status(), -1);
      return;
    }
    // A response length of 0 makes the server send the body with Transfer-Encoding: chunked.
    exchange.sendResponseHeaders(
        response.status(), response.chunkedTransferEncoding() ? 0 : body.length);
    OutputStream output = exchange.getResponseBody();
    int chunk = response.bodyChunkSize() > 0 ? response.bodyChunkSize() : body.length;
    for (int offset = 0; offset < body.length; offset += chunk) {
      if (offset > 0 && !pause(response.bodyChunkDelay())) {
        return;
      }
      output.write(body, offset, Math.min(chunk, body.length - offset));
      output.flush();
    }
    output.close();
  }

  /**
   * Waits until {@code release} is open, if there is one, unless the receiver closes first; returns
   * false if it closed.
   */
  private boolean hold(CountDownLatch release) {
    if (release == null) {
      return closed.getCount() > 0;
    }
    try {
      while (!release.await(HOLD_CHECK_INTERVAL.toNanos(), TimeUnit.NANOSECONDS)) {
        if (closed.getCount() == 0) {
          return false;
        }
      }
      return closed.getCount() > 0;
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Waits for {@code delay} unless the receiver closes first; returns false if it closed. */
  private boolean pause(Duration delay) {
    if (delay.isZero()) {
      return closed.getCount() > 0;
    }
    try {
      return !closed.await(delay.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static byte[] readCapped(InputStream input) throws IOException {
    byte[] kept = input.readNBytes(MAX_RECORDED_BODY_BYTES);
    input.transferTo(OutputStream.nullOutputStream());
    return kept;
  }

  private static List<String> requestedServerNames(SSLSession session) {
    if (!(session instanceof ExtendedSSLSession extended)) {
      return List.of();
    }
    return extended.getRequestedServerNames().stream().map(TlsReceiver::describe).toList();
  }

  private static String describe(SNIServerName name) {
    return name instanceof SNIHostName host
        ? host.getAsciiName()
        : "type-" + name.getType() + ":" + HexFormat.of().formatHex(name.getEncoded());
  }

  private static SSLContext serverContext(KeyStore keys, char[] password)
      throws GeneralSecurityException {
    KeyManagerFactory keyManagers =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(keys, password);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(keyManagers.getKeyManagers(), null, new SecureRandom());
    return context;
  }

  private static String requirePath(String path) {
    if (path == null || !path.startsWith("/")) {
      throw new IllegalArgumentException("Path must start with '/': " + path);
    }
    return path;
  }

  /** Restricts protocols and installs the recording SNI matcher for every connection. */
  private final class RecordingConfigurator extends HttpsConfigurator {

    RecordingConfigurator(SSLContext context) {
      super(context);
    }

    @Override
    public void configure(HttpsParameters parameters) {
      SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
      ssl.setProtocols(PROTOCOLS.clone());
      ssl.setSNIMatchers(List.of(new RecordingSniMatcher()));
      parameters.setSSLParameters(ssl);
    }
  }

  /** Accepts every requested host name and records it. */
  private final class RecordingSniMatcher extends SNIMatcher {

    RecordingSniMatcher() {
      super(StandardConstants.SNI_HOST_NAME);
    }

    @Override
    public boolean matches(SNIServerName serverName) {
      handshakeServerNames.add(describe(serverName));
      return true;
    }
  }
}
