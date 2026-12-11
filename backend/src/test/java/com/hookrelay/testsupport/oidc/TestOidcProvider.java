package com.hookrelay.testsupport.oidc;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.test.context.DynamicPropertyRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * A minimal OpenID Connect provider for console tests (step A.2 of {@code docs/AUTH_PLAN.md}, H.6),
 * on a loopback {@link HttpServer} ({@code com.sun.net.httpserver}, permitted in test code by
 * AGENTS.md section 3.4).
 *
 * <ul>
 *   <li>One RSA-2048 key pair per JVM, published under key ID {@value #KEY_ID} at {@code /jwks};
 *       {@code /userinfo} answers configurable live claims per subject ({@link #userInfo}) or a 5xx
 *       ({@link #userInfoFailing}); {@code <issuer>/.well-known/openid-configuration} is a minimal
 *       discovery document. The backend derives the userinfo URI as the {@code userinfo} sibling of
 *       the JWKS URI, which {@code /jwks} and {@code /userinfo} are.
 *   <li>{@link #token()} mints Keycloak-shaped access tokens (RS256) with any claim changed or
 *       removed, and deliberately broken ones: unsigned ({@code alg: none}), HS256 keyed with the
 *       public key, signed by an unknown key.
 *   <li>It counts the JWKS and userinfo requests and keeps the JWKS request times, and can be made
 *       unreachable ({@link #unreachable()}: the listener is closed, so connections are refused)
 *       and reachable again on the same port.
 *   <li>A slow JWKS endpoint: {@link #holdJwks()} holds every JWKS answer until {@link
 *       #releaseJwks()} (at most {@link #MAX_HOLD}; a bounded latch wait, not a sleep). A key
 *       rotation: {@link #publishRotatedKey()} adds a second key, {@value #ROTATED_KEY_ID}, to the
 *       published set; {@link TokenBuilder#signWithRotatedKey()} signs with it.
 * </ul>
 *
 * <p>Requests are handled on virtual threads, so a held JWKS answer delays no other endpoint.
 */
public final class TestOidcProvider implements AutoCloseable {

  /** The audience of the API ({@code hookrelay.console.oidc.audience} default). */
  public static final String AUDIENCE = "hookrelay-api";

  /** The dashboard client ({@code hookrelay.console.oidc.authorized-party} default). */
  public static final String AUTHORIZED_PARTY = "hookrelay-dashboard";

  /** The key ID of the published signing key. */
  public static final String KEY_ID = "test-signing-key";

  /** The key ID of the key {@link #publishRotatedKey()} publishes. */
  public static final String ROTATED_KEY_ID = "test-rotated-key";

  /** The longest a held JWKS answer waits for {@link #releaseJwks()}. */
  public static final Duration MAX_HOLD = Duration.ofSeconds(30);

  private static final KeyPair KEYS = rsaKeyPair();

  /** A key pair published only after {@link #publishRotatedKey()}. */
  private static final KeyPair ROTATED_KEYS = rsaKeyPair();

  /** A second key pair, never published: tokens signed with it carry an unknown key ID. */
  private static final KeyPair UNKNOWN_KEYS = rsaKeyPair();

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration REBIND_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration SHUTDOWN_BOUND = Duration.ofSeconds(5);

  private final AtomicInteger jwksRequests = new AtomicInteger();
  private final AtomicInteger userInfoRequests = new AtomicInteger();
  private final List<Instant> jwksRequestTimes = new CopyOnWriteArrayList<>();
  private final Map<String, Map<String, Object>> userInfo = new ConcurrentHashMap<>();
  private volatile boolean userInfoFailing;
  private volatile boolean rotatedKeyPublished;
  private volatile CountDownLatch jwksHold = new CountDownLatch(0);
  private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
  private volatile HttpServer server;
  private final int port;

  private TestOidcProvider() {
    this.server = bind(0);
    this.port = server.getAddress().getPort();
  }

  /** Starts a provider on an ephemeral loopback port. */
  public static TestOidcProvider start() {
    return new TestOidcProvider();
  }

  // ==================== ENDPOINTS ====================

  public String baseUrl() {
    return "http://127.0.0.1:" + port;
  }

  /** The issuer every minted token carries unless changed. */
  public String issuer() {
    return baseUrl() + "/realms/test";
  }

  public String jwksUri() {
    return baseUrl() + "/jwks";
  }

  public String userInfoUri() {
    return baseUrl() + "/userinfo";
  }

  /**
   * Registers the console with this provider: {@code hookrelay.console.enabled}, the issuer and the
   * JWKS URI. Audience and authorized party keep their defaults ({@link #AUDIENCE}, {@link
   * #AUTHORIZED_PARTY}).
   */
  public void register(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.enabled", () -> "true");
    registry.add("hookrelay.console.oidc.issuer", this::issuer);
    registry.add("hookrelay.console.oidc.jwks-uri", this::jwksUri);
  }

  // ==================== STATE ====================

  public int jwksRequests() {
    return jwksRequests.get();
  }

  public List<Instant> jwksRequestTimes() {
    return List.copyOf(jwksRequestTimes);
  }

  public int userInfoRequests() {
    return userInfoRequests.get();
  }

  /** The live claims {@code /userinfo} answers for {@code subject} from now on. */
  public void userInfo(String subject, String email, boolean emailVerified, String name) {
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("sub", subject);
    claims.put("email", email);
    claims.put("email_verified", emailVerified);
    claims.put("name", name);
    userInfo.put(subject, claims);
  }

  /** Whether {@code /userinfo} answers 503 (JWKS is unaffected). */
  public void userInfoFailing(boolean failing) {
    this.userInfoFailing = failing;
  }

  /** Closes the listener: every endpoint now refuses connections. */
  public synchronized void unreachable() {
    HttpServer current = server;
    if (current != null) {
      current.stop(0);
      server = null;
    }
  }

  /** Listens again on the same port. */
  public synchronized void reachable() {
    if (server == null) {
      server = bind(port);
    }
  }

  public boolean isReachable() {
    return server != null;
  }

  /**
   * Holds every JWKS answer from now on until {@link #releaseJwks()}; requests are still counted.
   */
  public void holdJwks() {
    jwksHold = new CountDownLatch(1);
  }

  /** Answers the held JWKS requests and every later one at once. */
  public void releaseJwks() {
    jwksHold.countDown();
  }

  /** Publishes {@value #ROTATED_KEY_ID} beside the current key, as a Keycloak key rotation does. */
  public void publishRotatedKey() {
    rotatedKeyPublished = true;
  }

  @Override
  public synchronized void close() {
    releaseJwks();
    unreachable();
    BoundedShutdown.stopOrFail(handlers, SHUTDOWN_BOUND);
  }

  // ==================== TOKENS ====================

  /** A valid Keycloak-shaped access token of a new subject, until changed. */
  public TokenBuilder token() {
    return new TokenBuilder(this);
  }

  /** The public key of the published signing key. */
  public static RSAPublicKey publicKey() {
    return (RSAPublicKey) KEYS.getPublic();
  }

  /** The published JWK set. */
  public static JWKSet jwkSet() {
    return new JWKSet(
        new RSAKey.Builder(publicKey())
            .keyID(KEY_ID)
            .keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.RS256)
            .build());
  }

  /** Builds one token; every setter returns the builder. */
  public static final class TokenBuilder {

    private final Map<String, Object> claims = new LinkedHashMap<>();
    private final Set<String> removed = new HashSet<>();
    private String keyId = KEY_ID;

    private TokenBuilder(TestOidcProvider provider) {
      Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      String subject = UUID.randomUUID().toString();
      claims.put("exp", now.plus(Duration.ofMinutes(5)));
      claims.put("iat", now);
      claims.put("jti", UUID.randomUUID().toString());
      claims.put("iss", provider.issuer());
      claims.put("aud", List.of(AUDIENCE, "account"));
      claims.put("sub", subject);
      claims.put("typ", "Bearer");
      claims.put("azp", AUTHORIZED_PARTY);
      claims.put("sid", UUID.randomUUID().toString());
      claims.put("scope", "openid email profile");
      claims.put("email_verified", true);
      claims.put("name", "Dev Example");
      claims.put("preferred_username", "dev-" + subject.substring(0, 8) + "@example.com");
      claims.put("email", "dev-" + subject.substring(0, 8) + "@example.com");
    }

    public TokenBuilder claim(String name, Object value) {
      claims.put(name, value);
      removed.remove(name);
      return this;
    }

    public TokenBuilder without(String name) {
      removed.add(name);
      return this;
    }

    public TokenBuilder subject(String subject) {
      return claim("sub", subject);
    }

    public TokenBuilder issuedAt(Instant issuedAt) {
      return claim("iat", issuedAt);
    }

    public TokenBuilder expiresAt(Instant expiresAt) {
      return claim("exp", expiresAt);
    }

    public TokenBuilder notBefore(Instant notBefore) {
      return claim("nbf", notBefore);
    }

    public TokenBuilder email(String email) {
      return claim("email", email);
    }

    public TokenBuilder emailVerified(boolean emailVerified) {
      return claim("email_verified", emailVerified);
    }

    public TokenBuilder name(String name) {
      return claim("name", name);
    }

    public TokenBuilder keyId(String keyId) {
      this.keyId = keyId;
      return this;
    }

    /** The token's subject. */
    public String subject() {
      return (String) claims.get("sub");
    }

    /** The token's {@code iat}. */
    public Instant issuedAt() {
      return (Instant) claims.get("iat");
    }

    /** RS256 with the published key, header {@code typ: JWT} (as Keycloak signs). */
    public String sign() {
      return sign((RSAPrivateKey) KEYS.getPrivate());
    }

    /**
     * RS256 with the key of {@link TestOidcProvider#publishRotatedKey()}, under {@value
     * TestOidcProvider#ROTATED_KEY_ID}.
     */
    public String signWithRotatedKey() {
      keyId = ROTATED_KEY_ID;
      return sign((RSAPrivateKey) ROTATED_KEYS.getPrivate());
    }

    /** RS256 with a key the JWKS does not contain, under a random key ID unless one was set. */
    public String signWithUnknownKey() {
      if (KEY_ID.equals(keyId)) {
        keyId = "unknown-" + UUID.randomUUID();
      }
      return sign((RSAPrivateKey) UNKNOWN_KEYS.getPrivate());
    }

    /** {@code alg: none}, no signature. */
    public String unsigned() {
      return new PlainJWT(claimsSet()).serialize();
    }

    /** HS256 keyed with the encoded RSA public key: the key-confusion attack. */
    public String hs256WithPublicKey() {
      try {
        SignedJWT jwt =
            new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256)
                    .keyID(keyId)
                    .type(JOSEObjectType.JWT)
                    .build(),
                claimsSet());
        jwt.sign(new MACSigner(publicKey().getEncoded()));
        return jwt.serialize();
      } catch (JOSEException failure) {
        throw new IllegalStateException(failure);
      }
    }

    private String sign(RSAPrivateKey key) {
      try {
        SignedJWT jwt =
            new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .keyID(keyId)
                    .type(JOSEObjectType.JWT)
                    .build(),
                claimsSet());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
      } catch (JOSEException failure) {
        throw new IllegalStateException(failure);
      }
    }

    private JWTClaimsSet claimsSet() {
      JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder();
      claims.forEach((name, value) -> {
        if (!removed.contains(name)) {
          builder.claim(name, value instanceof Instant instant ? Date.from(instant) : value);
        }
      });
      return builder.build();
    }
  }

  // ==================== SERVER ====================

  private HttpServer bind(int requestedPort) {
    long deadline = System.nanoTime() + REBIND_TIMEOUT.toNanos();
    while (true) {
      try {
        HttpServer created =
            HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), requestedPort), 0);
        created.setExecutor(handlers);
        created.createContext("/jwks", this::jwks);
        created.createContext("/userinfo", this::userInfo);
        created.createContext("/realms/test/.well-known/openid-configuration", this::discovery);
        created.start();
        return created;
      } catch (BindException portStillClosing) {
        if (System.nanoTime() > deadline) {
          throw new UncheckedIOException(portStillClosing);
        }
        Thread.onSpinWait();
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
  }

  private void jwks(HttpExchange exchange) throws IOException {
    jwksRequests.incrementAndGet();
    jwksRequestTimes.add(Instant.now());
    try {
      if (!jwksHold.await(MAX_HOLD.toMillis(), TimeUnit.MILLISECONDS)) {
        exchange.sendResponseHeaders(503, -1);
        exchange.close();
        return;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      exchange.close();
      return;
    }
    JWKSet published =
        rotatedKeyPublished
            ? new JWKSet(List.of(jwkSet().getKeys().getFirst(), rotatedKey()))
            : jwkSet();
    try {
      respond(exchange, 200, published.toString(true));
    } catch (IOException clientGone) {
      // The backend gave up (its read timeout) before a held answer: expected for a slow JWKS.
    }
  }

  private static RSAKey rotatedKey() {
    return new RSAKey.Builder((RSAPublicKey) ROTATED_KEYS.getPublic())
        .keyID(ROTATED_KEY_ID)
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.RS256)
        .build();
  }

  private void userInfo(HttpExchange exchange) throws IOException {
    userInfoRequests.incrementAndGet();
    if (userInfoFailing) {
      respond(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
      return;
    }
    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
    Map<String, Object> claims = null;
    if (authorization != null && authorization.startsWith("Bearer ")) {
      try {
        String subject = SignedJWT.parse(authorization.substring(7)).getJWTClaimsSet().getSubject();
        claims = subject == null ? null : userInfo.get(subject);
      } catch (ParseException malformed) {
        claims = null;
      }
    }
    if (claims == null) {
      respond(exchange, 401, "{\"error\":\"invalid_token\"}");
      return;
    }
    respond(exchange, 200, JSON.writeValueAsString(claims));
  }

  private void discovery(HttpExchange exchange) throws IOException {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("issuer", issuer());
    document.put("jwks_uri", jwksUri());
    document.put("userinfo_endpoint", userInfoUri());
    document.put("id_token_signing_alg_values_supported", new ArrayList<>(List.of("RS256")));
    respond(exchange, 200, JSON.writeValueAsString(document));
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream output = exchange.getResponseBody()) {
      output.write(bytes);
    }
  }

  private static KeyPair rsaKeyPair() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return generator.generateKeyPair();
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
