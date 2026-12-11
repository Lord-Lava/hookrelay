package com.hookrelay.testsupport.keycloak;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A loopback HTTP stub in front of the real Keycloak JWKS endpoint that can answer late (scenario
 * S-A3 of {@code docs/verification/phase-a-identity.md}, remediation step R9.1): every {@code GET}
 * is forwarded to Keycloak's backchannel JWKS and its answer returned unchanged, after {@link
 * #delay(Duration)}. It records when each fetch arrived, so a test can count the backend's fetches.
 *
 * <p>The delay is a bounded wait on a latch that {@link #close()} releases (no sleep), so closing
 * never waits for a held answer. Handlers run on virtual threads. The stub binds {@code 127.0.0.1}
 * on an ephemeral port and serves {@value #PATH}.
 */
public final class DelayedJwksProxy implements AutoCloseable {

  public static final String PATH = "/certs";

  private static final Duration SHUTDOWN_BOUND = Duration.ofSeconds(5);

  private final String upstream;
  private final HttpServer server;
  private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
  private final CountDownLatch closing = new CountDownLatch(1);
  private final AtomicReference<Duration> delay = new AtomicReference<>(Duration.ZERO);
  private final List<Instant> fetches = new CopyOnWriteArrayList<>();

  private DelayedJwksProxy(String upstream) throws IOException {
    this.upstream = upstream;
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16);
    server.setExecutor(handlers);
    server.createContext(PATH, this::handle);
    server.start();
  }

  /** Starts a stub that forwards to {@code upstreamJwksUrl}. */
  public static DelayedJwksProxy start(String upstreamJwksUrl) {
    try {
      return new DelayedJwksProxy(upstreamJwksUrl);
    } catch (IOException exception) {
      throw new UncheckedIOException("Could not start the JWKS stub", exception);
    }
  }

  /** The stub's JWKS URL. */
  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + PATH;
  }

  /** Answers every later fetch {@code value} late; {@link Duration#ZERO} answers at once. */
  public void delay(Duration value) {
    delay.set(value);
  }

  /** When each fetch arrived, in arrival order. */
  public List<Instant> fetches() {
    return List.copyOf(fetches);
  }

  /** Fetches that arrived at or after {@code since}. */
  public long fetchesSince(Instant since) {
    return fetches.stream().filter(fetch -> !fetch.isBefore(since)).count();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      fetches.add(Instant.now());
      Duration wait = delay.get();
      if (!wait.isZero() && closing.await(wait.toMillis(), TimeUnit.MILLISECONDS)) {
        exchange.sendResponseHeaders(503, -1);
        return;
      }
      HttpResponse<String> keys = KeycloakHttp.get(upstream, Map.of());
      byte[] body = keys.body().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(keys.statusCode(), body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (IOException clientGone) {
      // The backend gave up (its read timeout) before the late answer: expected for S-A3.
    }
  }

  @Override
  public void close() {
    closing.countDown();
    server.stop(0);
    BoundedShutdown.stopOrFail(handlers, SHUTDOWN_BOUND);
  }
}
