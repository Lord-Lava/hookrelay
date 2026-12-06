package com.hookrelay.identity;

import static com.hookrelay.testsupport.keycloak.KeycloakHttp.JSON;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.base64Url;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.claims;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.form;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.get;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.location;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.post;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.queryOf;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.randomBytes;
import static com.hookrelay.testsupport.keycloak.KeycloakHttp.strings;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin.TestUser;
import com.hookrelay.testsupport.keycloak.KeycloakBrowser;
import com.hookrelay.testsupport.keycloak.KeycloakHttp;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import com.hookrelay.testsupport.keycloak.Pkce;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;

/**
 * The realm import of step A.1 ({@code docs/AUTH_PLAN.md} A.1 J) against a real Keycloak built from
 * {@code deploy/keycloak/Dockerfile} with {@code config/keycloak/hookrelay-realm.local.json}
 * imported ({@link KeycloakTestContainer}). Browser-side requests go to {@code
 * http://localhost:18180}, backchannel requests (token endpoint, Admin REST API) to {@code
 * http://127.0.0.1:18180}: the issuer stays {@code http://localhost:18180/realms/hookrelay}. The
 * test container's random bootstrap administrator creates verified test users and sets the
 * dashboard client's secret, as {@code deploy/keycloak/bin/configure-realm.sh} does on the host.
 * The HTTP, browser, PKCE and admin helpers are shared with step A.9's {@code
 * ConsoleKeycloakE2ETest} ({@code testsupport.keycloak}).
 */
@Tag(Tags.E2E)
class KeycloakRealmImportE2ETest {

  private static final String DASHBOARD = "hookrelay-dashboard";
  private static final String REDIRECT_URI = "http://localhost:3001/auth/callback";
  private static final String REALM_PATH = "/realms/" + KeycloakTestContainer.REALM;
  private static final String AUTH_PATH = REALM_PATH + "/protocol/openid-connect/auth";
  private static final String TOKEN_PATH = REALM_PATH + "/protocol/openid-connect/token";
  private static final String ADMIN_REALM = KeycloakAdmin.REALM;

  private static KeycloakTestContainer keycloak;
  private static KeycloakAdmin admin;
  private static String dashboardSecret;

  @BeforeAll
  static void startKeycloakAndSetTheDashboardSecret() throws Exception {
    keycloak = KeycloakTestContainer.instance();
    admin = new KeycloakAdmin(keycloak);
    dashboardSecret = KeycloakHttp.randomSecret();
    admin.setClientSecret(DASHBOARD, dashboardSecret);
  }

  // ==================== DISCOVERY ====================

  @Test
  void givenImportedRealm_whenDiscoveryRequested_thenIssuerAndS256Advertised() throws Exception {
    // Given
    String discovery = REALM_PATH + "/.well-known/openid-configuration";

    // When
    HttpResponse<String> browserSide = get(keycloak.frontendUrl(discovery), Map.of());
    HttpResponse<String> backchannel = get(keycloak.backchannelUrl(discovery), Map.of());

    // Then: the backchannel host string changes the endpoints it is served, never the issuer
    assertThat(browserSide.statusCode()).isEqualTo(200);
    JsonNode document = JSON.readTree(browserSide.body());
    assertThat(document.path("issuer").asString()).isEqualTo(keycloak.issuer());
    assertThat(strings(document.path("code_challenge_methods_supported"))).contains("S256");
    assertThat(backchannel.statusCode()).isEqualTo(200);
    JsonNode backchannelDocument = JSON.readTree(backchannel.body());
    assertThat(backchannelDocument.path("issuer").asString()).isEqualTo(keycloak.issuer());
    assertThat(backchannelDocument.path("token_endpoint").asString())
        .isEqualTo(keycloak.backchannelUrl(TOKEN_PATH));
  }

  // ==================== AUTHORIZATION REQUESTS ====================

  @Test
  void givenAuthorizationRequestWithoutCodeChallenge_whenSent_thenNoCodeIsIssued()
      throws Exception {
    // Given
    Map<String, String> query = authorizationQuery(REDIRECT_URI);

    // When
    HttpResponse<String> response =
        new KeycloakBrowser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));

    // Then: the error goes back to the registered redirect URI, without an authorization code
    assertThat(response.statusCode()).isEqualTo(302);
    Map<String, String> redirect = queryOf(location(response));
    assertThat(location(response)).startsWith(REDIRECT_URI + "?");
    assertThat(redirect).containsEntry("error", "invalid_request").doesNotContainKey("code");
    assertThat(redirect.get("error_description")).contains("code_challenge_method");
  }

  @Test
  void givenUnregisteredRedirectUri_whenAuthorizationRequested_thenKeycloakRefusesToRedirect()
      throws Exception {
    // Given
    Pkce pkce = Pkce.create();
    Map<String, String> query = pkce.apply(authorizationQuery("https://attacker.example/callback"));

    // When
    HttpResponse<String> response =
        new KeycloakBrowser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));

    // Then: an error page of Keycloak itself, no redirect anywhere
    assertThat(response.statusCode()).isEqualTo(400);
    assertThat(response.headers().firstValue("Location")).isEmpty();
    assertThat(response.body()).contains("Invalid parameter: redirect_uri");
  }

  // ==================== IMPORT ON AN EXISTING REALM ====================

  @Test
  void givenSecondStartWithExistingRealm_whenStarted_thenImportSkippedAndRealmUnchanged()
      throws Exception {
    // Given: a change made after the first import, which a second import would overwrite
    String marker = "HookRelay " + base64Url(randomBytes(6));
    assertThat(admin.send("PUT", ADMIN_REALM, Map.of("displayName", marker)).statusCode())
        .isEqualTo(204);
    GenericContainer<?> second = keycloak.anotherContainer(keycloak.database());

    // When
    String logs;
    try {
      second.start();
      logs = second.getLogs();
    } finally {
      second.stop();
    }

    // Then
    try {
      assertThat(logs).contains("Realm 'hookrelay' already exists. Import skipped");
      assertThat(admin.json("GET", ADMIN_REALM).path("displayName").asString()).isEqualTo(marker);
      assertThat(realmRows()).isEqualTo(1);
    } finally {
      admin.send("PUT", ADMIN_REALM, Map.of("displayName", "HookRelay"));
    }
  }

  // ==================== CODE EXCHANGE ====================

  @Test
  void
      givenClientSecretBasicAndPkce_whenAuthorizationCodeExchanged_thenTokensIssuedWithSubAndAudience()
          throws Exception {
    // Given
    TestUser user = admin.createVerifiedUser();
    Pkce pkce = Pkce.create();
    String code = signIn(user, pkce);

    // When: client_secret_basic (D-A15) on the backchannel host, with the PKCE verifier
    HttpResponse<String> response =
        post(
            keycloak.backchannelUrl(TOKEN_PATH),
            Map.of(
                "grant_type",
                "authorization_code",
                "code",
                code,
                "redirect_uri",
                REDIRECT_URI,
                "code_verifier",
                pkce.verifier()),
            Map.of("Authorization", KeycloakHttp.basic(DASHBOARD, dashboardSecret)));

    // Then
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode tokens = JSON.readTree(response.body());
    JsonNode access = claims(tokens.path("access_token").asString());
    assertThat(access.path("iss").asString()).isEqualTo(keycloak.issuer());
    assertThat(access.path("sub").asString()).isEqualTo(user.id());
    assertThat(strings(access.path("aud"))).contains("hookrelay-api");
    assertThat(access.path("azp").asString()).isEqualTo(DASHBOARD);
    assertThat(access.path("typ").asString()).isEqualTo("Bearer");
    assertThat(access.path("email_verified").asBoolean()).isTrue();
    assertThat(claims(tokens.path("id_token").asString()).path("iss").asString())
        .isEqualTo(keycloak.issuer());
    assertThat(claims(tokens.path("refresh_token").asString()).path("typ").asString())
        .isEqualTo("Refresh");
    System.out.printf(
        "client_secret_basic + PKCE S256 code exchange: HTTP %d, iss=%s, sub present=%s, aud=%s, azp=%s,"
            + " refresh typ=%s%n",
        response.statusCode(),
        access.path("iss").asString(),
        !access.path("sub").asString().isBlank(),
        strings(access.path("aud")),
        access.path("azp").asString(),
        claims(tokens.path("refresh_token").asString()).path("typ").asString());
  }

  @Test
  void givenClientSecretPostWithoutPkce_whenCodeExchanged_thenRejected() throws Exception {
    // Given: a code issued for a PKCE request
    TestUser user = admin.createVerifiedUser();
    String code = signIn(user, Pkce.create());

    // When: client_secret_post and no code_verifier
    HttpResponse<String> response =
        post(
            keycloak.backchannelUrl(TOKEN_PATH),
            Map.of(
                "grant_type", "authorization_code",
                "code", code,
                "redirect_uri", REDIRECT_URI,
                "client_id", DASHBOARD,
                "client_secret", dashboardSecret),
            Map.of());

    // Then
    assertThat(response.statusCode()).isEqualTo(400);
    JsonNode error = JSON.readTree(response.body());
    assertThat(error.path("error").asString()).isEqualTo("invalid_grant");
    assertThat(error.path("error_description").asString())
        .contains("PKCE code verifier not specified");
    assertThat(response.body()).doesNotContain("access_token");
  }

  // ==================== CLIENT POLICIES (D-A15) ====================

  @Test
  void givenImportedRealm_whenClientPoliciesExported_thenOnlyHookrelayDashboardProfileApplies()
      throws Exception {
    // Given
    String marked = "probe-marked-" + base64Url(randomBytes(4)).toLowerCase();
    String unmarked = "probe-unmarked-" + base64Url(randomBytes(4)).toLowerCase();

    // When
    JsonNode profiles = admin.json("GET", ADMIN_REALM + "/client-policies/profiles");
    JsonNode policies = admin.json("GET", ADMIN_REALM + "/client-policies/policies");
    Map<String, String> probes = new LinkedHashMap<>();
    try {
      for (String probe : List.of(marked, unmarked)) {
        Map<String, Object> representation = new LinkedHashMap<>();
        representation.put("clientId", probe);
        representation.put("publicClient", false);
        representation.put("standardFlowEnabled", true);
        representation.put("redirectUris", List.of(REDIRECT_URI));
        representation.put(
            "attributes",
            probe.equals(marked) ? Map.of("hookrelay.client-policy", "dashboard") : Map.of());
        assertThat(admin.send("POST", ADMIN_REALM + "/clients", representation).statusCode())
            .isEqualTo(201);
        Map<String, String> query = authorizationQuery(REDIRECT_URI);
        query.put("client_id", probe);
        HttpResponse<String> response =
            new KeycloakBrowser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));
        probes.put(
            probe,
            response.statusCode() + " " + response.headers().firstValue("Location").orElse(""));
      }
    } finally {
      for (String probe : List.of(marked, unmarked)) {
        for (JsonNode found : admin.json("GET", ADMIN_REALM + "/clients?clientId=" + probe)) {
          admin.send("DELETE", ADMIN_REALM + "/clients/" + found.path("id").asString(), null);
        }
      }
    }

    // Then: exactly the custom profile and policy; no built-in OAuth 2.1 or FAPI profile is applied
    assertThat(names(profiles.path("profiles"))).containsExactly("hookrelay-dashboard-profile");
    assertThat(names(profiles.path("profiles").path(0).path("executors"), "executor"))
        .containsExactlyInAnyOrder("pkce-enforcer", "reject-implicit-grant", "reject-ropc-grant");
    assertThat(names(policies.path("policies"))).containsExactly("hookrelay-dashboard-policy");
    JsonNode policy = policies.path("policies").path(0);
    assertThat(policy.path("enabled").asBoolean()).isTrue();
    assertThat(strings(policy.path("profiles"))).containsExactly("hookrelay-dashboard-profile");
    assertThat(names(policy.path("conditions"), "condition")).containsExactly("client-attributes");
    // and the profile alone enforces PKCE on a client that carries the marker but no PKCE attribute
    assertThat(probes.get(marked))
        .startsWith("302 " + REDIRECT_URI)
        .contains("error=invalid_request");
    assertThat(probes.get(unmarked)).startsWith("200 ");
  }

  // ==================== HELPERS ====================

  private static Map<String, String> authorizationQuery(String redirectUri) {
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", DASHBOARD);
    query.put("redirect_uri", redirectUri);
    query.put("response_type", "code");
    query.put("scope", "openid");
    query.put("state", base64Url(randomBytes(12)));
    query.put("nonce", base64Url(randomBytes(12)));
    return query;
  }

  /** Signs the user in with the code flow on the browser-side host; returns the code. */
  private static String signIn(TestUser user, Pkce pkce) throws IOException, InterruptedException {
    HttpResponse<String> submitted =
        new KeycloakBrowser()
            .signIn(
                keycloak.frontendUrl(AUTH_PATH)
                    + "?"
                    + form(pkce.apply(authorizationQuery(REDIRECT_URI))),
                user.email(),
                user.password());
    assertThat(submitted.statusCode()).as("login: %s", submitted.body()).isEqualTo(302);
    Map<String, String> callback = queryOf(location(submitted));
    assertThat(location(submitted)).startsWith(REDIRECT_URI + "?");
    assertThat(callback).containsKey("code").doesNotContainKey("error");
    return callback.get("code");
  }

  private static int realmRows() throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                keycloak.database().jdbcUrl(),
                keycloak.database().username(),
                keycloak.database().password());
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT count(*) FROM realm WHERE name = 'hookrelay'")) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private static List<String> names(JsonNode items) {
    return names(items, "name");
  }

  private static List<String> names(JsonNode items, String field) {
    List<String> values = new ArrayList<>();
    items.forEach(item -> values.add(item.path(field).asString()));
    return values;
  }
}
