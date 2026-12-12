package com.hookrelay.auth.apikey.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.console.Permission;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The API-key routes of the console over real HTTP ({@code docs/AUTH_PLAN.md} step A.5, J): the
 * application on a random port with the console enabled against {@link TestOidcProvider}, real
 * PostgreSQL, and the machine API on the same port. A key created through the console must
 * authenticate {@code POST /v1/events} exactly like an operator-created key and stop on the request
 * after its revocation; its secret must appear only in the creating response; another project's or
 * organization's key is never found. The key format and its hash are restated here from the plan
 * text, independently of the production code: {@code hr_live_}, 12 letters or digits, an underscore
 * and 43 base64url characters, stored as the lowercase hex SHA-256 of the whole key.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class ApiKeyConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();

  /** H.2, restated: the whole key a console creation returns. */
  private static final Pattern PLAN_SECRET =
      Pattern.compile("hr_live_([A-Za-z0-9]{12})_[A-Za-z0-9_-]{43}");

  /** The default of hookrelay.console.api-keys.max-active-per-project (approved 2026-12-05). */
  private static final int KEY_LIMIT = 20;

  private static final String EVENT = "{\"eventType\":\"console.key\",\"data\":{\"n\":1}}";

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;

  /** The real access service; one test deactivates the organization right after its check. */
  @MockitoSpyBean private ConsoleAccessService access;

  private ConsoleFixtures fixtures;
  private ConsoleHttp http;
  private HttpClient machine;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
    machine = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterEach
  void cleanUp() {
    http.close();
    machine.close();
    fixtures.truncate();
  }

  /** An organization with an owner, a developer and a viewer, and one project of it. */
  private record Team(
      UUID organization,
      UUID project,
      ConsoleUser owner,
      ConsoleUser developer,
      ConsoleUser viewer) {}

  private Team team() {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser developer = fixtures.user("developer");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization =
        fixtures.organization(
            "Acme", members(owner, "owner", developer, "developer", viewer, "viewer"));
    return new Team(
        organization, fixtures.project(organization, "Payments"), owner, developer, viewer);
  }

  // ==================== CREATE ====================

  @Test
  void givenDeveloper_whenCreateApiKey_then201SecretOnceAndKeyAuthenticatesMachineApi()
      throws Exception {
    // Given: a developer of the project's organization
    Team team = team();

    // When
    HttpResponse<String> created = create(team.developer(), team.project(), "  CI deploy key  ");

    // Then: 201 with the key's metadata and its secret, never to be stored
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    OpenApiContract.expect(created, 201);
    assertThat(created.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode body = mapper.readTree(created.body());
    String secret = body.path("secret").asString();
    var format = PLAN_SECRET.matcher(secret);
    assertThat(format.matches()).as(secret).isTrue();
    JsonNode key = body.path("apiKey");
    UUID keyId = UUID.fromString(key.path("id").asString());
    assertThat(key.path("name").asString()).isEqualTo("CI deploy key");
    assertThat(key.path("keyPrefix").asString()).isEqualTo(format.group(1));
    assertThat(key.path("createdBy").path("userId").asString())
        .isEqualTo(team.developer().id().toString());
    assertThat(key.path("createdBy").path("email").asString()).isEqualTo(team.developer().email());
    assertThat(key.path("lastUsedAt").isNull()).isTrue();
    assertThat(key.path("revokedAt").isNull()).isTrue();
    assertThat(key.path("revokedBy").isNull()).isTrue();
    // Then: only the prefix and the SHA-256 of the whole key are stored, with the creator
    assertThat(
            jdbc.queryForMap(
                "SELECT project_id, key_prefix, key_hash, created_by_user_id FROM api_keys"
                    + " WHERE id = ?",
                keyId))
        .containsEntry("project_id", team.project())
        .containsEntry("key_prefix", format.group(1))
        .containsEntry("key_hash", ConsoleFixtures.tokenHash(secret))
        .containsEntry("created_by_user_id", team.developer().id());
    // Then: one audit row with the prefix only
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "API_KEY_CREATED");
          assertThat(row).containsEntry("target_type", "API_KEY");
          assertThat(row).containsEntry("target_id", keyId);
          assertThat(row).containsEntry("actor_user_id", team.developer().id());
          assertThat(row.get("details").toString())
              .isEqualTo("{\"keyPrefix\": \"" + format.group(1) + "\"}");
        });

    // When: the machine API is called with the new key
    HttpResponse<String> accepted = ingest(secret);

    // Then: it authenticates like any other key of the project
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
    OpenApiContract.expect(accepted, 202);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, team.project()))
        .isOne();

    // When: the key is revoked through the console, then used again
    HttpResponse<String> revoked = revoke(team.developer(), team.project(), keyId);
    HttpResponse<String> refused = ingest(secret);

    // Then: the very next machine request is refused
    OpenApiContract.expect(revoked, 204);
    OpenApiContract.expect(refused, 401);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, team.project()))
        .isOne();
  }

  @Test
  void givenOrganizationDeactivatedAfterAuthorization_whenCreateApiKey_then404AndNoKey()
      throws Exception {
    // Given: a developer whose permission check passes, after which the organization is
    // deactivated in a separate, committed transaction, before the creation's transaction starts
    Team team = team();
    String token = fixtures.token(team.developer());
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Mockito.doAnswer(
            invocation -> {
              Object granted = invocation.callRealMethod();
              fixtures.deactivate(team.organization());
              return granted;
            })
        .when(access)
        .authorizeProject(team.developer().id(), team.project(), Permission.API_KEY_MANAGE);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("POST", keysPath(team.project()), token, "{\"name\": \"late key\"}");

    // Then: the creation's first lock re-checks deactivated_at IS NULL, so it is a 404 and no
    // key exists that ApiKeyAuthService (which does not read organizations) would accept
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project not found");
    assertThat(response.body()).doesNotContain("hr_live_");
    assertThat(fixtures.activeApiKeys(team.project())).isZero();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    Mockito.verify(access)
        .authorizeProject(team.developer().id(), team.project(), Permission.API_KEY_MANAGE);
  }

  @Test
  void givenViewer_whenCreateApiKey_then403() throws Exception {
    // Given
    Team team = team();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = create(team.viewer(), team.project(), "viewer key");

    // Then: viewers hold API_KEY_READ only
    OpenApiContract.expect(response, 403);
    assertThat(mapper.readTree(response.body()).path("type").asString())
        .isEqualTo("urn:hookrelay:problem:insufficient-role");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "{\"name\": null}",
        "{\"name\": \"   \"}",
        "{\"name\": \"line\\nbreak\"}",
        "{\"name\": [\"array\"]}",
        "not json"
      })
  void givenInvalidName_whenCreateApiKey_then400AndNothingWritten(String body) throws Exception {
    // Given
    Team team = team();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("POST", keysPath(team.project()), fixtures.token(team.owner()), body);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(response.body()).doesNotContain("break").doesNotContain("hr_live_");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenNameOf81Characters_whenCreateApiKey_then400ButEightyAccepted() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> tooLong = create(team.owner(), team.project(), "k".repeat(81));
    HttpResponse<String> longest = create(team.owner(), team.project(), "k".repeat(80));

    // Then: 80 characters is the column's limit
    OpenApiContract.expect(tooLong, 400);
    assertThat(mapper.readTree(tooLong.body()).path("detail").asString())
        .isEqualTo("name must be 1 to 80 characters without control characters");
    OpenApiContract.expect(longest, 201);
  }

  @Test
  void givenTwentyActiveKeys_whenAnotherCreated_then409ApiKeyLimitReached() throws Exception {
    // Given: the project holds the default 20 active keys and one revoked key
    Team team = team();
    for (int index = 0; index < KEY_LIMIT; index++) {
      fixtures.apiKey(team.project(), "key " + index);
    }
    StoredApiKey old = fixtures.apiKey(team.project(), "old key");
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE id = ?", old.id());
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = create(team.owner(), team.project(), "one too many");

    // Then: the typed problem; revoked keys did not count, and nothing was written
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "ApiKeyLimitReached");
    assertThat(fixtures.rowCounts()).isEqualTo(before);

    // When: one key is revoked, so another fits
    HttpResponse<String> revoked = revoke(team.owner(), team.project(), firstActiveKey(team));
    HttpResponse<String> created = create(team.owner(), team.project(), "replacement");

    // Then
    OpenApiContract.expect(revoked, 204);
    OpenApiContract.expect(created, 201);
    assertThat(fixtures.activeApiKeys(team.project())).isEqualTo(KEY_LIMIT);
  }

  @Test
  void givenConcurrentCreatesAtLimitMinusOne_whenCreated_thenExactlyOneSucceeds() throws Exception {
    // Given: one key below the limit, and eight creations released together
    Team team = team();
    for (int index = 0; index < KEY_LIMIT - 1; index++) {
      fixtures.apiKey(team.project(), "key " + index);
    }
    String token = fixtures.token(team.developer());
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);

    // When
    List<Integer> statuses =
        Races.race(
            8,
            () ->
                http.send("POST", keysPath(team.project()), token, "{\"name\": \"raced\"}")
                    .statusCode());

    // Then: the organization and project row locks serialize them; the limit holds
    assertThat(statuses).hasSize(8).containsOnlyOnce(201);
    assertThat(statuses.stream().filter(status -> status == 409)).hasSize(7);
    assertThat(fixtures.activeApiKeys(team.project())).isEqualTo(KEY_LIMIT);
    assertThat(fixtures.auditRows(team.organization())).hasSize(1);
  }

  // ==================== LIST ====================

  @Test
  void givenCreatedKey_whenListed_thenNoSecretAndHashNotExposed() throws Exception {
    // Given: a key created through the console and an operator's key
    Team team = team();
    HttpResponse<String> created = create(team.owner(), team.project(), "console key");
    String secret = mapper.readTree(created.body()).path("secret").asString();
    StoredApiKey operator = fixtures.apiKey(team.project(), "operator key", Duration.ofDays(1));

    // When: a viewer lists the project's keys
    HttpResponse<String> response =
        http.get(keysPath(team.project()), fixtures.token(team.viewer()));

    // Then: metadata only, newest first; no secret, no part of it and no hash
    OpenApiContract.expect(response, 200);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode keys = mapper.readTree(response.body()).path("apiKeys");
    assertThat(keys.size()).isEqualTo(2);
    assertThat(keys.get(0).path("name").asString()).isEqualTo("console key");
    assertThat(keys.get(0).path("createdBy").path("userId").asString())
        .isEqualTo(team.owner().id().toString());
    assertThat(keys.get(1).path("keyPrefix").asString()).isEqualTo(operator.prefix());
    assertThat(keys.get(1).path("createdBy").isNull()).isTrue();
    for (JsonNode key : keys) {
      assertThat(key.propertyNames())
          .containsExactlyInAnyOrder(
              "id",
              "name",
              "keyPrefix",
              "createdAt",
              "createdBy",
              "lastUsedAt",
              "revokedAt",
              "revokedBy");
    }
    for (String hidden :
        List.of(
            secret,
            secretPart(secret),
            ConsoleFixtures.tokenHash(secret),
            operator.rawKey(),
            ConsoleFixtures.tokenHash(operator.rawKey()))) {
      assertThat(response.body()).doesNotContain(hidden);
    }
    assertThat(mapper.readTree(response.body()).path("nextCursor").isNull()).isTrue();
  }

  @Test
  void givenRevokedKeys_whenListedWithAndWithoutIncludeRevoked_thenFilteredAndRevokerShown()
      throws Exception {
    // Given: an active key, a key revoked through the console and one revoked by an operator
    Team team = team();
    StoredApiKey active = fixtures.apiKey(team.project(), "active", Duration.ofMinutes(3));
    StoredApiKey byConsole = fixtures.apiKey(team.project(), "by console", Duration.ofMinutes(2));
    StoredApiKey byOperator = fixtures.apiKey(team.project(), "by operator", Duration.ofMinutes(1));
    OpenApiContract.expect(revoke(team.developer(), team.project(), byConsole.id()), 204);
    jdbc.update("UPDATE api_keys SET revoked_at = now() WHERE id = ?", byOperator.id());
    String token = fixtures.token(team.viewer());

    // When
    JsonNode activeOnly = list(token, team.project(), "");
    JsonNode everything = list(token, team.project(), "?includeRevoked=true");

    // Then: active keys by default; every key with includeRevoked, newest first, with the revoker
    // when a console user revoked it
    assertThat(ids(activeOnly)).containsExactly(active.id());
    assertThat(ids(everything)).containsExactly(byOperator.id(), byConsole.id(), active.id());
    JsonNode consoleRevoked = everything.path("apiKeys").get(1);
    assertThat(consoleRevoked.path("revokedAt").isNull()).isFalse();
    assertThat(consoleRevoked.path("revokedBy").path("userId").asString())
        .isEqualTo(team.developer().id().toString());
    assertThat(everything.path("apiKeys").get(0).path("revokedBy").isNull()).isTrue();
    assertThat(everything.path("apiKeys").get(0).path("revokedAt").isNull()).isFalse();
  }

  @Test
  void givenKeysPage_whenCursorFollowed_thenAllKeysOnceNewestFirst() throws Exception {
    // Given: five keys a minute apart
    Team team = team();
    List<UUID> newestFirst = new ArrayList<>();
    for (int index = 0; index < 5; index++) {
      newestFirst.add(
          0, fixtures.apiKey(team.project(), "key " + index, Duration.ofMinutes(10 - index)).id());
    }
    String token = fixtures.token(team.viewer());

    // When: pages of two
    List<UUID> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      HttpResponse<String> response =
          http.get(
              keysPath(team.project()) + "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor),
              token);
      OpenApiContract.expect(response, 200);
      JsonNode page = mapper.readTree(response.body());
      seen.addAll(ids(page));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
      pages++;
    } while (cursor != null);

    // Then
    assertThat(seen).isEqualTo(newestFirst);
    assertThat(pages).isEqualTo(3);
  }

  @Test
  void givenCursorOfOtherProjectOrFilter_whenListed_then400InvalidCursor() throws Exception {
    // Given: a cursor of the first page of project A (active keys only)
    Team team = team();
    UUID other = fixtures.project(team.organization(), "Other");
    for (int index = 0; index < 3; index++) {
      fixtures.apiKey(team.project(), "key " + index, Duration.ofMinutes(5 - index));
    }
    String token = fixtures.token(team.owner());
    String cursor =
        mapper
            .readTree(http.get(keysPath(team.project()) + "?limit=1", token).body())
            .path("nextCursor")
            .asString();

    // When / Then: the cursor is bound to the project and the includeRevoked value
    for (String path :
        List.of(
            keysPath(other) + "?cursor=" + cursor,
            keysPath(team.project()) + "?includeRevoked=true&cursor=" + cursor,
            keysPath(team.project()) + "?cursor=not-a-cursor",
            keysPath(team.project()) + "?limit=0",
            keysPath(team.project()) + "?limit=101",
            keysPath(team.project()) + "?includeRevoked=maybe")) {
      HttpResponse<String> response = http.get(path, token);
      OpenApiContract.expect(response, 400);
    }
    assertThat(
            mapper
                .readTree(http.get(keysPath(other) + "?cursor=" + cursor, token).body())
                .path("detail")
                .asString())
        .isEqualTo("Invalid cursor");
  }

  // ==================== REVOKE ====================

  @Test
  void givenRevokedKey_whenUsedOnMachineApi_then401() throws Exception {
    // Given: an operator-created key that authenticates
    Team team = team();
    StoredApiKey key = fixtures.apiKey(team.project(), "operator key");
    OpenApiContract.expect(ingest(key.rawKey()), 202);

    // When: an owner revokes it through the console
    HttpResponse<String> revoked = revoke(team.owner(), team.project(), key.id());

    // Then: 204, the revoker and one audit row; the next machine request is 401
    OpenApiContract.expect(revoked, 204);
    assertThat(revoked.headers().allValues("Cache-Control")).containsExactly("no-store");
    assertThat(fixtures.apiKeyRow(key.id())).containsEntry("revoked_by_user_id", team.owner().id());
    assertThat(fixtures.apiKeyRow(key.id()).get("revoked_at")).isNotNull();
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "API_KEY_REVOKED");
          assertThat(row).containsEntry("target_id", key.id());
          assertThat(row).containsEntry("details", "{}");
        });
    HttpResponse<String> refused = ingest(key.rawKey());
    OpenApiContract.expect(refused, 401);
  }

  @Test
  void givenAlreadyRevokedKey_whenRevokedAgain_then204WithoutSecondAuditRow() throws Exception {
    // Given: a key revoked through the console
    Team team = team();
    StoredApiKey key = fixtures.apiKey(team.project(), "key");
    OpenApiContract.expect(revoke(team.owner(), team.project(), key.id()), 204);
    Map<String, Object> revokedRow = fixtures.apiKeyRow(key.id());

    // When: a developer revokes it again
    HttpResponse<String> again = revoke(team.developer(), team.project(), key.id());

    // Then: the same 204; the row keeps its first revocation; still one audit row
    OpenApiContract.expect(again, 204);
    assertThat(fixtures.apiKeyRow(key.id())).isEqualTo(revokedRow);
    assertThat(fixtures.auditRows(team.organization())).hasSize(1);
  }

  @Test
  void givenKeyOfOtherProject_whenRevoked_then404AndKeyStillActive() throws Exception {
    // Given: a key of another project of the same organization, and one of another organization
    Team team = team();
    UUID sibling = fixtures.project(team.organization(), "Sibling");
    StoredApiKey siblingKey = fixtures.apiKey(sibling, "sibling key");
    ConsoleUser stranger = fixtures.user("stranger");
    UUID foreignOrganization = fixtures.organization("Foreign", members(stranger, "owner"));
    StoredApiKey foreignKey =
        fixtures.apiKey(fixtures.project(foreignOrganization, "Foreign project"), "foreign key");
    Map<String, Integer> before = fixtures.rowCounts();

    // When: an owner of the first project revokes them under its own project
    HttpResponse<String> siblingResponse = revoke(team.owner(), team.project(), siblingKey.id());
    HttpResponse<String> foreignResponse = revoke(team.owner(), team.project(), foreignKey.id());

    // Then: 404 "API key not found" for both, nothing changed, both keys still authenticate
    for (HttpResponse<String> response : List.of(siblingResponse, foreignResponse)) {
      OpenApiContract.expect(response, 404);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isEqualTo("API key not found");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.apiKeyRow(siblingKey.id())).containsEntry("revoked_at", null);
    assertThat(fixtures.apiKeyRow(foreignKey.id())).containsEntry("revoked_at", null);
    OpenApiContract.expect(ingest(siblingKey.rawKey()), 202);
    OpenApiContract.expect(ingest(foreignKey.rawKey()), 202);
  }

  @Test
  void givenViewer_whenRevokeApiKey_then403AndKeyActive() throws Exception {
    // Given
    Team team = team();
    StoredApiKey key = fixtures.apiKey(team.project(), "key");

    // When
    HttpResponse<String> response = revoke(team.viewer(), team.project(), key.id());

    // Then
    OpenApiContract.expect(response, 403);
    assertThat(fixtures.apiKeyRow(key.id())).containsEntry("revoked_at", null);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenUnverifiedEmail_whenCallingApiKeyRoutes_then403EmailNotVerified() throws Exception {
    // Given: an owner whose email is not verified (yet), and a key of the project
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    StoredApiKey key = fixtures.apiKey(project, "key");
    String token = fixtures.token(owner);

    // When / Then: every key route answers the email problem and changes nothing
    HttpResponse<String> list = http.get(keysPath(project), token);
    OpenApiContract.expect(list, 403);
    OpenApiContract.expectExample(list, "EmailNotVerified");
    for (HttpResponse<String> response :
        List.of(
            http.send("POST", keysPath(project), token, "{\"name\": \"key\"}"),
            http.delete(keysPath(project) + "/" + key.id(), token))) {
      OpenApiContract.expect(response, 403);
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:email-not-verified");
    }
    assertThat(fixtures.activeApiKeys(project)).isOne();
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  // ==================== THE SECRET ONLY IN THE CREATING RESPONSE ====================

  @Test
  void givenKeyCreation_whenLogsCaptured_thenSecretAbsent(CapturedOutput output) throws Exception {
    // Given: a key created through the console
    Team team = team();
    HttpResponse<String> created = create(team.developer(), team.project(), "logged key");
    OpenApiContract.expect(created, 201);
    String secret = mapper.readTree(created.body()).path("secret").asString();
    UUID keyId =
        UUID.fromString(mapper.readTree(created.body()).path("apiKey").path("id").asString());

    // When: every other call around it, including the machine API with the key and failures
    List<HttpResponse<String>> others = new ArrayList<>();
    others.add(http.get(keysPath(team.project()), fixtures.token(team.owner())));
    others.add(
        http.get(
            "/v1/console/organizations/" + team.organization() + "/audit-events",
            fixtures.token(team.owner())));
    others.add(ingest(secret));
    others.add(ingest(secret + "x"));
    others.add(create(team.viewer(), team.project(), "refused"));
    others.add(revoke(team.developer(), team.project(), keyId));
    others.add(ingest(secret));

    // Then: the calls answered as documented
    assertThat(others)
        .extracting(HttpResponse::statusCode)
        .containsExactly(200, 200, 202, 401, 403, 204, 401);

    // Then: neither the key, its secret part nor its hash is in any other response or the log
    List<String> hidden = List.of(secret, secretPart(secret), ConsoleFixtures.tokenHash(secret));
    for (HttpResponse<String> response : others) {
      for (String value : hidden) {
        assertThat(response.body()).doesNotContain(value);
        assertThat(response.headers().map().toString()).doesNotContain(value);
      }
    }
    for (String value : hidden) {
      assertThat(output.getAll()).doesNotContain(value);
    }
    assertThat(created.body()).contains(secret);
  }

  // ==================== HELPERS ====================

  /** The random part of a key: everything after {@code hr_live_}, the 12-character prefix and _. */
  private static String secretPart(String rawKey) {
    return rawKey.substring("hr_live_".length() + 12 + 1);
  }

  private static String keysPath(UUID project) {
    return "/v1/console/projects/" + project + "/api-keys";
  }

  private HttpResponse<String> create(ConsoleUser user, UUID project, String name)
      throws Exception {
    return http.send(
        "POST",
        keysPath(project),
        fixtures.token(user),
        "{\"name\": " + mapper.writeValueAsString(name) + "}");
  }

  private HttpResponse<String> revoke(ConsoleUser user, UUID project, UUID key) throws Exception {
    return http.delete(keysPath(project) + "/" + key, fixtures.token(user));
  }

  private JsonNode list(String token, UUID project, String query) throws Exception {
    HttpResponse<String> response = http.get(keysPath(project) + query, token);
    OpenApiContract.expect(response, 200);
    return mapper.readTree(response.body());
  }

  private static List<UUID> ids(JsonNode page) {
    List<UUID> ids = new ArrayList<>();
    page.path("apiKeys").forEach(key -> ids.add(UUID.fromString(key.path("id").asString())));
    return ids;
  }

  private UUID firstActiveKey(Team team) {
    return jdbc.queryForObject(
        "SELECT id FROM api_keys WHERE project_id = ? AND revoked_at IS NULL ORDER BY id LIMIT 1",
        UUID.class,
        team.project());
  }

  /** {@code POST /v1/events} of the machine API with {@code rawKey} as {@code X-Api-Key}. */
  private HttpResponse<String> ingest(String rawKey) throws Exception {
    return machine.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", rawKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(EVENT))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
