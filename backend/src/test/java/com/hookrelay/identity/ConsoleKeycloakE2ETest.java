package com.hookrelay.identity;

import static com.hookrelay.testsupport.keycloak.KeycloakHttp.JSON;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.base64Url;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.claims;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.form;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.header;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.location;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.queryOf;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.randomBytes;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.strings;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.console.ConsolePrincipal;
import com.hookrelay.auth.console.OidcUserInfoClaimsLookup;
import com.hookrelay.auth.keycloak.KeycloakAdminClaimsLookup;
import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.keycloak.KeycloakUser;
import com.hookrelay.auth.user.AccountDeletionNotConfirmedException;
import com.hookrelay.auth.user.AuthoritativeClaims;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin.TestUser;
import com.hookrelay.testsupport.keycloak.KeycloakBrowser;
import com.hookrelay.testsupport.keycloak.KeycloakHttp;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import com.hookrelay.testsupport.keycloak.Pkce;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Phase A chain end to end with a real Keycloak ({@code docs/AUTH_PLAN.md} step A.9, H and J):
 * real tokens from the Authorization Code flow with PKCE S256, accepted by the backend's console
 * chain and its Keycloak admin client.
 *
 * <ul>
 *   <li><b>Keycloak.</b> {@link KeycloakTestContainer} (the optimized image of {@code
 *       deploy/keycloak/Dockerfile} with the local realm file). {@link #configureRealm} does what
 *       {@code deploy/keycloak/bin/configure-realm.sh} does on the beta host: random per-run
 *       secrets for {@code hookrelay-dashboard} and {@code hookrelay-backend-admin}, and exactly
 *       {@code realm-management/manage-users} and {@code view-users} for the service account.
 *   <li><b>Browser and BFF.</b> {@link KeycloakBrowser} opens the authorization URL on the
 *       browser-side host {@code http://localhost:18180}, posts the credentials to the login form's
 *       {@code action} and captures the redirect to the registered callback without following it;
 *       the test then plays the BFF and exchanges the code with {@code client_secret_basic} and the
 *       verifier at the token endpoint on the backchannel host {@code http://127.0.0.1:18180}.
 *   <li><b>Backend.</b> The application on a random port with the console enabled, the issuer as
 *       the browser saw it ({@code http://localhost:18180/realms/hookrelay}), the JWKS and the
 *       Keycloak Admin REST API on the backchannel host, and every other console setting at its
 *       {@code application.yml} default (a 5-minute JWKS cache, at most two fetches per 30 s, a
 *       1-hour outage tolerance; the test profile only lengthens the offboarding retry interval).
 * </ul>
 *
 * <p>Users are created through the Admin REST API with a random password per run (never committed).
 * Shared state: the class sets both client secrets and the service account's roles once ({@code
 * KeycloakRealmImportE2ETest} sets its own dashboard secret before its tests); the key-rotation
 * test deletes the key it adds; the restart test restarts the shared container and waits, with
 * bounded polling, until it serves the realm again. The contention test records latencies for risk
 * R-A5 of {@code docs/AUTH_PLAN.md} and asserts only outcomes.
 */
@Tag(Tags.E2E)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class ConsoleKeycloakE2ETest extends AbstractHookRelayIntegrationTest {

  private static final String DASHBOARD = "hookrelay-dashboard";
  private static final String BACKEND_ADMIN = "hookrelay-backend-admin";
  private static final String REDIRECT_URI = "http://localhost:3001/auth/callback";
  private static final String SIGNED_OUT = "http://localhost:3001/signed-out";
  private static final String REALM_PATH = "/realms/" + KeycloakTestContainer.REALM;
  private static final String OIDC_PATH = REALM_PATH + "/protocol/openid-connect";
  private static final String AUTH_PATH = OIDC_PATH + "/auth";
  private static final String TOKEN_PATH = OIDC_PATH + "/token";
  private static final String LOGOUT_PATH = OIDC_PATH + "/logout";
  private static final String CERTS_PATH = OIDC_PATH + "/certs";
  private static final String ISSUER = KeycloakTestContainer.FRONTEND + REALM_PATH;
  private static final String ME = "/v1/console/me";
  private static final String UNAUTHENTICATED =
      "urn:hookrelay:problem:console-authentication-required";
  private static final Duration RESTART_TIMEOUT = Duration.ofMinutes(3);
  private static final int CONTENTION_RACERS = 16;
  private static final int CONTENTION_REQUESTS = 20;
  private static final String DASHBOARD_SECRET = KeycloakHttp.randomSecret();
  private static final String BACKEND_ADMIN_SECRET = KeycloakHttp.randomSecret();

  private static KeycloakTestContainer keycloak;
  private static KeycloakAdmin admin;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.enabled", () -> "true");
    registry.add("hookrelay.console.oidc.issuer", () -> ISSUER);
    registry.add(
        "hookrelay.console.oidc.jwks-uri", () -> KeycloakTestContainer.BACKCHANNEL + CERTS_PATH);
    registry.add(
        "hookrelay.console.keycloak-admin.base-url", () -> KeycloakTestContainer.BACKCHANNEL);
    registry.add("hookrelay.console.keycloak-admin.client-secret", () -> BACKEND_ADMIN_SECRET);
    // The rotation case asserts that a new key's token validates on its first request, so the
    // real Keycloak JWKS fetch it starts must finish within jwks-unknown-kid-wait. That is a
    // property of Keycloak's latency on the CI runner, not of the console, so the wait is the
    // binding's maximum (1 s) here instead of the 100 ms default, which keeps the first-request
    // assertion (a retry would hide a rotation that never validates at once). The bounded wait
    // itself is proven by ConsoleJwksSlowEndpointHttpIntegrationTest at the default.
    registry.add("hookrelay.console.oidc.jwks-unknown-kid-wait", () -> "1s");
  }

  @BeforeAll
  static void configureRealm() throws Exception {
    keycloak = KeycloakTestContainer.instance();
    admin = new KeycloakAdmin(keycloak);
    admin.setClientSecret(DASHBOARD, DASHBOARD_SECRET);
    admin.setClientSecret(BACKEND_ADMIN, BACKEND_ADMIN_SECRET);
    admin.grantServiceAccountRoles(BACKEND_ADMIN, "realm-management", "manage-users", "view-users");
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private KeycloakAdminClient keycloakAdminClient;
  @Autowired private ConsoleProperties properties;
  @Autowired private ObjectMapper mapper;
  private ConsoleHttp console;

  @BeforeEach
  void open() {
    console = new ConsoleHttp(port);
  }

  @AfterEach
  void close() {
    console.close();
  }

  // ==================== SIGN-IN AND PROVISIONING ====================

  @Test
  void givenRealKeycloakLogin_whenGetMe_then200AndUserProvisioned() throws Exception {
    // Given: a verified user signed in through the code flow with PKCE
    TestUser user = admin.createVerifiedUser();
    Session session = signIn(user);

    // When
    HttpResponse<String> me = console.get(ME, session.accessToken());
    HttpResponse<String> cookiesOnly =
        console.send("GET", ME, null, null, Map.of("Cookie", session.browser().cookieHeader()));

    // Then: the stored profile is the token's, and the row is keyed by Keycloak's subject
    assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
    assertThat(me.headers().firstValue("Cache-Control")).hasValue("no-store");
    JsonNode body = JSON.readTree(me.body());
    assertThat(body.path("email").asString()).isEqualTo(user.email());
    assertThat(body.path("emailVerified").asBoolean()).isTrue();
    assertThat(body.path("displayName").asString()).isEqualTo("End ToEnd");
    assertThat(body.path("memberships").isArray()).isTrue();
    assertThat(body.path("memberships").size()).isZero();
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT id, identity_provider, email_normalized, email_verified, display_name, status"
                + " FROM users WHERE subject = ?",
            user.id());
    assertThat(row)
        .containsEntry("id", UUID.fromString(body.path("id").asString()))
        .containsEntry("identity_provider", "keycloak")
        .containsEntry("email_normalized", user.email())
        .containsEntry("email_verified", true)
        .containsEntry("display_name", "End ToEnd")
        .containsEntry("status", "ACTIVE");
    // and the browser's Keycloak cookies are no console credential (AUTH_PLAN 5.5: no cookie)
    assertThat(session.browser().cookieHeader()).isNotBlank();
    assertThat(cookiesOnly.statusCode()).isEqualTo(401);
    assertThat(JSON.readTree(cookiesOnly.body()).path("type").asString())
        .isEqualTo(UNAUTHENTICATED);
  }

  // ==================== PKCE ====================

  @Test
  void givenCodeExchangedWithoutVerifier_whenExchanged_thenRejected() throws Exception {
    // Given: a code issued for an S256 challenge
    String code = code(new KeycloakBrowser(), admin.createVerifiedUser(), Pkce.create());

    // When: the BFF's client authentication, but no code_verifier
    HttpResponse<String> response = exchange(code, null);

    // Then
    assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
    JsonNode error = JSON.readTree(response.body());
    assertThat(error.path("error").asString()).isEqualTo("invalid_grant");
    assertThat(error.path("error_description").asString())
        .contains("PKCE code verifier not specified");
    assertThat(response.body()).doesNotContain("access_token");
  }

  @Test
  void givenCodeExchangedWithWrongVerifier_whenExchanged_thenRejected() throws Exception {
    // Given: a code issued for one verifier's challenge, and another verifier
    Pkce pkce = Pkce.create();
    String code = code(new KeycloakBrowser(), admin.createVerifiedUser(), pkce);
    String wrong = Pkce.create().verifier();

    // When
    HttpResponse<String> response = exchange(code, wrong);
    HttpResponse<String> retried = exchange(code, pkce.verifier());

    // Then: refused, and the code is spent: the right verifier cannot redeem it afterwards
    assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
    JsonNode error = JSON.readTree(response.body());
    assertThat(error.path("error").asString()).isEqualTo("invalid_grant");
    assertThat(error.path("error_description").asString()).contains("PKCE");
    assertThat(response.body()).doesNotContain("access_token");
    assertThat(retried.statusCode()).as(retried.body()).isEqualTo(400);
    assertThat(retried.body()).doesNotContain("access_token");
  }

  // ==================== REFRESH-TOKEN ROTATION ====================

  @Test
  void givenRefreshTokenUsedTwice_whenRefreshed_thenSecondUseRejected() throws Exception {
    // Given
    Session session = signIn(admin.createVerifiedUser());

    // When: the realm's revokeRefreshToken with refreshTokenMaxReuse 0
    HttpResponse<String> first = refresh(session.refreshToken());
    HttpResponse<String> second = refresh(session.refreshToken());

    // Then: the first use rotates the refresh token, the second is refused
    assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
    JsonNode rotated = JSON.readTree(first.body());
    assertThat(rotated.path("refresh_token").asString())
        .isNotBlank()
        .isNotEqualTo(session.refreshToken());
    assertThat(console.get(ME, rotated.path("access_token").asString()).statusCode())
        .isEqualTo(200);
    assertThat(second.statusCode()).as(second.body()).isEqualTo(400);
    assertThat(JSON.readTree(second.body()).path("error").asString()).isEqualTo("invalid_grant");
    assertThat(second.body()).doesNotContain("access_token");
  }

  // ==================== TOKEN CLAIMS ====================

  @Test
  void givenTokenExchangedAtInternalUrl_whenInspected_thenIssuerIsPublicUrl() throws Exception {
    // Given: the code exchanged on the backchannel host string 127.0.0.1
    Session session = signIn(admin.createVerifiedUser());

    // When
    JsonNode access = claims(session.accessToken());
    JsonNode id = claims(session.idToken());
    HttpResponse<String> me = console.get(ME, session.accessToken());

    // Then: the issuer is the browser-side URL (KC_HOSTNAME_BACKCHANNEL_DYNAMIC), the audience
    // mapper added hookrelay-api, and the backend configured with that issuer accepts the token
    assertThat(access.path("iss").asString()).isEqualTo(ISSUER);
    assertThat(id.path("iss").asString()).isEqualTo(ISSUER);
    assertThat(strings(access.path("aud"))).contains("hookrelay-api");
    assertThat(access.path("azp").asString()).isEqualTo(DASHBOARD);
    assertThat(header(session.accessToken()).path("alg").asString()).isEqualTo("RS256");
    assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
  }

  @Test
  void givenRealAccessToken_whenInspected_thenSubEqualsAdminApiUserIdAndTypIsBearer()
      throws Exception {
    // Given
    TestUser user = admin.createVerifiedUser();
    Session session = signIn(user);
    JsonNode access = claims(session.accessToken());

    // When: the backend's own Keycloak admin client asks for the token's subject
    Optional<KeycloakUser> live = keycloakAdminClient.getUser(access.path("sub").asString());

    // Then: sub is the ID of the user's Admin REST API resource (A.7's VERIFY AT IMPLEMENTATION)
    assertThat(access.path("sub").asString()).isEqualTo(user.id());
    assertThat(access.path("typ").asString()).isEqualTo("Bearer");
    assertThat(admin.json("GET", KeycloakAdmin.REALM + "/users/" + user.id()).path("id").asString())
        .isEqualTo(user.id());
    assertThat(live)
        .hasValueSatisfying(found -> {
          assertThat(found.email()).isEqualTo(user.email());
          assertThat(found.emailVerified()).isTrue();
          assertThat(found.displayName()).isEqualTo("End ToEnd");
        });
    // and only the access token is a console credential: Keycloak's ID and refresh tokens carry
    // other typ values and are refused (the ID token by its audience, the refresh token by its
    // signature); ConsoleJwtValidatorsTest isolates the typ check itself
    assertThat(console.get(ME, session.accessToken()).statusCode()).isEqualTo(200);
    assertThat(claims(session.idToken()).path("typ").asString()).isEqualTo("ID");
    assertThat(claims(session.refreshToken()).path("typ").asString()).isEqualTo("Refresh");
    assertThat(console.get(ME, session.idToken()).statusCode()).isEqualTo(401);
    assertThat(console.get(ME, session.refreshToken()).statusCode()).isEqualTo(401);
  }

  @Test
  void givenEmailChangedAfterTokenIssued_whenLiveClaimsLookedUp_thenBothLookupsReturnNewAddress()
      throws Exception {
    // Given: a token issued for the old address, then the address changed in Keycloak
    TestUser user = admin.createVerifiedUser();
    Session session = signIn(user);
    String changed = "changed-" + user.email();
    HttpResponse<String> updated =
        admin.send(
            "PUT",
            KeycloakAdmin.REALM + "/users/" + user.id(),
            Map.of("email", changed, "emailVerified", true));
    assertThat(updated.statusCode()).as(updated.body()).isEqualTo(204);
    JsonNode access = claims(session.accessToken());
    ConsolePrincipal principal =
        new ConsolePrincipal(
            user.id(),
            Instant.ofEpochSecond(access.path("iat").asLong()),
            access.path("email").asString(),
            true,
            access.path("name").asString());

    // When: the two live lookups that settle a same-second claim conflict (A.2 H.3, A.7): the
    // OIDC userinfo endpoint with the request's own token (the local stack, which has no admin
    // client) and the Admin REST API (production, CFG-16)
    Optional<AuthoritativeClaims> userinfo =
        new OidcUserInfoClaimsLookup(properties, mapper).lookup(principal, session.accessToken());
    Optional<AuthoritativeClaims> adminApi =
        new KeycloakAdminClaimsLookup(keycloakAdminClient).lookup(principal, session.accessToken());

    // Then: the token still carries the old address; both lookups answer from Keycloak's current
    // state (the userinfo endpoint on the backchannel host accepts the public issuer's token)
    assertThat(access.path("email").asString()).isEqualTo(user.email());
    assertThat(userinfo).contains(new AuthoritativeClaims(changed, true, "End ToEnd"));
    assertThat(adminApi).contains(new AuthoritativeClaims(changed, true, "End ToEnd"));
  }

  // ==================== LOGOUT ====================

  @Test
  void givenRpInitiatedLogout_whenPostLogoutRedirectIsSignedOut_thenKeycloakRedirectsWithoutError()
      throws Exception {
    // Given: a signed-in session; an end-session request with another post-logout URI first
    Session session = signIn(admin.createVerifiedUser());
    String state = base64Url(randomBytes(12));
    HttpResponse<String> foreign =
        session.browser().get(logoutUrl(session.idToken(), "https://attacker.example/x", state));

    // When: the BFF's sign-out redirect with id_token_hint and the registered URI
    HttpResponse<String> response =
        session.browser().get(logoutUrl(session.idToken(), SIGNED_OUT, state));

    // Then: Keycloak refuses the unregistered URI without redirecting, then ends the session and
    // redirects to exactly the registered URI with the state and no error
    assertThat(foreign.statusCode()).as(foreign.body()).isEqualTo(400);
    assertThat(foreign.headers().firstValue("Location")).isEmpty();
    assertThat(response.statusCode()).as(response.body()).isEqualTo(302);
    assertThat(location(response)).startsWith(SIGNED_OUT + "?");
    assertThat(queryOf(location(response)))
        .containsEntry("state", state)
        .doesNotContainKey("error");
    HttpResponse<String> refreshed = refresh(session.refreshToken());
    assertThat(refreshed.statusCode()).as(refreshed.body()).isEqualTo(400);
    assertThat(JSON.readTree(refreshed.body()).path("error").asString()).isEqualTo("invalid_grant");
  }

  // ==================== OFFBOARDING ====================

  @Test
  void givenUserDeletedThroughConsole_whenOldTokenUsed_then401(CapturedOutput output)
      throws Exception {
    // Given: a provisioned user with a valid access token
    TestUser user = admin.createVerifiedUser();
    Session session = signIn(user);
    assertThat(console.get(ME, session.accessToken()).statusCode()).isEqualTo(200);

    // When: step A.7's account deletion through the real Keycloak Admin REST API
    HttpResponse<String> deleted =
        console.send(
            "DELETE",
            ME,
            session.accessToken(),
            null,
            Map.of(
                AccountDeletionNotConfirmedException.HEADER,
                AccountDeletionNotConfirmedException.VALUE));
    HttpResponse<String> after = console.get(ME, session.accessToken());

    // Then: 204 (Keycloak deleted the user in the request), the unexpired token is refused, the
    // row is anonymised, Keycloak no longer has the user and the next sign-in fails
    assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
    assertThat(after.statusCode()).as(after.body()).isEqualTo(401);
    assertThat(JSON.readTree(after.body()).path("type").asString()).isEqualTo(UNAUTHENTICATED);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, email, display_name FROM users WHERE subject = ?", user.id()))
        .containsEntry("status", "DELETED")
        .containsEntry("email", null)
        .containsEntry("display_name", null);
    assertThat(admin.send("GET", KeycloakAdmin.REALM + "/users/" + user.id(), null).statusCode())
        .isEqualTo(404);
    assertThat(keycloakAdminClient.getUser(user.id())).isEmpty();
    HttpResponse<String> signInAgain =
        new KeycloakBrowser()
            .signIn(authorizationUrl(Pkce.create()), user.email(), user.password());
    assertThat(signInAgain.statusCode()).as(signInAgain.body()).isEqualTo(200);
    assertThat(signInAgain.headers().firstValue("Location")).isEmpty();
    assertThat(KeycloakBrowser.isLoginForm(signInAgain.body())).isTrue();
    // and the backend logged none of the tokens, client secrets or the password on the way
    assertThat(output.getAll())
        .doesNotContain(
            session.accessToken(),
            session.refreshToken(),
            session.idToken(),
            BACKEND_ADMIN_SECRET,
            DASHBOARD_SECRET,
            user.password());
  }

  // ==================== BRUTE-FORCE PROTECTION ====================

  @Test
  void givenTenWrongPasswords_whenRightPasswordSubmitted_thenRefusedWhileLockedOut()
      throws Exception {
    // Given: ten wrong passwords for one account (the realm's failureFactor, temporary lockout)
    TestUser user = admin.createVerifiedUser();
    for (int attempt = 0; attempt < 10; attempt++) {
      HttpResponse<String> refused =
          new KeycloakBrowser()
              .signIn(authorizationUrl(Pkce.create()), user.email(), "Wrong-password-" + attempt);
      assertThat(refused.statusCode()).as("wrong password %d", attempt).isEqualTo(200);
    }

    // When: the right password from a fresh browser
    HttpResponse<String> right =
        new KeycloakBrowser()
            .signIn(authorizationUrl(Pkce.create()), user.email(), user.password());

    // Then: refused like a wrong password (no code; the page does not reveal the lockout), and
    // Keycloak's brute-force detection holds the account temporarily disabled
    assertThat(right.statusCode()).as(right.body()).isEqualTo(200);
    assertThat(right.headers().firstValue("Location")).isEmpty();
    assertThat(KeycloakBrowser.isLoginForm(right.body())).isTrue();
    JsonNode detection =
        admin.json("GET", KeycloakAdmin.REALM + "/attack-detection/brute-force/users/" + user.id());
    assertThat(detection.path("disabled").asBoolean()).as(detection.toString()).isTrue();
    assertThat(detection.path("numFailures").asInt()).as(detection.toString()).isPositive();
  }

  // ==================== SIGNING KEYS ====================

  @Test
  void givenRealmKeyRotated_whenOldAndNewTokensUsed_thenBothAccepted() throws Exception {
    // Given: a token of the current key, accepted (so the backend has cached the key set)
    Session before = signIn(admin.createVerifiedUser());
    assertThat(console.get(ME, before.accessToken()).statusCode()).isEqualTo(200);
    String oldKid = header(before.accessToken()).path("kid").asString();
    String component = addActiveRsaKey();
    try {
      Session after = signIn(admin.createVerifiedUser());
      String newKid = header(after.accessToken()).path("kid").asString();

      // When: the new key's token first (an unknown kid for the cached set), then the old one
      HttpResponse<String> withNew = console.get(ME, after.accessToken());
      HttpResponse<String> withOld = console.get(ME, before.accessToken());

      // Then: new tokens are signed with the new key and validate on their first request, after
      // the one JWKS refresh an unknown kid allows; the old key is still published, so old tokens
      // stay valid until they expire
      assertThat(newKid).isNotBlank().isNotEqualTo(oldKid);
      assertThat(jwksKids()).contains(oldKid, newKid);
      assertThat(withNew.statusCode()).as(withNew.body()).isEqualTo(200);
      assertThat(withOld.statusCode()).as(withOld.body()).isEqualTo(200);
    } finally {
      assertThat(
              admin
                  .send("DELETE", KeycloakAdmin.REALM + "/components/" + component, null)
                  .statusCode())
          .isEqualTo(204);
    }
  }

  @Test
  void givenKeycloakRestarted_whenOldTokenUsed_then200() throws Exception {
    // Given: a token accepted before Keycloak restarts on the same database
    Session session = signIn(admin.createVerifiedUser());
    assertThat(console.get(ME, session.accessToken()).statusCode()).isEqualTo(200);
    String kid = header(session.accessToken()).path("kid").asString();
    Set<String> kidsBefore = jwksKids();
    String startedBefore = startedAt();

    // When
    restartKeycloak();
    HttpResponse<String> old = console.get(ME, session.accessToken());

    // Then: the container really restarted; the realm's keys live in its database, so the
    // restarted Keycloak publishes the same key set, and the old token and a token issued after
    // the restart are both accepted
    assertThat(startedAt()).isNotEqualTo(startedBefore);
    assertThat(jwksKids()).isEqualTo(kidsBefore).contains(kid);
    assertThat(old.statusCode()).as(old.body()).isEqualTo(200);
    Session later = signIn(admin.createVerifiedUser());
    assertThat(header(later.accessToken()).path("kid").asString()).isEqualTo(kid);
    assertThat(console.get(ME, later.accessToken()).statusCode()).isEqualTo(200);
    // and the user session is persisted as well: the refresh token issued before the restart is
    // redeemed, so a restart signs nobody out
    HttpResponse<String> refreshed = refresh(session.refreshToken());
    assertThat(refreshed.statusCode()).as(refreshed.body()).isEqualTo(200);
  }

  // ==================== CONTENTION (RISK R-A5) ====================

  @Test
  void givenOneUsersConcurrentReadsAndAuditedRenames_whenRaced_thenEveryRequestSucceeds()
      throws Exception {
    // Given: one user's real token and an organization it created through the console; every
    // console request charges the user's one request-window row (console_request_limits), and
    // every rename locks the organization row and inserts an organization_audit_events row
    Session session = signIn(admin.createVerifiedUser());
    HttpResponse<String> created =
        console.send(
            "POST", "/v1/console/organizations", session.accessToken(), "{\"name\": \"Soak\"}");
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    String organization = JSON.readTree(created.body()).path("id").asString();
    AtomicInteger racers = new AtomicInteger();

    // When: 16 racers released together, half reading GET /v1/console/me, half renaming the
    // organization, 20 sequential requests each (320 requests, below the window's 600)
    List<List<Timed>> results =
        Races.race(
            CONTENTION_RACERS,
            () -> {
              int racer = racers.getAndIncrement();
              List<Timed> timed = new ArrayList<>();
              for (int request = 0; request < CONTENTION_REQUESTS; request++) {
                long start = System.nanoTime();
                HttpResponse<String> response =
                    racer % 2 == 0
                        ? console.get(ME, session.accessToken())
                        : console.send(
                            "PATCH",
                            "/v1/console/organizations/" + organization,
                            session.accessToken(),
                            "{\"name\": \"Soak " + racer + "-" + request + "\"}");
                timed.add(
                    new Timed(
                        racer % 2 == 0 ? "read" : "rename",
                        response.statusCode(),
                        System.nanoTime() - start));
              }
              return timed;
            });

    // Then: every request answered 200 (no lock timeout, no 503, no 429), every rename wrote its
    // audit row; the latencies are recorded for docs/verification/phase-a-identity.md
    List<Timed> all = results.stream().flatMap(List::stream).toList();
    assertThat(all).hasSize(CONTENTION_RACERS * CONTENTION_REQUESTS);
    assertThat(all).extracting(Timed::status).containsOnly(200);
    long renames = all.stream().filter(timed -> timed.operation().equals("rename")).count();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_audit_events WHERE organization_id = ?",
                Long.class,
                UUID.fromString(organization)))
        .isEqualTo(1 + renames);
    for (String operation : List.of("read", "rename")) {
      List<Long> millis =
          all.stream()
              .filter(timed -> timed.operation().equals(operation))
              .map(timed -> Duration.ofNanos(timed.nanos()).toMillis())
              .sorted()
              .toList();
      System.out.printf(
          "R-A5 contention, one user, %d racers: %s n=%d p50=%d ms p95=%d ms max=%d ms%n",
          CONTENTION_RACERS,
          operation,
          millis.size(),
          millis.get(millis.size() / 2),
          millis.get((int) Math.ceil(millis.size() * 0.95) - 1),
          millis.getLast());
    }
  }

  // ==================== HELPERS ====================

  /**
   * One signed-in browser and the tokens the BFF holds for it.
   *
   * @param browser the browser that signed in (it holds Keycloak's session cookies)
   * @param accessToken the access token
   * @param refreshToken the refresh token
   * @param idToken the ID token
   */
  private record Session(
      KeycloakBrowser browser, String accessToken, String refreshToken, String idToken) {}

  /** Signs {@code user} in and exchanges the code as the BFF does. */
  private static Session signIn(TestUser user) throws IOException, InterruptedException {
    KeycloakBrowser browser = new KeycloakBrowser();
    Pkce pkce = Pkce.create();
    HttpResponse<String> response = exchange(code(browser, user, pkce), pkce.verifier());
    assertThat(response.statusCode()).as("code exchange: %s", response.body()).isEqualTo(200);
    JsonNode tokens = JSON.readTree(response.body());
    return new Session(
        browser,
        tokens.path("access_token").asString(),
        tokens.path("refresh_token").asString(),
        tokens.path("id_token").asString());
  }

  /** The authorization URL on the browser-side host: code flow, S256, state and nonce. */
  private static String authorizationUrl(Pkce pkce) {
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", DASHBOARD);
    query.put("redirect_uri", REDIRECT_URI);
    query.put("response_type", "code");
    query.put("scope", "openid email profile");
    query.put("state", base64Url(randomBytes(12)));
    query.put("nonce", base64Url(randomBytes(12)));
    return keycloak.frontendUrl(AUTH_PATH) + "?" + form(pkce.apply(query));
  }

  /** Signs in with {@code browser}; returns the code of the captured callback redirect. */
  private static String code(KeycloakBrowser browser, TestUser user, Pkce pkce)
      throws IOException, InterruptedException {
    HttpResponse<String> submitted =
        browser.signIn(authorizationUrl(pkce), user.email(), user.password());
    assertThat(submitted.statusCode()).as("login: %s", submitted.body()).isEqualTo(302);
    assertThat(location(submitted)).startsWith(REDIRECT_URI + "?");
    Map<String, String> callback = queryOf(location(submitted));
    assertThat(callback).containsKey("code").doesNotContainKey("error");
    return callback.get("code");
  }

  /** The code exchange on the backchannel host with client_secret_basic; no verifier if null. */
  private static HttpResponse<String> exchange(String code, String verifier)
      throws IOException, InterruptedException {
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("grant_type", "authorization_code");
    fields.put("code", code);
    fields.put("redirect_uri", REDIRECT_URI);
    if (verifier != null) {
      fields.put("code_verifier", verifier);
    }
    return KeycloakHttp.post(
        keycloak.backchannelUrl(TOKEN_PATH),
        fields,
        Map.of("Authorization", KeycloakHttp.basic(DASHBOARD, DASHBOARD_SECRET)));
  }

  /** A refresh-token grant on the backchannel host with client_secret_basic. */
  private static HttpResponse<String> refresh(String refreshToken)
      throws IOException, InterruptedException {
    return KeycloakHttp.post(
        keycloak.backchannelUrl(TOKEN_PATH),
        Map.of("grant_type", "refresh_token", "refresh_token", refreshToken),
        Map.of("Authorization", KeycloakHttp.basic(DASHBOARD, DASHBOARD_SECRET)));
  }

  /** The end-session URL on the browser-side host (OpenID Connect RP-Initiated Logout). */
  private static String logoutUrl(String idToken, String postLogoutRedirectUri, String state) {
    Map<String, String> query = new LinkedHashMap<>();
    query.put("id_token_hint", idToken);
    query.put("post_logout_redirect_uri", postLogoutRedirectUri);
    query.put("state", state);
    return keycloak.frontendUrl(LOGOUT_PATH) + "?" + form(query);
  }

  /** The kid values of the realm's published key set (the backend's JWKS URI). */
  private static Set<String> jwksKids() throws IOException, InterruptedException {
    HttpResponse<String> response = KeycloakHttp.get(keycloak.backchannelUrl(CERTS_PATH), Map.of());
    assertThat(response.statusCode()).as("JWKS: %s", response.body()).isEqualTo(200);
    Set<String> kids = new TreeSet<>();
    JSON.readTree(response.body())
        .path("keys")
        .forEach(key -> kids.add(key.path("kid").asString()));
    return kids;
  }

  /**
   * Adds a generated RS256 key to the realm through the Admin REST API, active and with a higher
   * priority than the import's key (100), so Keycloak signs new tokens with it; returns the
   * component ID.
   */
  private static String addActiveRsaKey() throws IOException, InterruptedException {
    String realmId = admin.json("GET", KeycloakAdmin.REALM).path("id").asString();
    Map<String, Object> component = new LinkedHashMap<>();
    component.put("name", "rsa-rotated-" + base64Url(randomBytes(4)).toLowerCase());
    component.put("providerId", "rsa-generated");
    component.put("providerType", "org.keycloak.keys.KeyProvider");
    component.put("parentId", realmId);
    component.put(
        "config",
        Map.of(
            "priority", List.of("200"),
            "enabled", List.of("true"),
            "active", List.of("true"),
            "algorithm", List.of("RS256"),
            "keySize", List.of("2048")));
    HttpResponse<String> created =
        admin.send("POST", KeycloakAdmin.REALM + "/components", component);
    assertThat(created.statusCode()).as("add RS256 key: %s", created.body()).isEqualTo(201);
    String path = location(created);
    return path.substring(path.lastIndexOf('/') + 1);
  }

  /** One raced console request: which operation, its status, its duration. */
  private record Timed(String operation, int status, long nanos) {}

  /** When the shared Keycloak container's process last started, as Docker reports it. */
  private static String startedAt() {
    return DockerClientFactory.instance()
        .client()
        .inspectContainerCmd(keycloak.container().getContainerId())
        .exec()
        .getState()
        .getStartedAt();
  }

  /**
   * Restarts the shared Keycloak container (same container, same database, same fixed host port)
   * and waits until it serves the realm's discovery document again.
   */
  private static void restartKeycloak() {
    DockerClientFactory.instance()
        .client()
        .restartContainerCmd(keycloak.container().getContainerId())
        .exec();
    String discovery = keycloak.backchannelUrl(REALM_PATH + "/.well-known/openid-configuration");
    Poll.until(
        RESTART_TIMEOUT,
        Duration.ofSeconds(1),
        "restarted Keycloak serves realm hookrelay",
        () -> {
          try {
            return KeycloakHttp.get(discovery, Map.of()).statusCode() == 200;
          } catch (IOException notYet) {
            return false;
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while Keycloak restarts", interrupted);
          }
        });
  }
}
