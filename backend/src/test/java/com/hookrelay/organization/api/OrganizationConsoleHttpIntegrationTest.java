package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.console.Permission;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The organization routes of the console over real HTTP ({@code docs/AUTH_PLAN.md} step A.3, J):
 * the application on a random port with the console enabled against {@link TestOidcProvider}, real
 * PostgreSQL. Creation, limits (also under concurrency), reads, renames, the verified-email rule,
 * 404 for anything the caller is not a member of, and {@code GET /v1/console/me}'s memberships. The
 * membership limit per user is 6 here, so both limits are reachable in a test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int MEMBERSHIP_LIMIT = 6;
  private static final String ORGANIZATIONS = "/v1/console/organizations";

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.memberships.max-per-user", () -> MEMBERSHIP_LIMIT);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private MeterRegistry meters;

  /** The real access service; one test deactivates an organization right after its check. */
  @MockitoSpyBean private ConsoleAccessService access;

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

  // ==================== CREATE ====================

  @Test
  void givenVerifiedUser_whenCreateOrganization_then201OwnerMembershipAndAuditRow()
      throws Exception {
    // Given
    ConsoleUser user = fixtures.user("creator");

    // When
    HttpResponse<String> response =
        http.send("POST", ORGANIZATIONS, fixtures.token(user), "{\"name\": \"  Acme Payments  \"}");

    // Then: 201 with the trimmed name, the caller as owner and the organization's path
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    OpenApiContract.expect(response, 201);
    JsonNode body = mapper.readTree(response.body());
    UUID organization = UUID.fromString(body.path("id").asString());
    assertThat(body.path("name").asString()).isEqualTo("Acme Payments");
    assertThat(body.path("role").asString()).isEqualTo("owner");
    assertThat(response.headers().firstValue("Location"))
        .hasValue("/v1/console/organizations/" + organization);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    // Then: one owner membership and exactly one audit row, both in the creation's transaction
    assertThat(fixtures.role(organization, user.id())).isEqualTo("owner");
    assertThat(
            jdbc.queryForObject(
                "SELECT created_by_user_id FROM organizations WHERE id = ?",
                UUID.class,
                organization))
        .isEqualTo(user.id());
    List<Map<String, Object>> audit = fixtures.auditRows(organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "ORGANIZATION_CREATED")
        .containsEntry("target_type", "ORGANIZATION")
        .containsEntry("target_id", organization)
        .containsEntry("actor_type", "USER")
        .containsEntry("actor_user_id", user.id())
        .containsEntry("details", "{}");
    assertThat(audit.getFirst().get("request_id")).isNotNull();
  }

  @Test
  void givenUnverifiedEmail_whenCreateOrganization_then403EmailNotVerified() throws Exception {
    // Given
    ConsoleUser user = fixtures.user("unverified", false);

    // When
    HttpResponse<String> response =
        http.send("POST", ORGANIZATIONS, fixtures.token(user), "{\"name\": \"Acme\"}");

    // Then
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "EmailNotVerified");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class)).isZero();
  }

  @Test
  void givenOwnerAtLimit_whenCreateOrganization_then409OrganizationLimitReached() throws Exception {
    // Given: the user owns five active organizations (the limit) and a deactivated one
    ConsoleUser owner = fixtures.user("owner");
    for (int index = 0; index < 5; index++) {
      fixtures.organization("owned " + index, members(owner, "owner"));
    }
    fixtures.deactivate(fixtures.organization("old", members(owner, "owner")));

    // When
    HttpResponse<String> response =
        http.send("POST", ORGANIZATIONS, fixtures.token(owner), "{\"name\": \"one more\"}");

    // Then: the deactivated organization does not count, the five active ones do
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "OrganizationLimitReached");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organizations", Integer.class))
        .isEqualTo(6);
  }

  @Test
  void givenMembershipLimitReached_whenCreateOrganization_then409MembershipLimitReached()
      throws Exception {
    // Given: a viewer of six organizations (the membership limit of this context), owner of none
    ConsoleUser viewer = fixtures.user("viewer");
    ConsoleUser owner = fixtures.user("owner");
    for (int index = 0; index < MEMBERSHIP_LIMIT; index++) {
      fixtures.organization("shared " + index, members(owner, "owner", viewer, "viewer"));
    }

    // When
    HttpResponse<String> response =
        http.send("POST", ORGANIZATIONS, fixtures.token(viewer), "{\"name\": \"mine\"}");

    // Then: the same problem type, with the membership detail
    OpenApiContract.expect(response, 409);
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString())
        .isEqualTo("urn:hookrelay:problem:organization-limit-reached");
    assertThat(problem.path("detail").asString()).isEqualTo("Membership limit reached");
  }

  @Test
  void givenConcurrentCreatesAtLimitMinusOne_whenCreated_thenExactlyOneSucceeds() throws Exception {
    // Given: four owned organizations, one below the limit, and one token for every racer
    ConsoleUser owner = fixtures.user("racer");
    for (int index = 0; index < 4; index++) {
      fixtures.organization("owned " + index, members(owner, "owner"));
    }
    String token = fixtures.token(owner);
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);

    // When: eight creations released together
    List<Integer> statuses =
        Races.race(
            8, () -> http.send("POST", ORGANIZATIONS, token, "{\"name\": \"race\"}").statusCode());

    // Then: the user row lock serialized them; exactly one got the fifth organization
    assertThat(statuses).containsOnlyOnce(201).hasSize(8);
    assertThat(statuses.stream().filter(status -> status == 409)).hasSize(7);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_memberships WHERE user_id = ? AND role ="
                    + " 'owner'",
                Integer.class,
                owner.id()))
        .isEqualTo(5);
  }

  static Stream<Arguments> invalidNames() {
    return Stream.of(
        Arguments.of("{}"),
        Arguments.of("{\"name\": null}"),
        Arguments.of("{\"name\": \"   \"}"),
        Arguments.of("{\"name\": \"" + "x".repeat(121) + "\"}"),
        Arguments.of("{\"name\": \"line\\nbreak\"}"),
        Arguments.of("{\"name\": \"tab\\tname\"}"),
        // display spoofing (PR #48 review, comment 19): a bidi override, an isolate, a zero-width
        // space, a private-use and an unassigned code point
        Arguments.of("{\"name\": \"Acme\\u202Egnp.exe\"}"),
        Arguments.of("{\"name\": \"\\u2066Acme\\u2069\"}"),
        Arguments.of("{\"name\": \"Ac\\u200Bme\"}"),
        Arguments.of("{\"name\": \"Acme \\uE000\"}"),
        Arguments.of("{\"name\": \"Acme \\u0378\"}"),
        Arguments.of("not json"));
  }

  @ParameterizedTest
  @MethodSource("invalidNames")
  void givenInvalidName_whenCreateOrRenameOrganization_then400AndNothingWritten(String body)
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> created = http.send("POST", ORGANIZATIONS, fixtures.token(owner), body);
    HttpResponse<String> renamed =
        http.send("PATCH", ORGANIZATIONS + "/" + organization, fixtures.token(owner), body);

    // Then: a fixed-sentence 400, nothing written
    OpenApiContract.expect(created, 400);
    OpenApiContract.expect(renamed, 400);
    for (HttpResponse<String> response : List.of(created, renamed)) {
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isIn(
              "name must be 1 to 120 characters without control characters",
              "Request body is not valid JSON");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  // ==================== READ ====================

  @Test
  void givenMember_whenListOrganizations_thenActiveOrganizationsByNameWithRole() throws Exception {
    // Given: memberships of three organizations, one of them deactivated, and another's
    ConsoleUser user = fixtures.user("member");
    ConsoleUser other = fixtures.user("other");
    UUID zeta = fixtures.organization("Zeta", members(user, "viewer"));
    UUID alpha = fixtures.organization("Alpha", members(user, "owner"));
    fixtures.deactivate(fixtures.organization("Gone", members(user, "admin")));
    fixtures.organization("Not mine", members(other, "owner"));

    // When
    HttpResponse<String> response = http.get(ORGANIZATIONS, fixtures.token(user));

    // Then
    OpenApiContract.expect(response, 200);
    JsonNode organizations = mapper.readTree(response.body()).path("organizations");
    assertThat(organizations).hasSize(2);
    assertThat(organizations.get(0).path("id").asString()).isEqualTo(alpha.toString());
    assertThat(organizations.get(0).path("role").asString()).isEqualTo("owner");
    assertThat(organizations.get(1).path("id").asString()).isEqualTo(zeta.toString());
    assertThat(organizations.get(1).path("role").asString()).isEqualTo("viewer");
  }

  @Test
  void givenMember_whenGetOrganization_then200WithCallersRole() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", viewer, "viewer"));

    // When
    HttpResponse<String> response =
        http.get(ORGANIZATIONS + "/" + organization, fixtures.token(viewer));

    // Then
    OpenApiContract.expect(response, 200);
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("name").asString()).isEqualTo("Acme");
    assertThat(body.path("role").asString()).isEqualTo("viewer");
  }

  @Test
  void givenNonMember_whenGetOrganization_then404() throws Exception {
    // Given: an organization the caller is not a member of, and an unknown ID
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser stranger = fixtures.user("stranger");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    double notFound = outcome("not_found");

    // When
    HttpResponse<String> foreign =
        http.get(ORGANIZATIONS + "/" + organization, fixtures.token(stranger));
    HttpResponse<String> unknown =
        http.get(ORGANIZATIONS + "/" + UUID.randomUUID(), fixtures.token(stranger));

    // Then: the same 404 for both, no existence oracle
    OpenApiContract.expect(foreign, 404);
    OpenApiContract.expectExample(foreign, "ConsoleNotFound");
    OpenApiContract.expect(unknown, 404);
    assertThat(mapper.readTree(foreign.body()).path("detail").asString())
        .isEqualTo(mapper.readTree(unknown.body()).path("detail").asString());
    assertThat(outcome("not_found")).isEqualTo(notFound + 2);
  }

  @Test
  void givenDeactivatedOrganization_whenGetOrganization_then404() throws Exception {
    // Given: the caller is still its owner
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    fixtures.deactivate(organization);

    // When
    HttpResponse<String> response =
        http.get(ORGANIZATIONS + "/" + organization, fixtures.token(owner));

    // Then
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Organization not found");
  }

  @Test
  void givenMalformedUuid_whenGetOrganization_then400() throws Exception {
    // Given
    ConsoleUser user = fixtures.user("user");

    // When
    HttpResponse<String> response = http.get(ORGANIZATIONS + "/not-a-uuid", fixtures.token(user));

    // Then
    OpenApiContract.expect(response, 400);
    OpenApiContract.expectExample(response, "ConsoleBadRequest");
  }

  static Stream<Operation> uuidRoutes() {
    return OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
        .filter(Operation::hasUuidPathParameter);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("uuidRoutes")
  void givenMalformedUuidPathVariable_whenCallingEveryOrganizationRoute_then400Documented(
      Operation operation) throws Exception {
    // Given: an owner of an organization with a second member and a project (step A.5's project
    // routes), and each UUID variable malformed in turn while the others are valid; the event type
    // of step A.6's subscription mirrors is not a UUID variable and stays valid
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser member = fixtures.user("member");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", member, "developer"));
    UUID project = fixtures.project(organization, "Acme project");
    Map<String, Integer> before = fixtures.rowCounts();

    for (String malformed :
        operation.pathParameters().stream().filter(operation::uuidPathParameter).toList()) {
      String path =
          operation.path(name -> {
            if (name.equals(malformed)) return "not-a-uuid";
            return switch (name) {
              case "organizationId" -> organization.toString();
              case "projectId" -> project.toString();
              case "eventType" -> "order.created";
              default -> member.id().toString();
            };
          });

      // When
      HttpResponse<String> response =
          http.send(
              operation.httpMethod(),
              path,
              fixtures.token(owner),
              ContractRequests.body(operation));

      // Then: the documented 400 naming the parameter, nothing changed
      OpenApiContract.expect(response, 400);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isEqualTo("Request parameter '" + malformed + "' has an invalid value");
      if (malformed.equals("organizationId")) {
        OpenApiContract.expectExample(response, "ConsoleBadRequest");
      }
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenUnverifiedEmail_whenCallingOrganizationRoutes_then403EmailNotVerified()
      throws Exception {
    // Given: an owner whose email is not verified (yet)
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    String token = fixtures.token(owner);
    String path = ORGANIZATIONS + "/" + organization;

    // When / Then: the routes documented with EmailNotVerified
    for (HttpResponse<String> response :
        List.of(
            http.get(ORGANIZATIONS, token),
            http.get(path, token),
            http.get(path + "/members", token))) {
      OpenApiContract.expect(response, 403);
      OpenApiContract.expectExample(response, "EmailNotVerified");
    }
    // Then: routes whose 403 is documented as ConsoleForbidden answer the email problem as well
    for (HttpResponse<String> response :
        List.of(
            http.send("PATCH", path, token, "{\"name\": \"x\"}"),
            http.get(path + "/audit-events", token),
            http.send("PATCH", path + "/members/" + owner.id(), token, "{\"role\": \"viewer\"}"),
            http.delete(path + "/members/" + owner.id(), token))) {
      assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:email-not-verified");
    }
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  // ==================== RENAME ====================

  @Test
  void givenViewer_whenRenameOrganization_then403InsufficientRole() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", viewer, "viewer"));
    double forbidden = outcome("forbidden");

    // When
    HttpResponse<String> response =
        http.send(
            "PATCH",
            ORGANIZATIONS + "/" + organization,
            fixtures.token(viewer),
            "{\"name\": \"x\"}");

    // Then
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(name(organization)).isEqualTo("Acme");
    assertThat(fixtures.auditRows(organization)).isEmpty();
    assertThat(outcome("forbidden")).isEqualTo(forbidden + 1);
  }

  @Test
  void givenAdmin_whenRenameOrganization_then200AndAuditRow() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", admin, "admin"));

    // When
    HttpResponse<String> response =
        http.send(
            "PATCH",
            ORGANIZATIONS + "/" + organization,
            fixtures.token(admin),
            "{\"name\": \"Acme Payments\"}");

    // Then: renamed, and exactly one audit row whose details hold no name
    OpenApiContract.expect(response, 200);
    assertThat(mapper.readTree(response.body()).path("role").asString()).isEqualTo("admin");
    assertThat(name(organization)).isEqualTo("Acme Payments");
    List<Map<String, Object>> audit = fixtures.auditRows(organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "ORGANIZATION_RENAMED")
        .containsEntry("actor_user_id", admin.id())
        .containsEntry("details", "{}");
    assertThat(
            jdbc.queryForObject(
                "SELECT updated_at IS NOT NULL FROM organizations WHERE id = ?",
                Boolean.class,
                organization))
        .isTrue();
  }

  @Test
  void givenSameName_whenRenameOrganization_then200WithoutAuditRow() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));

    // When
    HttpResponse<String> response =
        http.send(
            "PATCH",
            ORGANIZATIONS + "/" + organization,
            fixtures.token(owner),
            "{\"name\": \"Acme\"}");

    // Then
    OpenApiContract.expect(response, 200);
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  @Test
  void
      givenOrganizationDeactivatedAfterAuthorization_whenRenameOrganization_then404AndNothingChanged()
          throws Exception {
    // Given: an admin whose permission check passes, after which the organization is deactivated
    // in a separate, committed transaction, before the rename's own transaction starts
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", admin, "admin"));
    String token = fixtures.token(admin);
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Mockito.doAnswer(
            invocation -> {
              Object granted = invocation.callRealMethod();
              fixtures.deactivate(organization);
              return granted;
            })
        .when(access)
        .authorizeOrganization(admin.id(), organization, Permission.ORG_UPDATE);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("PATCH", ORGANIZATIONS + "/" + organization, token, "{\"name\": \"Renamed\"}");

    // Then: the rename's first lock re-checks deactivated_at IS NULL, so it is a 404 and nothing
    // changed (no rename, no audit row)
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Organization not found");
    assertThat(name(organization)).isEqualTo("Acme");
    assertThat(fixtures.auditRows(organization)).isEmpty();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    Mockito.verify(access).authorizeOrganization(admin.id(), organization, Permission.ORG_UPDATE);
  }

  @Test
  void givenBodyWithForeignOrganizationId_whenRenameOrganization_thenPathOrganizationRenamedOnly()
      throws Exception {
    // Given: the caller owns two organizations; the body names the other one (and a project)
    ConsoleUser owner = fixtures.user("owner");
    UUID path = fixtures.organization("Path", members(owner, "owner"));
    UUID other = fixtures.organization("Other", members(owner, "owner"));
    UUID foreignProject = fixtures.project(other, "foreign");

    // When
    HttpResponse<String> response =
        http.send(
            "PATCH",
            ORGANIZATIONS + "/" + path,
            fixtures.token(owner),
            "{\"name\": \"Renamed\", \"organizationId\": \""
                + other
                + "\", \"projectId\": \""
                + foreignProject
                + "\", \"id\": \""
                + other
                + "\"}");

    // Then: unknown properties are ignored (as on the machine API); only the path's organization
    // changed, and its audit row names no project
    OpenApiContract.expect(response, 200);
    assertThat(mapper.readTree(response.body()).path("id").asString()).isEqualTo(path.toString());
    assertThat(name(path)).isEqualTo("Renamed");
    assertThat(name(other)).isEqualTo("Other");
    assertThat(fixtures.auditRows(other)).isEmpty();
    assertThat(fixtures.auditRows(path)).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_audit_events WHERE project_id IS NOT NULL",
                Integer.class))
        .isZero();
  }

  // ==================== GET /v1/console/me ====================

  @Test
  void givenMeWithMemberships_whenGetMe_thenDeactivatedOrganizationsExcluded() throws Exception {
    // Given
    ConsoleUser user = fixtures.user("me");
    UUID beta = fixtures.organization("Beta", members(user, "developer"));
    UUID alpha = fixtures.organization("Alpha", members(user, "admin"));
    fixtures.deactivate(fixtures.organization("Archived", members(user, "owner")));

    // When
    HttpResponse<String> response = http.get("/v1/console/me", fixtures.token(user));

    // Then: active memberships by organization name, with the role
    OpenApiContract.expect(response, 200);
    JsonNode memberships = mapper.readTree(response.body()).path("memberships");
    assertThat(memberships).hasSize(2);
    assertThat(memberships.get(0).path("organizationId").asString()).isEqualTo(alpha.toString());
    assertThat(memberships.get(0).path("organizationName").asString()).isEqualTo("Alpha");
    assertThat(memberships.get(0).path("role").asString()).isEqualTo("admin");
    assertThat(memberships.get(1).path("organizationId").asString()).isEqualTo(beta.toString());
    assertThat(memberships.get(1).path("role").asString()).isEqualTo("developer");
  }

  @Test
  void givenNoMemberships_whenGetMe_thenEmptyMemberships() throws Exception {
    // Given
    ConsoleUser user = fixtures.user("loner");

    // When
    HttpResponse<String> response = http.get("/v1/console/me", fixtures.token(user));

    // Then
    OpenApiContract.expect(response, 200);
    JsonNode memberships = mapper.readTree(response.body()).path("memberships");
    assertThat(memberships.isArray()).isTrue();
    assertThat(memberships).isEmpty();
  }

  // ==================== HELPERS ====================

  private String name(UUID organization) {
    return jdbc.queryForObject(
        "SELECT name FROM organizations WHERE id = ?", String.class, organization);
  }

  private double outcome(String outcome) {
    return meters.get("hookrelay.console.requests").tag("outcome", outcome).counter().count();
  }
}
