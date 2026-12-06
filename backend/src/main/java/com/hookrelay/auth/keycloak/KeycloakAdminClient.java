package com.hookrelay.auth.keycloak;

import com.hookrelay.auth.console.ConsolePrincipalConverter;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleProperties.KeycloakAdmin;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Keycloak Admin REST API as account deletion uses it ({@code docs/AUTH_PLAN.md} step A.7, H.2;
 * ADR-032): {@link #getUser} ({@code GET /admin/realms/{realm}/users/{id}}, role {@code
 * view-users}) and {@link #deleteUser} ({@code DELETE} on the same path, role {@code
 * manage-users}), authenticated with an access token of the service account {@code
 * hookrelay-backend-admin}.
 *
 * <ul>
 *   <li><b>Transport.</b> A synchronous {@link RestClient} over Apache HttpClient 5 ({@link
 *       HttpComponentsClientHttpRequestFactory}): connect timeout {@value #CONNECT_TIMEOUT_SECONDS}
 *       s, response timeout {@value #RESPONSE_TIMEOUT_SECONDS} s, no redirect, no proxy, no
 *       automatic retry, no cookies, at most {@value #MAX_CONNECTIONS} connections, bodies of at
 *       most {@value #MAX_BODY_BYTES} bytes. The base URL is Keycloak's internal origin ({@code
 *       http://keycloak:8080}): plain HTTP on the internal network, the beta-only exception D-A18.
 *   <li><b>Token.</b> {@code POST /realms/{realm}/protocol/openid-connect/token} with {@code
 *       grant_type=client_credentials} and HTTP Basic client authentication (RFC 6749 section
 *       2.3.1), kept in memory until {@value #TOKEN_EXPIRY_MARGIN_SECONDS} s before {@code
 *       expires_in}. An admin request answered {@code 401} drops the token and is retried once with
 *       a new one.
 *   <li><b>Outcomes.</b> {@code 2xx} is success; {@code 404} is "no such user" ({@link #getUser}
 *       returns empty, {@link #deleteUser} counts it as deleted); everything else (a connection
 *       failure, a timeout, any other status, a second {@code 401}, a body that is too large or not
 *       the expected JSON, a client that is not configured) is {@link
 *       KeycloakAdminUnavailableException}. Each admin request counts once in {@value
 *       HookRelayMeters#CONSOLE_KEYCLOAK_ADMIN_REQUESTS}{@code {outcome}} ({@code success}, {@code
 *       not_found}, {@code failure}).
 *   <li><b>No network call in a transaction</b> (AGENTS.md rule 9): every call refuses to run while
 *       the calling thread has an active database transaction ({@link IllegalStateException}).
 *   <li><b>Secrets.</b> The client secret and the tokens are never logged; a log line carries a
 *       status code or an exception class name only.
 * </ul>
 */
public class KeycloakAdminClient implements AutoCloseable {

  /** Connect timeout of every request, in seconds (H.2). */
  static final long CONNECT_TIMEOUT_SECONDS = 2;

  /** Response timeout of every request, in seconds (H.2). */
  static final long RESPONSE_TIMEOUT_SECONDS = 5;

  /** A token is renewed this long before it expires, in seconds. */
  static final long TOKEN_EXPIRY_MARGIN_SECONDS = 30;

  /** Largest token or user document accepted, in bytes. */
  static final int MAX_BODY_BYTES = 64 * 1024;

  /** Connections of the pool; deletions are rare and sequential per user. */
  static final int MAX_CONNECTIONS = 4;

  private static final Logger LOG = LoggerFactory.getLogger(KeycloakAdminClient.class);

  private static final String USER_PATH = "/admin/realms/{realm}/users/{id}";
  private static final String TOKEN_PATH = "/realms/{realm}/protocol/openid-connect/token";
  private static final String CLIENT_CREDENTIALS = "grant_type=client_credentials";

  private final KeycloakAdmin settings;
  private final ObjectMapper mapper;
  private final Clock clock;
  private final CloseableHttpClient httpClient;
  private final RestClient client;
  private final Counter success;
  private final Counter notFound;
  private final Counter failure;
  private final Object tokenLock = new Object();
  private volatile CachedToken token;

  /** The production client: H.2's timeouts on the system clock. */
  @Autowired
  public KeycloakAdminClient(
      ConsoleProperties properties, ObjectMapper mapper, MeterRegistry registry) {
    this(
        properties.keycloakAdmin(),
        mapper,
        registry,
        Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS),
        Duration.ofSeconds(RESPONSE_TIMEOUT_SECONDS),
        Clock.systemUTC());
  }

  /** A client with other timeouts and clock, for tests. */
  KeycloakAdminClient(
      KeycloakAdmin settings,
      ObjectMapper mapper,
      MeterRegistry registry,
      Duration connectTimeout,
      Duration responseTimeout,
      Clock clock) {
    this.settings = settings;
    this.mapper = mapper;
    this.clock = clock;
    success = outcome(registry, "success");
    notFound = outcome(registry, "not_found");
    failure = outcome(registry, "failure");
    if (!settings.configured()) {
      httpClient = null;
      client = null;
      LOG.warn(
          "hookrelay.console.keycloak-admin is not configured: account deletions stay"
              + " DELETION_PENDING until it is");
      return;
    }
    httpClient = httpClient(connectTimeout, responseTimeout);
    HttpComponentsClientHttpRequestFactory requestFactory =
        new HttpComponentsClientHttpRequestFactory(httpClient);
    requestFactory.setConnectionRequestTimeout(connectTimeout);
    requestFactory.setReadTimeout(responseTimeout);
    client =
        RestClient.builder().requestFactory(requestFactory).baseUrl(settings.baseUrl()).build();
  }

  /**
   * The user's live email, verification flag and name.
   *
   * @param subject the Keycloak user ID (the {@code sub} of its access tokens)
   * @return the user, or empty when Keycloak has no such user ({@code 404})
   * @throws KeycloakAdminUnavailableException when Keycloak cannot answer
   * @throws IllegalStateException inside a database transaction
   */
  public Optional<KeycloakUser> getUser(String subject) {
    Answer answer = admin(HttpMethod.GET, subject);
    if (answer.status() == 404) {
      return Optional.empty();
    }
    try {
      return Optional.of(user(subject, mapper.readTree(answer.body())));
    } catch (JacksonException malformed) {
      throw new KeycloakAdminUnavailableException("user document is not JSON", malformed);
    }
  }

  /**
   * Deletes the user.
   *
   * @param subject the Keycloak user ID
   * @return true when Keycloak deleted it now, false when it had no such user ({@code 404}, which
   *     counts as deleted: an earlier attempt or another instance deleted it)
   * @throws KeycloakAdminUnavailableException when Keycloak cannot answer
   * @throws IllegalStateException inside a database transaction
   */
  public boolean deleteUser(String subject) {
    return admin(HttpMethod.DELETE, subject).status() != 404;
  }

  @Override
  public void close() throws IOException {
    if (httpClient != null) {
      httpClient.close();
    }
  }

  // ==================== ADMIN REQUESTS ====================

  /** One admin request with the token refresh of a {@code 401}, counted once by its outcome. */
  private Answer admin(HttpMethod method, String subject) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "A Keycloak admin call must not run inside a database transaction");
    }
    if (subject == null || subject.isBlank()) {
      throw new IllegalArgumentException("A Keycloak user ID is required");
    }
    try {
      Answer answer = withToken(method, subject);
      if (answer.status() == 404) {
        notFound.increment();
        return answer;
      }
      if (answer.status() < 200 || answer.status() > 299) {
        LOG.warn("Keycloak admin API answered {} to {}", answer.status(), method);
        throw new KeycloakAdminUnavailableException("status " + answer.status());
      }
      success.increment();
      return answer;
    } catch (KeycloakAdminUnavailableException unavailable) {
      failure.increment();
      throw unavailable;
    }
  }

  private Answer withToken(HttpMethod method, String subject) {
    if (client == null) {
      throw new KeycloakAdminUnavailableException("not configured");
    }
    String bearer = accessToken();
    Answer answer = send(method, subject, bearer);
    if (answer.status() != 401) {
      return answer;
    }
    invalidate(bearer);
    return send(method, subject, accessToken());
  }

  private Answer send(HttpMethod method, String subject, String bearer) {
    try {
      return client
          .method(method)
          .uri(USER_PATH, settings.realm(), subject)
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer)
          .accept(MediaType.APPLICATION_JSON)
          .exchange((request, response) ->
              new Answer(response.getStatusCode().value(), readLimited(response.getBody())));
    } catch (RestClientException failed) {
      LOG.warn("Keycloak admin request {} failed: {}", method, failed.getClass().getSimpleName());
      throw new KeycloakAdminUnavailableException("request failed", failed);
    }
  }

  // ==================== TOKEN ====================

  /** The cached token while it is valid for more than the margin, otherwise a new one. */
  private String accessToken() {
    CachedToken cached = token;
    if (cached != null && clock.instant().isBefore(cached.renewAt())) {
      return cached.value();
    }
    synchronized (tokenLock) {
      cached = token;
      if (cached != null && clock.instant().isBefore(cached.renewAt())) {
        return cached.value();
      }
      CachedToken fetched = fetchToken();
      token = fetched;
      return fetched.value();
    }
  }

  /** Drops {@code rejected} unless another thread already replaced it. */
  private void invalidate(String rejected) {
    synchronized (tokenLock) {
      CachedToken cached = token;
      if (cached != null && cached.value().equals(rejected)) {
        token = null;
      }
    }
  }

  private CachedToken fetchToken() {
    Instant requested = clock.instant();
    Answer answer;
    try {
      answer =
          client
              .post()
              .uri(TOKEN_PATH, settings.realm())
              .header(HttpHeaders.AUTHORIZATION, basicCredentials())
              .contentType(MediaType.APPLICATION_FORM_URLENCODED)
              .accept(MediaType.APPLICATION_JSON)
              .body(CLIENT_CREDENTIALS)
              .exchange((request, response) ->
                  new Answer(response.getStatusCode().value(), readLimited(response.getBody())));
    } catch (RestClientException failed) {
      LOG.warn("Keycloak token request failed: {}", failed.getClass().getSimpleName());
      throw new KeycloakAdminUnavailableException("token request failed", failed);
    }
    if (answer.status() != 200) {
      LOG.warn("Keycloak token endpoint answered {}", answer.status());
      throw new KeycloakAdminUnavailableException("token status " + answer.status());
    }
    try {
      JsonNode body = mapper.readTree(answer.body());
      JsonNode accessToken = body.path("access_token");
      JsonNode expiresIn = body.path("expires_in");
      if (!accessToken.isString()
          || accessToken.asString().isBlank()
          || !expiresIn.canConvertToLong()) {
        LOG.warn("Keycloak token response has no usable access_token or expires_in");
        throw new KeycloakAdminUnavailableException("token response incomplete");
      }
      Instant renewAt =
          requested.plusSeconds(expiresIn.asLong()).minusSeconds(TOKEN_EXPIRY_MARGIN_SECONDS);
      return new CachedToken(accessToken.asString(), renewAt);
    } catch (JacksonException malformed) {
      LOG.warn("Keycloak token response is not JSON");
      throw new KeycloakAdminUnavailableException("token response is not JSON", malformed);
    }
  }

  /** {@code Basic base64(urlencode(client-id) ":" urlencode(secret))}, RFC 6749 section 2.3.1. */
  private String basicCredentials() {
    String credentials =
        URLEncoder.encode(settings.clientId(), StandardCharsets.UTF_8)
            + ":"
            + URLEncoder.encode(settings.clientSecret(), StandardCharsets.UTF_8);
    return "Basic "
        + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
  }

  // ==================== HELPERS ====================

  /** The user of a {@code 200}; it must be the requested user. */
  private static KeycloakUser user(String subject, JsonNode body) {
    if (!body.isObject() || !subject.equals(text(body, "id"))) {
      LOG.warn("Keycloak admin API answered for another user");
      throw new KeycloakAdminUnavailableException("user document does not match");
    }
    String email = ConsolePrincipalConverter.email(text(body, "email"));
    boolean verified =
        body.path("emailVerified").isBoolean() && body.path("emailVerified").asBoolean();
    return new KeycloakUser(
        email, verified, fullName(text(body, "firstName"), text(body, "lastName")));
  }

  /** Keycloak's full-name mapper: first and last name joined by a space, either alone. */
  private static String fullName(String first, String last) {
    boolean hasFirst = first != null && !first.isBlank();
    boolean hasLast = last != null && !last.isBlank();
    String joined;
    if (hasFirst && hasLast) {
      joined = first + " " + last;
    } else if (hasFirst) {
      joined = first;
    } else {
      joined = hasLast ? last : null;
    }
    return ConsolePrincipalConverter.displayName(joined);
  }

  private static String text(JsonNode body, String field) {
    JsonNode value = body.get(field);
    return value != null && value.isString() ? value.asString() : null;
  }

  private static byte[] readLimited(InputStream input) throws IOException {
    byte[] body = input.readNBytes(MAX_BODY_BYTES + 1);
    if (body.length > MAX_BODY_BYTES) {
      throw new IOException("Keycloak response exceeds " + MAX_BODY_BYTES + " bytes");
    }
    return body;
  }

  private static CloseableHttpClient httpClient(Duration connectTimeout, Duration responseTimeout) {
    ConnectionConfig connection =
        ConnectionConfig.custom()
            .setConnectTimeout(Timeout.of(connectTimeout))
            .setSocketTimeout(Timeout.of(responseTimeout))
            .build();
    RequestConfig request =
        RequestConfig.custom()
            .setConnectionRequestTimeout(Timeout.of(connectTimeout))
            .setResponseTimeout(Timeout.of(responseTimeout))
            .setRedirectsEnabled(false)
            .build();
    return HttpClients.custom()
        .setConnectionManager(
            PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(connection)
                .setMaxConnTotal(MAX_CONNECTIONS)
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .build())
        .setDefaultRequestConfig(request)
        .disableAutomaticRetries()
        .disableRedirectHandling()
        .disableCookieManagement()
        .disableAuthCaching()
        .evictExpiredConnections()
        .build();
  }

  private static Counter outcome(MeterRegistry registry, String outcome) {
    return Counter.builder(HookRelayMeters.CONSOLE_KEYCLOAK_ADMIN_REQUESTS)
        .description("Keycloak Admin REST API requests of account deletion, by outcome")
        .tag(HookRelayMeters.OUTCOME, outcome)
        .register(registry);
  }

  /** A response's status and body (at most {@value #MAX_BODY_BYTES} bytes). */
  private record Answer(int status, byte[] body) {}

  /** A service-account token and when to renew it; never logged. */
  private record CachedToken(String value, Instant renewAt) {

    @Override
    public String toString() {
      return "CachedToken[renewAt=" + renewAt + "]";
    }
  }
}
