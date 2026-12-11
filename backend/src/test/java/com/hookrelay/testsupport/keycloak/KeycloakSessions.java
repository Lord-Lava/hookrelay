package com.hookrelay.testsupport.keycloak;

import static com.hookrelay.testsupport.keycloak.KeycloakHttp.base64Url;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.form;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.location;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.queryOf;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.randomBytes;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.keycloak.KeycloakAdmin.TestUser;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.testcontainers.DockerClientFactory;

/**
 * Sign-ins against the shared Keycloak as the dashboard's BFF performs them, for tests outside
 * {@code ConsoleKeycloakE2ETest} (remediation step R9.1): the Authorization Code flow with PKCE
 * S256 in a {@link KeycloakBrowser} on the browser-side host, the code exchanged with {@code
 * client_secret_basic} on the backchannel host, and refresh-token grants.
 *
 * <p>No assertion message or {@code toString} carries a token, a code, a password or a client
 * secret: failures report status codes only.
 */
public final class KeycloakSessions {

  public static final String DASHBOARD = "hookrelay-dashboard";
  public static final String BACKEND_ADMIN = "hookrelay-backend-admin";
  public static final String REDIRECT_URI = "http://localhost:3001/auth/callback";
  public static final String REALM_PATH = "/realms/" + KeycloakTestContainer.REALM;
  public static final String OIDC_PATH = REALM_PATH + "/protocol/openid-connect";
  public static final String CERTS_PATH = OIDC_PATH + "/certs";
  public static final String ISSUER = KeycloakTestContainer.FRONTEND + REALM_PATH;

  private static final String AUTH_PATH = OIDC_PATH + "/auth";
  private static final String TOKEN_PATH = OIDC_PATH + "/token";

  private final KeycloakTestContainer keycloak;
  private final String dashboardSecret;

  public KeycloakSessions(KeycloakTestContainer keycloak, String dashboardSecret) {
    this.keycloak = keycloak;
    this.dashboardSecret = dashboardSecret;
  }

  /**
   * The tokens the BFF holds for one signed-in browser. {@link #toString()} prints no token.
   *
   * @param accessToken the access token
   * @param refreshToken the refresh token
   */
  public record Tokens(String accessToken, String refreshToken) {
    @Override
    public String toString() {
      return "Tokens[redacted]";
    }
  }

  /**
   * Gives the realm the configuration {@code deploy/keycloak/bin/configure-realm.sh} gives the beta
   * host: the two client secrets and exactly {@code manage-users} and {@code view-users} for the
   * backend's service account.
   */
  public static void configureRealm(
      KeycloakAdmin admin, String dashboardSecret, String backendAdminSecret)
      throws IOException, InterruptedException {
    admin.setClientSecret(DASHBOARD, dashboardSecret);
    admin.setClientSecret(BACKEND_ADMIN, backendAdminSecret);
    admin.grantServiceAccountRoles(BACKEND_ADMIN, "realm-management", "manage-users", "view-users");
  }

  /** Signs {@code user} in and exchanges the code; fails unless Keycloak issues the tokens. */
  public Tokens signIn(TestUser user) throws IOException, InterruptedException {
    Optional<Tokens> tokens = trySignIn(user);
    assertThat(tokens.isPresent()).as("sign-in and code exchange succeeded").isTrue();
    return tokens.orElseThrow();
  }

  /**
   * Signs {@code user} in; empty when Keycloak shows no login form, does not redirect to the
   * callback with a code, or does not exchange the code. Connection failures propagate.
   */
  public Optional<Tokens> trySignIn(TestUser user) throws IOException, InterruptedException {
    KeycloakBrowser browser = new KeycloakBrowser();
    Pkce pkce = Pkce.create();
    HttpResponse<String> page = browser.get(authorizationUrl(pkce));
    if (page.statusCode() != 200 || !KeycloakBrowser.isLoginForm(page.body())) {
      return Optional.empty();
    }
    HttpResponse<String> submitted =
        browser.signIn(authorizationUrl(pkce), user.email(), user.password());
    if (submitted.statusCode() != 302 || !location(submitted).startsWith(REDIRECT_URI + "?")) {
      return Optional.empty();
    }
    Map<String, String> callback = queryOf(location(submitted));
    if (!callback.containsKey("code")) {
      return Optional.empty();
    }
    HttpResponse<String> exchanged = exchange(callback.get("code"), pkce.verifier());
    if (exchanged.statusCode() != 200) {
      return Optional.empty();
    }
    var body = KeycloakHttp.JSON.readTree(exchanged.body());
    return Optional.of(
        new Tokens(body.path("access_token").asString(), body.path("refresh_token").asString()));
  }

  /** A refresh-token grant on the backchannel host; the caller reads the status only. */
  public HttpResponse<String> refresh(String refreshToken)
      throws IOException, InterruptedException {
    return KeycloakHttp.post(
        keycloak.backchannelUrl(TOKEN_PATH),
        Map.of("grant_type", "refresh_token", "refresh_token", refreshToken),
        Map.of("Authorization", KeycloakHttp.basic(DASHBOARD, dashboardSecret)));
  }

  /**
   * {@code token} with its header replaced by one naming a key ID the realm never published: the
   * console must look the key up, and with no such key it must refuse the token.
   */
  public static String withUnknownKid(String token) {
    String header =
        "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"r91-unknown-"
            + base64Url(randomBytes(8))
            + "\"}";
    int dot = token.indexOf('.');
    return base64Url(header.getBytes(StandardCharsets.UTF_8)) + token.substring(dot);
  }

  /** Whether the realm's discovery document is served on the backchannel host right now. */
  public boolean realmServed() {
    try {
      return KeycloakHttp.get(
                  keycloak.backchannelUrl(REALM_PATH + "/.well-known/openid-configuration"),
                  Map.of())
              .statusCode()
          == 200;
    } catch (IOException notServed) {
      return false;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted probing Keycloak", interrupted);
    }
  }

  /** Stops the shared Keycloak container ({@code docker stop}); its database and port stay. */
  public void stopContainer() {
    DockerClientFactory.instance()
        .client()
        .stopContainerCmd(keycloak.container().getContainerId())
        .withTimeout(30)
        .exec();
  }

  /**
   * Starts the stopped shared Keycloak container again ({@code docker start}). Docker releases the
   * fixed host port {@value KeycloakTestContainer#HOST_PORT} while the container is stopped, so
   * another process can take it meanwhile; this checks the port first and fails with a message
   * naming the clash rather than an opaque Docker error, and names it again if the start fails.
   */
  public void startContainer() {
    try {
      KeycloakTestContainer.requireFreePort(KeycloakTestContainer.HOST_PORT);
    } catch (IllegalStateException clash) {
      throw new IllegalStateException(
          "Keycloak was stopped and cannot start again: " + clash.getMessage(), clash);
    }
    try {
      DockerClientFactory.instance()
          .client()
          .startContainerCmd(keycloak.container().getContainerId())
          .exec();
    } catch (RuntimeException failure) {
      throw new IllegalStateException(
          "docker start of the stopped Keycloak failed; check whether host port "
              + KeycloakTestContainer.HOST_PORT
              + " was taken while it was stopped",
          failure);
    }
  }

  /** Whether Docker reports the shared Keycloak container running. */
  public boolean containerRunning() {
    Boolean running =
        DockerClientFactory.instance()
            .client()
            .inspectContainerCmd(keycloak.container().getContainerId())
            .exec()
            .getState()
            .getRunning();
    return Boolean.TRUE.equals(running);
  }

  /** The longest a restarted Keycloak may take to serve its realm again. */
  public static Duration startTimeout() {
    return Duration.ofMinutes(3);
  }

  private String authorizationUrl(Pkce pkce) {
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", DASHBOARD);
    query.put("redirect_uri", REDIRECT_URI);
    query.put("response_type", "code");
    query.put("scope", "openid email profile");
    query.put("state", base64Url(randomBytes(12)));
    query.put("nonce", base64Url(randomBytes(12)));
    return keycloak.frontendUrl(AUTH_PATH) + "?" + form(pkce.apply(query));
  }

  private HttpResponse<String> exchange(String code, String verifier)
      throws IOException, InterruptedException {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("grant_type", "authorization_code");
    fields.put("code", code);
    fields.put("redirect_uri", REDIRECT_URI);
    fields.put("code_verifier", verifier);
    return KeycloakHttp.post(
        keycloak.backchannelUrl(TOKEN_PATH),
        fields,
        Map.of("Authorization", KeycloakHttp.basic(DASHBOARD, dashboardSecret)));
  }
}
