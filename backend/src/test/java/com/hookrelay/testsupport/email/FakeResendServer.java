package com.hookrelay.testsupport.email;

import com.hookrelay.testsupport.tls.TestCertificates;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * An in-process fake of Resend's send API for tests ({@code docs/EMAIL_PLAN.md} Sections 17 and
 * 18): HTTPS on {@code 127.0.0.1} with the test certificates ({@code com.sun.net.httpserver},
 * permitted in test code by AGENTS.md section 3.4), so clients connect to {@link #baseUrl()} and
 * trust {@link TestCertificates#clientSslContext()}.
 *
 * <p>Default behaviour, Resend's documented semantics: {@code POST /emails} with {@code
 * Authorization: Bearer <apiKey>} and a {@code User-Agent}; the first request of an idempotency key
 * is delivered (one {@link #mailbox()} entry, {@code 200 {"id": ...}}); a repeat with the same body
 * answers the same ID without a new entry; a repeat with another body answers {@code 409
 * invalid_idempotent_request}. A missing or wrong key answers {@code 401}, a missing User-Agent
 * {@code 403}. Scripted answers ({@link #script}) are served first, in order; each request,
 * scripted or not, is recorded ({@link #requests()}).
 */
public final class FakeResendServer implements AutoCloseable {

  private static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");

  private final HttpsServer server;
  private final ExecutorService executor;
  private final String apiKey;
  private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
  private final List<Delivered> mailbox = new CopyOnWriteArrayList<>();
  private final Map<String, Delivered> byKey = new ConcurrentHashMap<>();
  private final ConcurrentLinkedQueue<Answer> script = new ConcurrentLinkedQueue<>();
  private final CountDownLatch closed = new CountDownLatch(1);

  private FakeResendServer(String apiKey) throws IOException, GeneralSecurityException {
    this.apiKey = apiKey;
    server = HttpsServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
    SSLContext context = serverContext();
    server.setHttpsConfigurator(
        new HttpsConfigurator(context) {
          @Override
          public void configure(HttpsParameters parameters) {
            SSLParameters ssl = context.getDefaultSSLParameters();
            ssl.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            parameters.setSSLParameters(ssl);
          }
        });
    executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  /** Starts a fake that accepts {@code apiKey}. */
  public static FakeResendServer start(String apiKey) {
    try {
      return new FakeResendServer(Objects.requireNonNull(apiKey, "apiKey"));
    } catch (IOException failed) {
      throw new UncheckedIOException("The fake Resend server could not start", failed);
    } catch (GeneralSecurityException failed) {
      throw new IllegalStateException("The test key material is unusable", failed);
    }
  }

  /** {@code https://127.0.0.1:<port>}. */
  public String baseUrl() {
    return "https://127.0.0.1:" + server.getAddress().getPort();
  }

  /** Every request received, in order. */
  public List<RecordedRequest> requests() {
    return List.copyOf(requests);
  }

  /** The messages delivered: one per idempotency key (or per request without a key). */
  public List<Delivered> mailbox() {
    return List.copyOf(mailbox);
  }

  /**
   * Forgets every request, delivered message, idempotency key and scripted answer, for a test that
   * shares the fake with others. Not for use while a request is in flight.
   */
  public void reset() {
    script.clear();
    requests.clear();
    mailbox.clear();
    byKey.clear();
  }

  /** Requests whose {@code Idempotency-Key} is {@code key}, in order. */
  public List<RecordedRequest> requestsWithKey(String key) {
    return requests.stream()
        .filter(request -> key.equals(request.header("idempotency-key")))
        .toList();
  }

  /** Serves {@code answers} before the default behaviour, in order, one per request. */
  public void script(Answer... answers) {
    script.addAll(Arrays.asList(answers));
  }

  @Override
  public void close() {
    closed.countDown();
    server.stop(0);
    executor.shutdownNow();
    try {
      executor.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  // ==================== HANDLING ====================

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      byte[] body = exchange.getRequestBody().readAllBytes();
      Map<String, String> headers = new LinkedHashMap<>();
      exchange
          .getRequestHeaders()
          .forEach((name, values) ->
              headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
      RecordedRequest recorded =
          new RecordedRequest(
              exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(), headers, body);
      requests.add(recorded);
      Answer scripted = script.poll();
      if (scripted != null) {
        serve(exchange, scripted);
        return;
      }
      serve(exchange, resend(recorded));
    }
  }

  /** Resend's documented behaviour for a request no script answered. */
  private Answer resend(RecordedRequest request) {
    if (!"POST".equals(request.method()) || !"/emails".equals(request.path())) {
      return Answer.error(404, "not_found");
    }
    if (!("Bearer " + apiKey).equals(request.header("authorization"))) {
      return Answer.error(401, "validation_error");
    }
    if (request.header("user-agent") == null) {
      return Answer.error(403, "validation_error");
    }
    String key = request.header("idempotency-key");
    String digest = sha256(request.body());
    if (key == null) {
      Delivered delivered = new Delivered(UUID.randomUUID().toString(), null, request.body());
      mailbox.add(delivered);
      return Answer.ok(delivered.id());
    }
    Delivered fresh = new Delivered(UUID.randomUUID().toString(), key, request.body());
    Delivered existing = byKey.putIfAbsent(key, fresh);
    if (existing == null) {
      mailbox.add(fresh);
      return Answer.ok(fresh.id());
    }
    return sha256(existing.body()).equals(digest)
        ? Answer.ok(existing.id())
        : Answer.error(409, "invalid_idempotent_request");
  }

  private void serve(HttpExchange exchange, Answer answer) throws IOException {
    if (answer.hold() != null) {
      try {
        answer.hold().await(30, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    if (!answer.delay().isZero()) {
      awaitClosedFor(answer.delay());
    }
    if (answer.dropConnection()) {
      exchange.close();
      return;
    }
    answer.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    byte[] body = answer.body();
    if (!answer.stallAfterBody().isZero()) {
      exchange.sendResponseHeaders(answer.status(), body.length + 1L);
      try (OutputStream output = exchange.getResponseBody()) {
        output.write(body);
        output.flush();
        if (!awaitClosedFor(answer.stallAfterBody())) {
          output.write('x');
        }
      } catch (IOException aborted) {
        // the client aborted the connection: what the test wants to see
      }
      return;
    }
    exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
    if (body.length == 0) {
      return;
    }
    try (OutputStream output = exchange.getResponseBody()) {
      if (answer.dripInterval().isZero()) {
        output.write(body);
        return;
      }
      for (byte single : body) {
        output.write(single);
        output.flush();
        if (awaitClosedFor(answer.dripInterval())) {
          return;
        }
      }
    }
  }

  /** Waits for {@code duration} or until the fake closes; true when it closed. */
  private boolean awaitClosedFor(Duration duration) {
    try {
      return closed.await(duration.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return true;
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException(missing);
    }
  }

  private static SSLContext serverContext() throws GeneralSecurityException {
    KeyStore keys = TestCertificates.receiverKeyStore();
    KeyManagerFactory factory =
        KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    factory.init(keys, TestCertificates.keyStorePassword());
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(factory.getKeyManagers(), null, null);
    return context;
  }

  // ==================== VALUES ====================

  /**
   * One request as received.
   *
   * @param method the method
   * @param path the raw path
   * @param headers the headers, lower-case names, values joined by commas
   * @param body the body
   */
  public record RecordedRequest(
      String method, String path, Map<String, String> headers, byte[] body) {

    /** The header's value, or null. */
    public String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /** The body as UTF-8 text. */
    public String bodyText() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  /**
   * One delivered message.
   *
   * @param id the ID the fake answered
   * @param idempotencyKey its key, or null
   * @param body the request body
   */
  public record Delivered(String id, String idempotencyKey, byte[] body) {}

  /**
   * One scripted answer.
   *
   * @param status the status
   * @param headers extra response headers
   * @param body the body
   * @param delay a wait before the headers
   * @param dripInterval when positive, the body is written one byte per interval
   * @param hold when set, the answer waits for it (at most 30 s)
   * @param dropConnection whether the connection is closed without an answer
   * @param stallAfterBody when positive, the body is announced one byte longer than written and the
   *     last byte is withheld this long (at most until the fake closes)
   */
  public record Answer(
      int status,
      Map<String, String> headers,
      byte[] body,
      Duration delay,
      Duration dripInterval,
      CountDownLatch hold,
      boolean dropConnection,
      Duration stallAfterBody) {

    /** {@code 200 {"id": id}}. */
    public static Answer ok(String id) {
      return json(200, "{\"id\":\"" + id + "\"}");
    }

    /** {@code status} with Resend's error body for {@code name}. */
    public static Answer error(int status, String name) {
      return json(
          status,
          "{\"statusCode\":" + status + ",\"message\":\"scripted\",\"name\":\"" + name + "\"}");
    }

    /** {@code status} with {@code body}. */
    public static Answer json(int status, String body) {
      return new Answer(
          status,
          Map.of(),
          body.getBytes(StandardCharsets.UTF_8),
          Duration.ZERO,
          Duration.ZERO,
          null,
          false,
          Duration.ZERO);
    }

    /** {@code status} with a body of {@code bytes} bytes of filler. */
    public static Answer oversized(int status, int bytes) {
      byte[] body = new byte[bytes];
      Arrays.fill(body, (byte) 'x');
      return new Answer(
          status, Map.of(), body, Duration.ZERO, Duration.ZERO, null, false, Duration.ZERO);
    }

    /**
     * This answer with its body announced one byte longer than written, the last byte withheld for
     * {@code stall}: a client that reads the whole body waits that long.
     */
    public Answer stallingAfterBody(Duration stall) {
      return new Answer(status, headers, body, delay, dripInterval, hold, dropConnection, stall);
    }

    /** Closes the connection without an answer. */
    public static Answer drop() {
      return new Answer(
          0, Map.of(), new byte[0], Duration.ZERO, Duration.ZERO, null, true, Duration.ZERO);
    }

    /** This answer with an extra header. */
    public Answer withHeader(String name, String value) {
      Map<String, String> merged = new LinkedHashMap<>(headers);
      merged.put(name, value);
      return new Answer(
          status, merged, body, delay, dripInterval, hold, dropConnection, stallAfterBody);
    }

    /** This answer after {@code wait}. */
    public Answer after(Duration wait) {
      return new Answer(
          status, headers, body, wait, dripInterval, hold, dropConnection, stallAfterBody);
    }

    /** This answer with its body written one byte per {@code interval}. */
    public Answer dripping(Duration interval) {
      return new Answer(
          status, headers, body, delay, interval, hold, dropConnection, stallAfterBody);
    }

    /** This answer once {@code latch} is counted down. */
    public Answer heldUntil(CountDownLatch latch) {
      return new Answer(
          status, headers, body, delay, dripInterval, latch, dropConnection, stallAfterBody);
    }
  }

  /** Recorded bodies of the requests, for byte comparisons. */
  public List<byte[]> bodies() {
    List<byte[]> bodies = new ArrayList<>();
    requests.forEach(request -> bodies.add(request.body()));
    return bodies;
  }
}
