package com.hookrelay.testsupport.keycloak;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.springframework.test.context.DynamicPropertyRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * The part of Keycloak's Admin REST API that account deletion uses ({@code docs/AUTH_PLAN.md} step
 * A.7, H.2), on a loopback {@link HttpServer} ({@code com.sun.net.httpserver}, permitted in test
 * code by AGENTS.md section 3.4): the token endpoint of realm {@value #REALM} for the client
 * credentials of {@value #CLIENT_ID} with a random, synthetic secret, and {@code GET} and {@code
 * DELETE /admin/realms/{realm}/users/{id}} over an in-memory user table.
 *
 * <p>Failure modes for the tests: {@link #available(boolean)} answers {@code 503} to everything
 * (Keycloak down), {@link #rejectNextAdminRequests} answers the next admin requests {@code 401} (an
 * expired or revoked token), {@link #holdResponses} keeps admin answers back until a latch opens (a
 * timeout without a sleep), and {@link #beforeDelete} runs a test's check while a deletion is being
 * answered. Every request is recorded as {@code "<METHOD> <path>"}; tokens and the secret are
 * synthetic and never leave the test.
 */
public final class KeycloakAdminStub implements AutoCloseable {

  /** The realm the backend manages ({@code hookrelay.console.keycloak-admin.realm} default). */
  public static final String REALM = "hookrelay";

  /** The service-account client ({@code hookrelay.console.keycloak-admin.client-id} default). */
  public static final String CLIENT_ID = "hookrelay-backend-admin";

  private static final String TOKEN_PATH = "/realms/" + REALM + "/protocol/openid-connect/token";
  private static final String USERS_PATH = "/admin/realms/" + REALM + "/users/";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Duration HOLD_LIMIT = Duration.ofSeconds(30);

  private final HttpServer server;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final String clientSecret = randomToken();
  private final Map<String, StubUser> users = new ConcurrentHashMap<>();
  private final Set<String> issuedTokens = ConcurrentHashMap.newKeySet();
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger tokenRequests = new AtomicInteger();
  private final AtomicInteger rejectNext = new AtomicInteger();
  private volatile boolean available = true;
  private volatile int tokenLifetimeSeconds = 300;
  private volatile CountDownLatch hold;
  private volatile CountDownLatch holdDeletes;
  private final AtomicInteger failDeletes = new AtomicInteger();
  private volatile Consumer<String> beforeDelete = subject -> {};

  private KeycloakAdminStub() {
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  /** Starts a stub on an ephemeral loopback port. */
  public static KeycloakAdminStub start() {
    return new KeycloakAdminStub();
  }

  // ==================== CONFIGURATION ====================

  /** {@code http://127.0.0.1:<port>}, Keycloak's origin as the backend sees it. */
  public String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** The client secret this stub accepts. */
  public String clientSecret() {
    return clientSecret;
  }

  /** Points {@code hookrelay.console.keycloak-admin.*} at this stub. */
  public void register(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.keycloak-admin.base-url", this::baseUrl);
    registry.add("hookrelay.console.keycloak-admin.client-secret", this::clientSecret);
  }

  // ==================== STATE ====================

  /** Adds or replaces the user {@code subject} with its email and verification flag. */
  public void putUser(String subject, String email, boolean emailVerified) {
    users.put(subject, new StubUser(email, emailVerified));
  }

  /** Whether Keycloak still has the user. */
  public boolean hasUser(String subject) {
    return users.containsKey(subject);
  }

  /** {@code false}: every request is answered {@code 503}. */
  public void available(boolean available) {
    this.available = available;
  }

  /** The {@code expires_in} of the next tokens. */
  public void tokenLifetimeSeconds(int seconds) {
    this.tokenLifetimeSeconds = seconds;
  }

  /** Answers the next {@code count} admin requests {@code 401}. */
  public void rejectNextAdminRequests(int count) {
    rejectNext.set(count);
  }

  /** Keeps admin answers back until {@code release} opens (at most 30 s), or stops holding. */
  public void holdResponses(CountDownLatch release) {
    this.hold = release;
  }

  /** Keeps {@code DELETE} answers back until {@code release} opens (at most 30 s), or stops. */
  public void holdDeletes(CountDownLatch release) {
    this.holdDeletes = release;
  }

  /** Answers the next {@code count} {@code DELETE} requests {@code 503} (the user stays). */
  public void failNextDeletes(int count) {
    failDeletes.set(count);
  }

  /** Runs {@code check} with the subject while a {@code DELETE} of an existing user is answered. */
  public void beforeDelete(Consumer<String> check) {
    this.beforeDelete = check;
  }

  public int tokenRequests() {
    return tokenRequests.get();
  }

  /** Every access token this stub issued (to prove that none of them reaches a log). */
  public Set<String> issuedTokens() {
    return Set.copyOf(issuedTokens);
  }

  /** Every request so far, {@code "<METHOD> <path>"}, in order. */
  public List<String> requests() {
    return List.copyOf(requests);
  }

  /** The admin requests of {@code method} for {@code subject}. */
  public long adminRequests(String method, String subject) {
    String line = method + " " + USERS_PATH + subject;
    return requests.stream().filter(line::equals).count();
  }

  /** Back to an available stub without users, recordings, holds or hooks. */
  public void reset() {
    users.clear();
    requests.clear();
    tokenRequests.set(0);
    rejectNext.set(0);
    available = true;
    tokenLifetimeSeconds = 300;
    hold = null;
    holdDeletes = null;
    failDeletes.set(0);
    beforeDelete = subject -> {};
  }

  @Override
  public void close() {
    server.stop(0);
    executor.close();
  }

  // ==================== HANDLER ====================

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      String path = exchange.getRequestURI().getRawPath();
      String method = exchange.getRequestMethod();
      requests.add(method + " " + path);
      if (!available) {
        send(exchange, 503, "{\"error\":\"unavailable\"}");
      } else if (path.equals(TOKEN_PATH) && method.equals("POST")) {
        token(exchange);
      } else if (path.startsWith(USERS_PATH)) {
        user(
            exchange,
            method,
            URLDecoder.decode(path.substring(USERS_PATH.length()), StandardCharsets.UTF_8));
      } else {
        send(exchange, 404, "{\"error\":\"not found\"}");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void token(HttpExchange exchange) throws IOException {
    tokenRequests.incrementAndGet();
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String expected =
        "Basic "
            + Base64.getEncoder()
                .encodeToString((CLIENT_ID + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
    if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))
        || !body.equals("grant_type=client_credentials")) {
      send(exchange, 401, "{\"error\":\"unauthorized_client\"}");
      return;
    }
    String accessToken = randomToken();
    issuedTokens.add(accessToken);
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("access_token", accessToken);
    answer.put("expires_in", tokenLifetimeSeconds);
    answer.put("token_type", "Bearer");
    send(exchange, 200, JSON.writeValueAsString(answer));
  }

  private void user(HttpExchange exchange, String method, String subject)
      throws IOException, InterruptedException {
    CountDownLatch latch = method.equals("DELETE") && holdDeletes != null ? holdDeletes : hold;
    if (latch != null && !latch.await(HOLD_LIMIT.toSeconds(), TimeUnit.SECONDS)) {
      send(exchange, 504, "{\"error\":\"held too long\"}");
      return;
    }
    if (method.equals("DELETE") && failDeletes.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
      send(exchange, 503, "{\"error\":\"unavailable\"}");
      return;
    }
    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
    boolean rejected = rejectNext.getAndUpdate(count -> Math.max(0, count - 1)) > 0;
    if (rejected
        || authorization == null
        || !authorization.startsWith("Bearer ")
        || !issuedTokens.contains(authorization.substring("Bearer ".length()))) {
      send(exchange, 401, "{\"error\":\"HTTP 401 Unauthorized\"}");
      return;
    }
    StubUser user = users.get(subject);
    if (user == null) {
      send(exchange, 404, "{\"error\":\"User not found\"}");
      return;
    }
    switch (method) {
      case "GET" -> {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("id", subject);
        answer.put("username", user.email() == null ? subject : user.email());
        answer.put("enabled", true);
        if (user.email() != null) {
          answer.put("email", user.email());
        }
        answer.put("emailVerified", user.emailVerified());
        answer.put("firstName", "Dev");
        answer.put("lastName", "Example");
        send(exchange, 200, JSON.writeValueAsString(answer));
      }
      case "DELETE" -> {
        beforeDelete.accept(subject);
        users.remove(subject);
        exchange.sendResponseHeaders(204, -1);
      }
      default -> send(exchange, 405, "{\"error\":\"method not allowed\"}");
    }
  }

  private static void send(HttpExchange exchange, int status, String json) throws IOException {
    byte[] body = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, body.length);
    try (OutputStream output = exchange.getResponseBody()) {
      output.write(body);
    }
  }

  private static String randomToken() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** A stored user. */
  private record StubUser(String email, boolean emailVerified) {}
}
