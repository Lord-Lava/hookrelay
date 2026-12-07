package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The member routes of the console over real HTTP ({@code docs/AUTH_PLAN.md} step A.3, H.2, H.3,
 * J): the rank rule for another member, the self rule, the last-owner rule (also under
 * concurrency), the audit row of every change, and the keyset member list with its bound cursor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MemberConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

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

  // ==================== RANK RULE: ANOTHER MEMBER ====================

  @Test
  void givenAdmin_whenPromoteDeveloperToOwner_then403() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.admin, team.developer, "owner");

    // Then: granting owner is an owner-only action
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(fixtures.role(team.organization, team.developer.id())).isEqualTo("developer");
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
  }

  @Test
  void givenAdmin_whenChangeAdminToViewer_then403() throws Exception {
    // Given: a second admin
    Team team = team();
    ConsoleUser otherAdmin = fixtures.user("admin2");
    addMember(team.organization, otherAdmin, "admin");

    // When
    HttpResponse<String> response = changeRole(team.admin, otherAdmin, "viewer");

    // Then: an admin manages only developers and viewers
    OpenApiContract.expect(response, 403);
    assertThat(fixtures.role(team.organization, otherAdmin.id())).isEqualTo("admin");
  }

  @Test
  void givenAdmin_whenChangeDeveloperToViewer_then200() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.admin, team.developer, "viewer");

    // Then: changed, with one audit row naming both roles
    OpenApiContract.expect(response, 200);
    JsonNode member = mapper.readTree(response.body());
    assertThat(member.path("userId").asString()).isEqualTo(team.developer.id().toString());
    assertThat(member.path("role").asString()).isEqualTo("viewer");
    assertThat(member.path("email").asString()).isEqualTo(team.developer.email());
    assertThat(fixtures.role(team.organization, team.developer.id())).isEqualTo("viewer");
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "MEMBERSHIP_ROLE_CHANGED")
        .containsEntry("target_type", "MEMBERSHIP")
        .containsEntry("target_id", team.developer.id())
        .containsEntry("actor_user_id", team.admin.id())
        .containsEntry("details", "{\"to\": \"viewer\", \"from\": \"developer\"}");
  }

  @Test
  void givenOwner_whenPromoteAdminToOwner_then200() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.owner, team.admin, "owner");

    // Then
    OpenApiContract.expect(response, 200);
    assertThat(fixtures.role(team.organization, team.admin.id())).isEqualTo("owner");
    assertThat(fixtures.auditRows(team.organization)).hasSize(1);
  }

  @Test
  void givenDeveloper_whenRemoveOtherMember_then403InsufficientRole() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = remove(team.developer, team.viewer);

    // Then
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(fixtures.role(team.organization, team.viewer.id())).isEqualTo("viewer");
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
  }

  @Test
  void givenOwner_whenRemoveAdmin_then204AndMembershipRemovedAudit() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = remove(team.owner, team.admin);

    // Then
    OpenApiContract.expect(response, 204);
    assertThat(fixtures.role(team.organization, team.admin.id())).isNull();
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "MEMBERSHIP_REMOVED")
        .containsEntry("target_id", team.admin.id())
        .containsEntry("actor_user_id", team.owner.id())
        .containsEntry("details", "{\"role\": \"admin\"}");
  }

  // ==================== SELF RULE ====================

  @Test
  void givenAdmin_whenDemoteSelfToDeveloper_then200() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.admin, team.admin, "developer");

    // Then: lowering one's own role needs no MEMBER_MANAGE for the new role
    OpenApiContract.expect(response, 200);
    assertThat(fixtures.role(team.organization, team.admin.id())).isEqualTo("developer");
    assertThat(fixtures.auditRows(team.organization)).hasSize(1);
  }

  @Test
  void givenDeveloper_whenPromoteSelfToAdmin_then403() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.developer, team.developer, "admin");

    // Then: raising one's own role is always refused
    OpenApiContract.expect(response, 403);
    assertThat(fixtures.role(team.organization, team.developer.id())).isEqualTo("developer");
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
  }

  @Test
  void givenSameRole_whenChangeRole_then200WithoutAuditRow() throws Exception {
    // Given
    Team team = team();

    // When: the owner keeps another member's role, and a viewer keeps its own
    HttpResponse<String> other = changeRole(team.owner, team.developer, "developer");
    HttpResponse<String> self = changeRole(team.viewer, team.viewer, "viewer");

    // Then: both a 200 no-op, nothing written
    OpenApiContract.expect(other, 200);
    OpenApiContract.expect(self, 200);
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_memberships WHERE organization_id = ? AND"
                    + " updated_at > created_at",
                Integer.class,
                team.organization))
        .isZero();
  }

  @Test
  void givenSoleOwner_whenDemoteSelf_then409LastOwner() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = changeRole(team.owner, team.owner, "admin");

    // Then
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "LastOwnerConflict");
    assertThat(fixtures.role(team.organization, team.owner.id())).isEqualTo("owner");
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
  }

  @Test
  void givenSoleOwner_whenLeave_then409LastOwner() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = remove(team.owner, team.owner);

    // Then
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "LastOwnerConflict");
    assertThat(fixtures.role(team.organization, team.owner.id())).isEqualTo("owner");
  }

  @Test
  void givenDeveloper_whenLeave_then204AndMembershipLeftAudit() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = remove(team.developer, team.developer);

    // Then: leaving needs only the membership
    OpenApiContract.expect(response, 204);
    assertThat(fixtures.role(team.organization, team.developer.id())).isNull();
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "MEMBERSHIP_LEFT")
        .containsEntry("target_id", team.developer.id())
        .containsEntry("actor_user_id", team.developer.id())
        .containsEntry("details", "{\"role\": \"developer\"}");
  }

  @Test
  void givenViewer_whenLeave_then204() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response = remove(team.viewer, team.viewer);

    // Then
    OpenApiContract.expect(response, 204);
    assertThat(fixtures.role(team.organization, team.viewer.id())).isNull();
    assertThat(fixtures.auditRows(team.organization)).hasSize(1);
  }

  @Test
  void givenOwner_whenTransferOwnershipThenLowerOwnRole_thenOtherMemberIsSoleOwner()
      throws Exception {
    // Given
    Team team = team();

    // When: promote the admin to owner, then the old owner lowers its own role
    HttpResponse<String> promoted = changeRole(team.owner, team.admin, "owner");
    HttpResponse<String> lowered = changeRole(team.owner, team.owner, "admin");

    // Then
    OpenApiContract.expect(promoted, 200);
    OpenApiContract.expect(lowered, 200);
    assertThat(fixtures.role(team.organization, team.admin.id())).isEqualTo("owner");
    assertThat(fixtures.role(team.organization, team.owner.id())).isEqualTo("admin");
    assertThat(fixtures.auditRows(team.organization)).hasSize(2);
  }

  @Test
  void givenTwoOwners_whenBothLowerTheirRoleConcurrently_thenExactlyOneSucceedsAndOneOwnerKept()
      throws Exception {
    // Given: two owners and ten rounds of both demoting themselves at the same moment
    for (int round = 0; round < 10; round++) {
      ConsoleUser first = fixtures.user("first");
      ConsoleUser second = fixtures.user("second");
      UUID organization =
          fixtures.organization("Race " + round, members(first, "owner", second, "owner"));
      List<String> tokens = List.of(fixtures.token(first), fixtures.token(second));
      List<ConsoleUser> owners = List.of(first, second);
      AtomicInteger next = new AtomicInteger();

      // When
      List<Integer> statuses =
          Races.race(
              2,
              () -> {
                int index = next.getAndIncrement();
                return http.send(
                        "PATCH",
                        "/v1/console/organizations/"
                            + organization
                            + "/members/"
                            + owners.get(index).id(),
                        tokens.get(index),
                        "{\"role\": \"admin\"}")
                    .statusCode();
              });

      // Then: the organization lock serialized them; the second saw one owner left
      assertThat(statuses).as("round %s", round).containsExactlyInAnyOrder(200, 409);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM organization_memberships WHERE organization_id = ? AND"
                      + " role = 'owner'",
                  Integer.class,
                  organization))
          .isEqualTo(1);
      assertThat(fixtures.auditRows(organization)).hasSize(1);
    }
  }

  // ==================== VALIDATION AND NOT FOUND ====================

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"role\": \"Owner\"}", "{\"role\": \"superuser\"}", "[]"})
  void givenInvalidRole_whenChangeRole_then400(String body) throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response =
        http.send(
            "PATCH",
            memberPath(team.organization, team.developer),
            fixtures.token(team.owner),
            body);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(fixtures.role(team.organization, team.developer.id())).isEqualTo("developer");
  }

  @Test
  void givenUnknownMember_whenChangeOrRemove_then404MemberNotFound() throws Exception {
    // Given: a user who is not a member of the organization
    Team team = team();
    ConsoleUser outsider = fixtures.user("outsider");

    // When
    HttpResponse<String> changed = changeRole(team.owner, outsider, "viewer");
    HttpResponse<String> removed = remove(team.owner, outsider);

    // Then: a 404 naming the member, not an idempotent 204
    for (HttpResponse<String> response : List.of(changed, removed)) {
      OpenApiContract.expect(response, 404);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isEqualTo("Member not found");
    }
    assertThat(fixtures.auditRows(team.organization)).isEmpty();
  }

  // ==================== MEMBER LIST ====================

  @Test
  void givenMembersPage_whenCursorFollowed_thenAllMembersOnceInOrder() throws Exception {
    // Given: seven members, joined in order
    ConsoleUser owner = fixtures.user("owner");
    Map<ConsoleUser, String> all = new LinkedHashMap<>();
    all.put(owner, "owner");
    for (int index = 0; index < 6; index++) {
      all.put(fixtures.user("member" + index), index % 2 == 0 ? "developer" : "viewer");
    }
    UUID organization = fixtures.organization("Acme", all);
    String token = fixtures.token(owner);

    // When: pages of three
    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      HttpResponse<String> response =
          http.get(
              "/v1/console/organizations/"
                  + organization
                  + "/members?limit=3"
                  + (cursor == null ? "" : "&cursor=" + cursor),
              token);
      OpenApiContract.expect(response, 200);
      JsonNode page = mapper.readTree(response.body());
      page.path("members").forEach(member -> seen.add(member.path("userId").asString()));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
      pages++;
    } while (cursor != null);

    // Then: every member exactly once, by joinedAt; the last page carries a null cursor
    assertThat(pages).isEqualTo(3);
    assertThat(seen)
        .containsExactlyElementsOf(
            all.keySet().stream().map(user -> user.id().toString()).toList());
  }

  @Test
  void givenCursorOfOtherOrganization_whenUsed_then400InvalidCursor() throws Exception {
    // Given: the caller owns two organizations of four members each; a cursor of the first
    ConsoleUser owner = fixtures.user("owner");
    UUID first = fixtures.organization("First", fourMembers(owner));
    UUID second = fixtures.organization("Second", fourMembers(owner));
    String token = fixtures.token(owner);
    HttpResponse<String> page =
        http.get("/v1/console/organizations/" + first + "/members?limit=2", token);
    String cursor = mapper.readTree(page.body()).path("nextCursor").asString();
    assertThat(cursor).isNotBlank();

    // When: the first organization's cursor on the second, and a tampered or oversized limit
    HttpResponse<String> foreign =
        http.get("/v1/console/organizations/" + second + "/members?cursor=" + cursor, token);
    HttpResponse<String> tampered =
        http.get("/v1/console/organizations/" + first + "/members?cursor=" + cursor + "x", token);
    HttpResponse<String> limit =
        http.get("/v1/console/organizations/" + first + "/members?limit=101", token);

    // Then
    for (HttpResponse<String> response : List.of(foreign, tampered)) {
      OpenApiContract.expect(response, 400);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isEqualTo("Invalid cursor");
    }
    OpenApiContract.expect(limit, 400);
    assertThat(mapper.readTree(limit.body()).path("detail").asString())
        .isEqualTo("limit must be between 1 and 100");
  }

  // ==================== HELPERS ====================

  /** An organization with one member of each role. */
  private record Team(
      UUID organization,
      ConsoleUser owner,
      ConsoleUser admin,
      ConsoleUser developer,
      ConsoleUser viewer) {}

  private Team team() {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    ConsoleUser developer = fixtures.user("developer");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization =
        fixtures.organization(
            "Team",
            members(owner, "owner", admin, "admin", developer, "developer", viewer, "viewer"));
    return new Team(organization, owner, admin, developer, viewer);
  }

  private Map<ConsoleUser, String> fourMembers(ConsoleUser owner) {
    return members(
        owner,
        "owner",
        fixtures.user("a"),
        "viewer",
        fixtures.user("b"),
        "viewer",
        fixtures.user("c"),
        "viewer");
  }

  private void addMember(UUID organization, ConsoleUser user, String role) {
    jdbc.update(
        "INSERT INTO organization_memberships (organization_id, user_id, role) VALUES (?, ?, ?)",
        organization,
        user.id(),
        role);
  }

  private static String memberPath(UUID organization, ConsoleUser member) {
    return "/v1/console/organizations/" + organization + "/members/" + member.id();
  }

  private HttpResponse<String> changeRole(ConsoleUser actor, ConsoleUser target, String role)
      throws Exception {
    UUID organization = organizationOf(actor);
    return http.send(
        "PATCH",
        memberPath(organization, target),
        fixtures.token(actor),
        "{\"role\": \"" + role + "\"}");
  }

  private HttpResponse<String> remove(ConsoleUser actor, ConsoleUser target) throws Exception {
    return http.delete(memberPath(organizationOf(actor), target), fixtures.token(actor));
  }

  /** The one organization the actor belongs to in these tests. */
  private UUID organizationOf(ConsoleUser actor) {
    return jdbc.queryForObject(
        "SELECT organization_id FROM organization_memberships WHERE user_id = ?",
        UUID.class,
        actor.id());
  }
}
