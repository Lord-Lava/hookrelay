package com.hookrelay.testsupport.keycloak;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The Admin REST API of a {@link KeycloakTestContainer} as the container's random bootstrap
 * administrator (test code only; the deployment never has an administrator at rest). It does what
 * {@code deploy/keycloak/bin/configure-realm.sh} does on the beta host (client secrets, the service
 * account's two roles) and creates verified test users with a random password per run. Every
 * request asks the master realm's {@code admin-cli} for a fresh token on the backchannel host.
 */
public final class KeycloakAdmin {

  /** The admin path of realm {@value KeycloakTestContainer#REALM}. */
  public static final String REALM = "/admin/realms/" + KeycloakTestContainer.REALM;

  private final KeycloakTestContainer keycloak;

  public KeycloakAdmin(KeycloakTestContainer keycloak) {
    this.keycloak = keycloak;
  }

  /**
   * A user of realm {@value KeycloakTestContainer#REALM}.
   *
   * @param id the Keycloak user ID, from the {@code Location} of its creation
   * @param email its email and user name
   * @param password its random password
   */
  public record TestUser(String id, String email, String password) {}

  /** {@code method path} with the JSON {@code body} (or none) as the administrator. */
  public HttpResponse<String> send(String method, String path, Object body)
      throws IOException, InterruptedException {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(keycloak.backchannelUrl(path)))
            .timeout(KeycloakHttp.REQUEST_TIMEOUT)
            .header("Authorization", "Bearer " + token())
            .header("Content-Type", "application/json");
    request.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(KeycloakHttp.JSON.writeValueAsString(body)));
    return KeycloakHttp.client().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  /** {@code method path} that must answer 200; its JSON body. */
  public JsonNode json(String method, String path) throws IOException, InterruptedException {
    HttpResponse<String> response = send(method, path, null);
    assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(200);
    return KeycloakHttp.JSON.readTree(response.body());
  }

  /** The representation of the realm's client {@code clientId}, which must exist exactly once. */
  public JsonNode client(String clientId) throws IOException, InterruptedException {
    JsonNode found = json("GET", REALM + "/clients?clientId=" + clientId);
    assertThat(found.size()).as("client %s", clientId).isEqualTo(1);
    return found.path(0);
  }

  /** Sets the secret of the confidential client {@code clientId}, as configure-realm.sh does. */
  public void setClientSecret(String clientId, String secret)
      throws IOException, InterruptedException {
    JsonNode client = client(clientId);
    Map<String, Object> representation =
        KeycloakHttp.JSON.convertValue(
            client,
            KeycloakHttp.JSON
                .getTypeFactory()
                .constructMapType(Map.class, String.class, Object.class));
    representation.put("secret", secret);
    HttpResponse<String> updated =
        send("PUT", REALM + "/clients/" + client.path("id").asString(), representation);
    assertThat(updated.statusCode())
        .as("set the client secret of %s: %s", clientId, updated.body())
        .isEqualTo(204);
  }

  /**
   * Grants the service account of {@code clientId} the client roles {@code roles} of {@code
   * roleClientId}, as configure-realm.sh grants {@code hookrelay-backend-admin} exactly {@code
   * realm-management/manage-users} and {@code view-users} (the realm import cannot).
   */
  public void grantServiceAccountRoles(String clientId, String roleClientId, String... roles)
      throws IOException, InterruptedException {
    String serviceAccount =
        json(
                "GET",
                REALM
                    + "/clients/"
                    + client(clientId).path("id").asString()
                    + "/service-account-user")
            .path("id")
            .asString();
    String roleClient = client(roleClientId).path("id").asString();
    List<JsonNode> representations = new ArrayList<>();
    for (String role : roles) {
      representations.add(json("GET", REALM + "/clients/" + roleClient + "/roles/" + role));
    }
    HttpResponse<String> granted =
        send(
            "POST",
            REALM + "/users/" + serviceAccount + "/role-mappings/clients/" + roleClient,
            representations);
    assertThat(granted.statusCode())
        .as("grant %s of %s: %s", List.of(roles), roleClientId, granted.body())
        .isEqualTo(204);
  }

  /**
   * A new enabled user with a verified synthetic {@code example.test} address as user name and
   * email, the name "End ToEnd" and a random password generated now.
   */
  public TestUser createVerifiedUser() throws IOException, InterruptedException {
    String email =
        "e2e-"
            + KeycloakHttp.base64Url(KeycloakHttp.randomBytes(6))
                .toLowerCase()
                .replace('_', 'x')
                .replace('-', 'y')
            + "@example.test";
    String password = "Synthetic-" + KeycloakHttp.base64Url(KeycloakHttp.randomBytes(12));
    Map<String, Object> user = new LinkedHashMap<>();
    user.put("username", email);
    user.put("email", email);
    user.put("emailVerified", true);
    user.put("enabled", true);
    user.put("firstName", "End");
    user.put("lastName", "ToEnd");
    user.put(
        "credentials", List.of(Map.of("type", "password", "value", password, "temporary", false)));
    HttpResponse<String> created = send("POST", REALM + "/users", user);
    assertThat(created.statusCode()).as("create user: %s", created.body()).isEqualTo(201);
    String path = URI.create(created.headers().firstValue("Location").orElseThrow()).getPath();
    return new TestUser(path.substring(path.lastIndexOf('/') + 1), email, password);
  }

  /** A token of the bootstrap administrator from the master realm's {@code admin-cli}. */
  private String token() throws IOException, InterruptedException {
    HttpResponse<String> response =
        KeycloakHttp.post(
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
    return KeycloakHttp.JSON.readTree(response.body()).path("access_token").asString();
  }
}
