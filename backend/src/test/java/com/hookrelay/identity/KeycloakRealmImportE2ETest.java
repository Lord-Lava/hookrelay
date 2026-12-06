package com.hookrelay.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The realm import of step A.1 ({@code docs/AUTH_PLAN.md} A.1 J) against a real Keycloak built from
 * {@code deploy/keycloak/Dockerfile} with {@code config/keycloak/hookrelay-realm.local.json}
 * imported ({@link KeycloakTestContainer}). Browser-side requests go to {@code
 * http://localhost:18180}, backchannel requests (token endpoint, Admin REST API) to {@code
 * http://127.0.0.1:18180}: the issuer stays {@code http://localhost:18180/realms/hookrelay}. The
 * test container's random bootstrap administrator creates verified test users and sets the
 * dashboard client's secret, as {@code deploy/keycloak/bin/configure-realm.sh} does on the host.
 */
@Tag(Tags.E2E)
class KeycloakRealmImportE2ETest {

  private static final String DASHBOARD = "hookrelay-dashboard";
  private static final String REDIRECT_URI = "http://localhost:3001/auth/callback";
  private static final String REALM_PATH = "/realms/" + KeycloakTestContainer.REALM;
  private static final String AUTH_PATH = REALM_PATH + "/protocol/openid-connect/auth";
  private static final String TOKEN_PATH = REALM_PATH + "/protocol/openid-connect/token";
  private static final String ADMIN_REALM = "/admin/realms/" + KeycloakTestContainer.REALM;
  private static final Pattern LOGIN_FORM =
      Pattern.compile("<form[^>]*id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private static KeycloakTestContainer keycloak;
  private static HttpClient http;
  private static String dashboardSecret;

  @BeforeAll
  static void startKeycloakAndSetTheDashboardSecret() throws Exception {
    keycloak = KeycloakTestContainer.instance();
    http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    dashboardSecret = base64Url(randomBytes(32));
    JsonNode dashboard = client(DASHBOARD);
    Map<String, Object> representation =
        JSON.convertValue(
            dashboard,
            JSON.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
    representation.put("secret", dashboardSecret);
    HttpResponse<String> updated =
        admin("PUT", ADMIN_REALM + "/clients/" + dashboard.path("id").asString(), representation);
    assertThat(updated.statusCode())
        .as("set the dashboard client secret: %s", updated.body())
        .isEqualTo(204);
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
        new Browser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));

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
        new Browser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));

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
    assertThat(admin("PUT", ADMIN_REALM, Map.of("displayName", marker)).statusCode())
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
      assertThat(adminJson("GET", ADMIN_REALM).path("displayName").asString()).isEqualTo(marker);
      assertThat(realmRows()).isEqualTo(1);
    } finally {
      admin("PUT", ADMIN_REALM, Map.of("displayName", "HookRelay"));
    }
  }

  // ==================== CODE EXCHANGE ====================

  @Test
  void
      givenClientSecretBasicAndPkce_whenAuthorizationCodeExchanged_thenTokensIssuedWithSubAndAudience()
          throws Exception {
    // Given
    TestUser user = createVerifiedUser();
    Pkce pkce = Pkce.create();
    String code = signIn(user, pkce);
    String basic =
        Base64.getEncoder()
            .encodeToString(
                (URLEncoder.encode(DASHBOARD, UTF_8)
                        + ":"
                        + URLEncoder.encode(dashboardSecret, UTF_8))
                    .getBytes(UTF_8));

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
            Map.of("Authorization", "Basic " + basic));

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
    TestUser user = createVerifiedUser();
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
    JsonNode profiles = adminJson("GET", ADMIN_REALM + "/client-policies/profiles");
    JsonNode policies = adminJson("GET", ADMIN_REALM + "/client-policies/policies");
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
        assertThat(admin("POST", ADMIN_REALM + "/clients", representation).statusCode())
            .isEqualTo(201);
        Map<String, String> query = authorizationQuery(REDIRECT_URI);
        query.put("client_id", probe);
        HttpResponse<String> response =
            new Browser().get(keycloak.frontendUrl(AUTH_PATH) + "?" + form(query));
        probes.put(
            probe,
            response.statusCode() + " " + response.headers().firstValue("Location").orElse(""));
      }
    } finally {
      for (String probe : List.of(marked, unmarked)) {
        for (JsonNode found : adminJson("GET", ADMIN_REALM + "/clients?clientId=" + probe)) {
          admin("DELETE", ADMIN_REALM + "/clients/" + found.path("id").asString(), null);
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
    Browser browser = new Browser();
    HttpResponse<String> page =
        browser.get(
            keycloak.frontendUrl(AUTH_PATH)
                + "?"
                + form(pkce.apply(authorizationQuery(REDIRECT_URI))));
    assertThat(page.statusCode()).as("login page").isEqualTo(200);
    Matcher action = LOGIN_FORM.matcher(page.body());
    assertThat(action.find()).as("login form in %s", page.body()).isTrue();
    HttpResponse<String> submitted =
        browser.post(
            action.group(1).replace("&amp;", "&"),
            Map.of("username", user.email(), "password", user.password(), "credentialId", ""));
    assertThat(submitted.statusCode()).as("login: %s", submitted.body()).isEqualTo(302);
    Map<String, String> callback = queryOf(location(submitted));
    assertThat(location(submitted)).startsWith(REDIRECT_URI + "?");
    assertThat(callback).containsKey("code").doesNotContainKey("error");
    return callback.get("code");
  }

  private static TestUser createVerifiedUser() throws IOException, InterruptedException {
    String email =
        "e2e-"
            + base64Url(randomBytes(6)).toLowerCase().replace('_', 'x').replace('-', 'y')
            + "@example.test";
    String password = "Synthetic-" + base64Url(randomBytes(12));
    Map<String, Object> user = new LinkedHashMap<>();
    user.put("username", email);
    user.put("email", email);
    user.put("emailVerified", true);
    user.put("enabled", true);
    user.put("firstName", "End");
    user.put("lastName", "ToEnd");
    user.put(
        "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false)));
    HttpResponse<String> created = admin("POST", ADMIN_REALM + "/users", user);
    assertThat(created.statusCode()).as("create user: %s", created.body()).isEqualTo(201);
    String path = URI.create(created.headers().firstValue("Location").orElseThrow()).getPath();
    return new TestUser(path.substring(path.lastIndexOf('/') + 1), email, password);
  }

  private static JsonNode client(String clientId) throws IOException, InterruptedException {
    JsonNode found = adminJson("GET", ADMIN_REALM + "/clients?clientId=" + clientId);
    assertThat(found.size()).as("client %s", clientId).isEqualTo(1);
    return found.path(0);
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

  private static String adminToken() throws IOException, InterruptedException {
    HttpResponse<String> response =
        post(
            keycloak.backchannelUrl("/realms/master/protocol/openid-connect/token"),
            Map.of(
                "grant_type",
                "password",
                "client_id",
                "admin-cli",
                "username",
                keycloak.adminUsername(),
                "password",
                keycloak.adminPassword()),
            Map.of());
    assertThat(response.statusCode()).as("admin token").isEqualTo(200);
    return JSON.readTree(response.body()).path("access_token").asString();
  }

  private static HttpResponse<String> admin(String method, String path, Object body)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(keycloak.backchannelUrl(path)))
            .timeout(REQUEST_TIMEOUT)
            .header("Authorization", "Bearer " + adminToken())
            .header("Content-Type", "application/json");
    request.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode adminJson(String method, String path)
      throws IOException, InterruptedException {
    HttpResponse<String> response = admin(method, path, null);
    assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(200);
    return JSON.readTree(response.body());
  }

  private static HttpResponse<String> get(String url, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET();
    headers.forEach(request::header);
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      String url, Map<String, String> fields, Map<String, String> headers)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(fields)));
    headers.forEach(request::header);
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(entry ->
            URLEncoder.encode(entry.getKey(), UTF_8)
                + "="
                + URLEncoder.encode(entry.getValue(), UTF_8))
        .collect(Collectors.joining("&"));
  }

  private static String location(HttpResponse<String> response) {
    return response.headers().firstValue("Location").orElse("");
  }

  private static Map<String, String> queryOf(String url) {
    Map<String, String> query = new LinkedHashMap<>();
    String raw = URI.create(url).getRawQuery();
    if (raw != null) {
      for (String pair : raw.split("&")) {
        String[] parts = pair.split("=", 2);
        query.put(
            URLDecoder.decode(parts[0], UTF_8),
            parts.length > 1 ? URLDecoder.decode(parts[1], UTF_8) : "");
      }
    }
    return query;
  }

  private static JsonNode claims(String jwt) {
    String[] parts = jwt.split("\\.");
    assertThat(parts).hasSize(3);
    return JSON.readTree(
        new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
  }

  /** A claim or field that is a string or an array of strings, as a list. */
  private static List<String> strings(JsonNode node) {
    List<String> values = new ArrayList<>();
    if (node.isArray()) {
      node.forEach(item -> values.add(item.asString()));
    } else if (node.isString()) {
      values.add(node.asString());
    }
    return values;
  }

  private static List<String> names(JsonNode items) {
    return names(items, "name");
  }

  private static List<String> names(JsonNode items, String field) {
    List<String> values = new ArrayList<>();
    items.forEach(item -> values.add(item.path(field).asString()));
    return values;
  }

  private static byte[] randomBytes(int count) {
    byte[] bytes = new byte[count];
    RANDOM.nextBytes(bytes);
    return bytes;
  }

  private static String base64Url(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private record TestUser(String id, String email, String password) {}

  /** A PKCE S256 verifier and its challenge (RFC 7636). */
  private record Pkce(String verifier, String challenge) {

    static Pkce create() {
      String verifier = base64Url(randomBytes(32));
      try {
        byte[] digest =
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return new Pkce(verifier, base64Url(digest));
      } catch (NoSuchAlgorithmException exception) {
        throw new IllegalStateException("SHA-256 is not available", exception);
      }
    }

    Map<String, String> apply(Map<String, String> query) {
      query.put("code_challenge", challenge);
      query.put("code_challenge_method", "S256");
      return query;
    }
  }

  /**
   * The cookies of one browser on Keycloak's host. Keycloak marks its login cookies Secure even
   * over plain HTTP on localhost (where browsers treat the origin as secure), which the JDK's
   * cookie handler would not send back, so this keeps them by name.
   */
  private static final class Browser {

    private final Map<String, String> cookies = new LinkedHashMap<>();

    HttpResponse<String> get(String url) throws IOException, InterruptedException {
      return send(HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET());
    }

    HttpResponse<String> post(String url, Map<String, String> fields)
        throws IOException, InterruptedException {
      return send(
          HttpRequest.newBuilder(URI.create(url))
              .timeout(REQUEST_TIMEOUT)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
    }

    private HttpResponse<String> send(HttpRequest.Builder request)
        throws IOException, InterruptedException {
      if (!cookies.isEmpty()) {
        request.header(
            "Cookie",
            cookies.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("; ")));
      }
      HttpResponse<String> response =
          http.send(request.build(), HttpResponse.BodyHandlers.ofString());
      for (String header : response.headers().allValues("Set-Cookie")) {
        String pair = header.split(";", 2)[0];
        int equals = pair.indexOf('=');
        if (equals > 0) {
          cookies.put(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim());
        }
      }
      return response;
    }
  }
}
