package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The organization audit log of the console over real HTTP ({@code docs/AUTH_PLAN.md} step A.3,
 * H.6, J): newest first by {@code (created_at, id)}, keyset pages bound to the organization and the
 * project filter, the actor's stored email, only the allowlisted details, and {@code AUDIT_READ}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationAuditConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();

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
  private ConsoleFixtures fixtures;
  private ConsoleHttp http;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    fixtures.truncate();
  }

  // ==================== READ ====================

  @Test
  void givenAuditEvents_whenReadByAdmin_thenNewestFirstAndNoSecrets() throws Exception {
    // Given: changes made through the console by the owner, then one by the admin
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    ConsoleUser developer = fixtures.user("developer");
    UUID organization =
        fixtures.organization(
            "Acme", members(owner, "owner", admin, "admin", developer, "developer"));
    String ownerToken = fixtures.token(owner);
    String adminToken = fixtures.token(admin);
    String path = "/v1/console/organizations/" + organization;
    assertThat(
            http.send("PATCH", path, ownerToken, "{\"name\": \"Acme Secret Plans\"}").statusCode())
        .isEqualTo(200);
    assertThat(
            http.send(
                    "PATCH",
                    path + "/members/" + developer.id(),
                    adminToken,
                    "{\"role\": \"viewer\"}")
                .statusCode())
        .isEqualTo(200);

    // When
    HttpResponse<String> response = http.get(path + "/audit-events", adminToken);

    // Then: newest first, with actor, target, allowlisted details and the request ID
    OpenApiContract.expect(response, 200);
    JsonNode body = mapper.readTree(response.body());
    JsonNode events = body.path("events");
    assertThat(events).hasSize(2);
    JsonNode newest = events.get(0);
    assertThat(newest.path("action").asString()).isEqualTo("MEMBERSHIP_ROLE_CHANGED");
    assertThat(newest.path("targetType").asString()).isEqualTo("MEMBERSHIP");
    assertThat(newest.path("targetId").asString()).isEqualTo(developer.id().toString());
    assertThat(newest.path("projectId").isNull()).isTrue();
    assertThat(newest.path("actor").path("type").asString()).isEqualTo("USER");
    assertThat(newest.path("actor").path("userId").asString()).isEqualTo(admin.id().toString());
    assertThat(newest.path("actor").path("email").asString()).isEqualTo(admin.email());
    assertThat(newest.path("details").path("from").asString()).isEqualTo("developer");
    assertThat(newest.path("details").path("to").asString()).isEqualTo("viewer");
    assertThat(newest.path("requestId").asString()).isNotBlank();
    JsonNode oldest = events.get(1);
    assertThat(oldest.path("action").asString()).isEqualTo("ORGANIZATION_RENAMED");
    assertThat(oldest.path("details").isObject()).isTrue();
    assertThat(oldest.path("details").isEmpty()).isTrue();
    assertThat(body.path("nextCursor").isNull()).isTrue();
    // Then: no token, name or other free text of the requests is in the log
    assertThat(response.body())
        .doesNotContain(ownerToken)
        .doesNotContain(adminToken)
        .doesNotContain("Secret Plans")
        .doesNotContain(ownerToken.substring(ownerToken.lastIndexOf('.') + 1));
  }

  @Test
  void givenDeveloper_whenReadAudit_then403() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser developer = fixtures.user("developer");
    UUID organization =
        fixtures.organization("Acme", members(owner, "owner", developer, "developer"));

    // When
    HttpResponse<String> response =
        http.get(
            "/v1/console/organizations/" + organization + "/audit-events",
            fixtures.token(developer));

    // Then
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
  }

  @Test
  void givenAuditPages_whenCursorFollowed_thenAllRowsOnceNewestFirst() throws Exception {
    // Given: seven rows with distinct times
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    List<UUID> inserted = new ArrayList<>();
    for (int index = 0; index < 7; index++) {
      inserted.add(insertAudit(organization, null, owner.id(), index));
    }
    String token = fixtures.token(owner);

    // When: pages of three
    List<String> seen = new ArrayList<>();
    String cursor = null;
    do {
      HttpResponse<String> response =
          http.get(
              "/v1/console/organizations/"
                  + organization
                  + "/audit-events?limit=3"
                  + (cursor == null ? "" : "&cursor=" + cursor),
              token);
      OpenApiContract.expect(response, 200);
      JsonNode page = mapper.readTree(response.body());
      page.path("events").forEach(event -> seen.add(event.path("id").asString()));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
    } while (cursor != null);

    // Then: every row once, newest first
    assertThat(seen)
        .containsExactlyElementsOf(inserted.reversed().stream().map(UUID::toString).toList());
  }

  @Test
  void givenProjectFilter_whenReadAudit_thenOnlyThatProjectsRows() throws Exception {
    // Given: rows of two projects of the organization, one without a project, and a project of
    // another organization
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID billing = fixtures.project(organization, "billing");
    UUID shipping = fixtures.project(organization, "shipping");
    UUID foreignOrganization = fixtures.organization("Other", members(fixtures.user("x"), "owner"));
    UUID foreignProject = fixtures.project(foreignOrganization, "foreign");
    UUID wanted = insertAudit(organization, billing, owner.id(), 1);
    insertAudit(organization, shipping, owner.id(), 2);
    insertAudit(organization, null, owner.id(), 3);
    insertAudit(foreignOrganization, foreignProject, owner.id(), 4);
    String path = "/v1/console/organizations/" + organization + "/audit-events?projectId=";

    // When
    HttpResponse<String> own = http.get(path + billing, fixtures.token(owner));
    HttpResponse<String> foreign = http.get(path + foreignProject, fixtures.token(owner));

    // Then: the filter narrows the organization's rows; another organization's project matches
    // nothing
    OpenApiContract.expect(own, 200);
    JsonNode events = mapper.readTree(own.body()).path("events");
    assertThat(events).hasSize(1);
    assertThat(events.get(0).path("id").asString()).isEqualTo(wanted.toString());
    assertThat(events.get(0).path("projectId").asString()).isEqualTo(billing.toString());
    OpenApiContract.expect(foreign, 200);
    assertThat(mapper.readTree(foreign.body()).path("events")).isEmpty();
  }

  @Test
  void givenCursorOfOtherProjectFilterOrInvalidQuery_whenReadAudit_then400() throws Exception {
    // Given: a cursor issued for the unfiltered log
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "billing");
    for (int index = 0; index < 3; index++) {
      insertAudit(organization, null, owner.id(), index);
    }
    String token = fixtures.token(owner);
    String path = "/v1/console/organizations/" + organization + "/audit-events";
    String cursor =
        mapper.readTree(http.get(path + "?limit=1", token).body()).path("nextCursor").asString();

    // When: the cursor with a project filter, a malformed project and a zero limit
    List<HttpResponse<String>> responses =
        List.of(
            http.get(path + "?projectId=" + project + "&cursor=" + cursor, token),
            http.get(path + "?projectId=not-a-uuid", token),
            http.get(path + "?limit=0", token));

    // Then
    for (HttpResponse<String> response : responses) {
      OpenApiContract.expect(response, 400);
    }
    assertThat(mapper.readTree(responses.get(0).body()).path("detail").asString())
        .isEqualTo("Invalid cursor");
    assertThat(mapper.readTree(responses.get(1).body()).path("detail").asString())
        .isEqualTo("Request parameter 'projectId' has an invalid value");
  }

  @Test
  void givenOperatorAndDeletedUserActors_whenReadAudit_thenActorWithoutEmail() throws Exception {
    // Given: an operator row and a row of a user who was deleted (anonymised) since
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser former = fixtures.user("former");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    jdbc.update(
        "INSERT INTO organization_audit_events (id, organization_id, actor_type, action,"
            + " target_type, target_id, details, created_at) VALUES (?, ?, 'OPERATOR',"
            + " 'MEMBERSHIP_ADDED', 'MEMBERSHIP', ?, '{\"reason\":\"legacy-owner-assignment\"}',"
            + " now() - interval '2 hours')",
        UUID.randomUUID(),
        organization,
        owner.id());
    insertAudit(organization, null, former.id(), 1);
    jdbc.update(
        "UPDATE users SET status = 'DELETED', deletion_requested_at = now(), deleted_at = now(),"
            + " email = NULL, email_normalized = NULL, email_verified = FALSE, display_name = NULL"
            + " WHERE id = ?",
        former.id());

    // When
    HttpResponse<String> response =
        http.get(
            "/v1/console/organizations/" + organization + "/audit-events", fixtures.token(owner));

    // Then
    OpenApiContract.expect(response, 200);
    JsonNode events = mapper.readTree(response.body()).path("events");
    assertThat(events).hasSize(2);
    assertThat(events.get(0).path("actor").path("userId").asString())
        .isEqualTo(former.id().toString());
    assertThat(events.get(0).path("actor").path("email").isNull()).isTrue();
    assertThat(events.get(1).path("actor").path("type").asString()).isEqualTo("OPERATOR");
    assertThat(events.get(1).path("actor").path("userId").isNull()).isTrue();
    assertThat(events.get(1).path("details").path("reason").asString())
        .isEqualTo("legacy-owner-assignment");
  }

  // ==================== HELPERS ====================

  /** An audit row 60 - {@code index} minutes old: a larger index is newer. */
  private UUID insertAudit(UUID organization, UUID project, UUID actor, int index) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type,"
            + " actor_user_id, action, target_type, target_id, created_at) VALUES (?, ?, ?, 'USER',"
            + " ?, 'ORGANIZATION_RENAMED', 'ORGANIZATION', ?, now() - (60 - ?) * interval '1"
            + " minute')",
        id,
        organization,
        project,
        actor,
        organization,
        index);
    return id;
  }
}
