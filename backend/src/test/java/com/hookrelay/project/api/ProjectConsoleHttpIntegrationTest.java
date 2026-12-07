package com.hookrelay.project.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.console.Permission;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
 * The project routes of the console over real HTTP ({@code docs/AUTH_PLAN.md} step A.5, J): the
 * application on a random port with the console enabled against {@link TestOidcProvider}, real
 * PostgreSQL. Creation with its audit row, the name's uniqueness per environment, the limit (also
 * under concurrency), reads, renames, the verified-email rule, a deactivation between the
 * permission check and the change, and 404 for any project the caller is not a member of. The
 * project limit per organization is {@value #PROJECT_LIMIT} here, so it is reachable in a test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProjectConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int PROJECT_LIMIT = 3;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.projects.max-per-organization", () -> PROJECT_LIMIT);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;

  /** The real access service; two tests deactivate the organization right after its check. */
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

  /** An organization with an owner, an admin, a developer and a viewer. */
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
            "Acme",
            members(owner, "owner", admin, "admin", developer, "developer", viewer, "viewer"));
    return new Team(organization, owner, admin, developer, viewer);
  }

  // ==================== CREATE ====================

  @Test
  void givenAdmin_whenCreateProject_then201AndAuditRow() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response =
        create(team.admin(), team.organization(), "  Payments  ", "staging");

    // Then: 201 with the trimmed name, the organization and the project's path
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    OpenApiContract.expect(response, 201);
    JsonNode body = mapper.readTree(response.body());
    UUID project = UUID.fromString(body.path("id").asString());
    assertThat(body.path("organizationId").asString()).isEqualTo(team.organization().toString());
    assertThat(body.path("name").asString()).isEqualTo("Payments");
    assertThat(body.path("environment").asString()).isEqualTo("staging");
    assertThat(response.headers().firstValue("Location"))
        .hasValue("/v1/console/projects/" + project);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    // Then: stored with its creator, and one audit row naming the project
    assertThat(
            jdbc.queryForMap(
                "SELECT organization_id, name, environment, created_by_user_id FROM projects"
                    + " WHERE id = ?",
                project))
        .containsEntry("organization_id", team.organization())
        .containsEntry("name", "Payments")
        .containsEntry("environment", "staging")
        .containsEntry("created_by_user_id", team.admin().id());
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "PROJECT_CREATED");
          assertThat(row).containsEntry("target_type", "PROJECT");
          assertThat(row).containsEntry("target_id", project);
          assertThat(row).containsEntry("actor_type", "USER");
          assertThat(row).containsEntry("actor_user_id", team.admin().id());
          assertThat(row).containsEntry("details", "{}");
        });
    assertThat(
            jdbc.queryForObject(
                "SELECT project_id FROM organization_audit_events WHERE organization_id = ?",
                UUID.class,
                team.organization()))
        .isEqualTo(project);
  }

  @Test
  void givenDuplicateNameAndEnvironment_whenCreateProject_then409() throws Exception {
    // Given: a project named Payments in production
    Team team = team();
    fixtures.project(team.organization(), "Payments", "production");
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> duplicate =
        create(team.owner(), team.organization(), "Payments", "production");

    // Then: the documented conflict, not echoing the name; nothing written
    OpenApiContract.expect(duplicate, 409);
    OpenApiContract.expectExample(duplicate, "ProjectConflict");
    assertThat(duplicate.body()).doesNotContain("Payments");
    assertThat(fixtures.rowCounts()).isEqualTo(before);

    // When: the same name in another environment
    HttpResponse<String> staging = create(team.owner(), team.organization(), "Payments", "staging");

    // Then: the name is unique per environment only
    OpenApiContract.expect(staging, 201);
  }

  @Test
  void givenOrganizationAtProjectLimit_whenCreateProject_then409ProjectLimitReached()
      throws Exception {
    // Given: the organization holds the most projects allowed here
    Team team = team();
    for (int index = 0; index < PROJECT_LIMIT; index++) {
      fixtures.project(team.organization(), "Project " + index);
    }
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        create(team.owner(), team.organization(), "One too many", "development");

    // Then
    OpenApiContract.expect(response, 409);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project limit reached");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenConcurrentCreatesAtLimitMinusOne_whenCreateProject_thenExactlyOneSucceeds()
      throws Exception {
    // Given: one project below the limit, and six creations of distinct names released together
    Team team = team();
    for (int index = 0; index < PROJECT_LIMIT - 1; index++) {
      fixtures.project(team.organization(), "Project " + index);
    }
    String token = fixtures.token(team.owner());
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);

    // When
    List<Integer> statuses =
        Races.race(
            6,
            () ->
                http.send(
                        "POST",
                        projectsPath(team.organization()),
                        token,
                        "{\"name\": \"Raced "
                            + UUID.randomUUID()
                            + "\","
                            + " \"environment\": \"development\"}")
                    .statusCode());

    // Then: the organization's row lock serializes them, so the limit holds
    assertThat(statuses).hasSize(6).containsOnlyOnce(201);
    assertThat(statuses.stream().filter(status -> status == 409)).hasSize(5);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM projects WHERE organization_id = ?",
                Integer.class,
                team.organization()))
        .isEqualTo(PROJECT_LIMIT);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"environment\": \"staging\"}",
        "{\"name\": \"   \", \"environment\": \"staging\"}",
        "{\"name\": \"tab\\tname\", \"environment\": \"staging\"}",
        "{\"name\": \"Payments\"}",
        "{\"name\": \"Payments\", \"environment\": \"Staging\"}",
        "{\"name\": \"Payments\", \"environment\": \"qa\"}",
        "not json"
      })
  void givenInvalidNameOrEnvironment_whenCreateProject_then400AndNothingWritten(String body)
      throws Exception {
    // Given
    Team team = team();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("POST", projectsPath(team.organization()), fixtures.token(team.owner()), body);

    // Then: a fixed detail that does not echo the input
    OpenApiContract.expect(response, 400);
    assertThat(response.body()).doesNotContain("tab").doesNotContain("qa\"");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenNameOf121Characters_whenCreateOrRenameProject_then400() throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments");
    String tooLong = "p".repeat(121);

    // When
    HttpResponse<String> created = create(team.owner(), team.organization(), tooLong, "staging");
    HttpResponse<String> renamed = rename(team.owner(), project, tooLong);
    HttpResponse<String> longest =
        create(team.owner(), team.organization(), "p".repeat(120), "staging");

    // Then
    for (HttpResponse<String> response : List.of(created, renamed)) {
      OpenApiContract.expect(response, 400);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isEqualTo("name must be 1 to 120 characters without control characters");
    }
    OpenApiContract.expect(longest, 201);
  }

  @ParameterizedTest
  @ValueSource(strings = {"developer", "viewer"})
  void givenDeveloperOrViewer_whenCreateProject_then403InsufficientRole(String role)
      throws Exception {
    // Given
    Team team = team();
    ConsoleUser caller = role.equals("developer") ? team.developer() : team.viewer();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        create(caller, team.organization(), "Not allowed", "development");

    // Then: PROJECT_MANAGE is an owner and admin permission
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenOrganizationDeactivatedAfterAuthorization_whenCreateProject_then404AndNothingWritten()
      throws Exception {
    // Given: an owner whose permission check passes, after which the organization is deactivated
    // in a separate, committed transaction, before the creation's transaction starts
    Team team = team();
    String token = fixtures.token(team.owner());
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Mockito.doAnswer(
            invocation -> {
              Object granted = invocation.callRealMethod();
              fixtures.deactivate(team.organization());
              return granted;
            })
        .when(access)
        .authorizeOrganization(team.owner().id(), team.organization(), Permission.PROJECT_MANAGE);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send(
            "POST",
            projectsPath(team.organization()),
            token,
            "{\"name\": \"Late\", \"environment\": \"development\"}");

    // Then: the creation's first lock re-checks deactivated_at IS NULL
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Organization not found");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenBodyWithForeignOrganizationId_whenCreateProject_thenPathOrganizationUsed()
      throws Exception {
    // Given: the caller owns two organizations; the body names the other one
    ConsoleUser owner = fixtures.user("owner");
    UUID path = fixtures.organization("Path", members(owner, "owner"));
    UUID other = fixtures.organization("Other", members(owner, "owner"));

    // When
    HttpResponse<String> response =
        http.send(
            "POST",
            projectsPath(path),
            fixtures.token(owner),
            "{\"name\": \"Payments\", \"environment\": \"staging\", \"organizationId\": \""
                + other
                + "\"}");

    // Then: an organization comes only from the path
    OpenApiContract.expect(response, 201);
    assertThat(mapper.readTree(response.body()).path("organizationId").asString())
        .isEqualTo(path.toString());
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM projects WHERE organization_id = ?", Integer.class, other))
        .isZero();
  }

  // ==================== READ ====================

  @Test
  void givenMember_whenListProjects_thenOrganizationsProjectsByName() throws Exception {
    // Given: three projects of the organization and one of another organization
    Team team = team();
    UUID zeta = fixtures.project(team.organization(), "Zeta", "production");
    UUID alphaStaging = fixtures.project(team.organization(), "Alpha", "staging");
    UUID alphaDevelopment = fixtures.project(team.organization(), "Alpha", "development");
    ConsoleUser stranger = fixtures.user("stranger");
    fixtures.project(fixtures.organization("Foreign", members(stranger, "owner")), "Foreign");

    // When: a viewer lists them
    HttpResponse<String> response =
        http.get(projectsPath(team.organization()), fixtures.token(team.viewer()));

    // Then: the organization's projects only, by name, then environment
    OpenApiContract.expect(response, 200);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode projects = mapper.readTree(response.body()).path("projects");
    assertThat(projects.size()).isEqualTo(3);
    assertThat(projects.get(0).path("id").asString()).isEqualTo(alphaDevelopment.toString());
    assertThat(projects.get(1).path("id").asString()).isEqualTo(alphaStaging.toString());
    assertThat(projects.get(2).path("id").asString()).isEqualTo(zeta.toString());
    assertThat(response.body()).doesNotContain("Foreign");
  }

  @Test
  void givenMember_whenGetProject_then200() throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments", "production");

    // When
    HttpResponse<String> response = http.get(projectPath(project), fixtures.token(team.viewer()));

    // Then
    OpenApiContract.expect(response, 200);
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("id").asString()).isEqualTo(project.toString());
    assertThat(body.path("organizationId").asString()).isEqualTo(team.organization().toString());
    assertThat(body.path("name").asString()).isEqualTo("Payments");
    assertThat(body.path("environment").asString()).isEqualTo("production");
    assertThat(body.propertyNames())
        .containsExactlyInAnyOrder("id", "organizationId", "name", "environment", "createdAt");
  }

  @Test
  void givenProjectOfOtherOrganization_whenGetProject_then404() throws Exception {
    // Given: the caller owns an organization; another organization has a project
    ConsoleUser caller = fixtures.user("caller");
    fixtures.organization("Own", members(caller, "owner"));
    ConsoleUser stranger = fixtures.user("stranger");
    UUID foreign =
        fixtures.project(
            fixtures.organization("Foreign", members(stranger, "owner")), "Secret project");

    // When
    HttpResponse<String> response = http.get(projectPath(foreign), fixtures.token(caller));

    // Then: 404 exactly like an unknown ID; nothing of the project is disclosed
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project not found");
    assertThat(response.body()).doesNotContain("Secret project");
    HttpResponse<String> unknown = http.get(projectPath(UUID.randomUUID()), fixtures.token(caller));
    assertThat(mapper.readTree(unknown.body()).path("detail").asString())
        .isEqualTo("Project not found");
  }

  @Test
  void givenProjectOfDeactivatedOrganization_whenGetProject_then404() throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments");
    fixtures.deactivate(team.organization());

    // When
    HttpResponse<String> response = http.get(projectPath(project), fixtures.token(team.owner()));

    // Then
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project not found");
  }

  // ==================== RENAME ====================

  @Test
  void givenAdmin_whenRenameProject_then200AndAuditRow() throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments", "production");

    // When: the body also names another environment, which is ignored
    HttpResponse<String> response =
        http.send(
            "PATCH",
            projectPath(project),
            fixtures.token(team.admin()),
            "{\"name\": \" Billing \", \"environment\": \"staging\"}");

    // Then: the new name, the same environment, one audit row
    OpenApiContract.expect(response, 200);
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("name").asString()).isEqualTo("Billing");
    assertThat(body.path("environment").asString()).isEqualTo("production");
    assertThat(
            jdbc.queryForMap(
                "SELECT name, environment, updated_at IS NOT NULL AS updated FROM projects"
                    + " WHERE id = ?",
                project))
        .containsEntry("name", "Billing")
        .containsEntry("environment", "production")
        .containsEntry("updated", true);
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "PROJECT_RENAMED");
          assertThat(row).containsEntry("target_id", project);
          assertThat(row).containsEntry("actor_user_id", team.admin().id());
          assertThat(row).containsEntry("details", "{}");
        });
  }

  @Test
  void givenSameName_whenRenameProject_then200WithoutChangeOrAuditRow() throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments");

    // When
    HttpResponse<String> response = rename(team.owner(), project, "Payments");

    // Then
    OpenApiContract.expect(response, 200);
    assertThat(
            jdbc.queryForObject(
                "SELECT updated_at IS NULL FROM projects WHERE id = ?", Boolean.class, project))
        .isTrue();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenNameTakenInEnvironment_whenRenameProject_then409AndUnchanged() throws Exception {
    // Given: two development projects
    Team team = team();
    fixtures.project(team.organization(), "Billing", "development");
    UUID project = fixtures.project(team.organization(), "Payments", "development");

    // When
    HttpResponse<String> response = rename(team.owner(), project, "Billing");

    // Then: the unique index decides; the project keeps its name; no audit row
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "ProjectConflict");
    assertThat(jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, project))
        .isEqualTo("Payments");
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"developer", "viewer"})
  void givenDeveloperOrViewer_whenRenameProject_then403AndUnchanged(String role) throws Exception {
    // Given
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments");
    ConsoleUser caller = role.equals("developer") ? team.developer() : team.viewer();

    // When
    HttpResponse<String> response = rename(caller, project, "Renamed");

    // Then
    OpenApiContract.expect(response, 403);
    assertThat(jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, project))
        .isEqualTo("Payments");
  }

  @Test
  void givenOrganizationDeactivatedAfterAuthorization_whenRenameProject_then404AndUnchanged()
      throws Exception {
    // Given: the organization is deactivated right after the permission check
    Team team = team();
    UUID project = fixtures.project(team.organization(), "Payments");
    String token = fixtures.token(team.owner());
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Mockito.doAnswer(
            invocation -> {
              Object granted = invocation.callRealMethod();
              fixtures.deactivate(team.organization());
              return granted;
            })
        .when(access)
        .authorizeProject(team.owner().id(), project, Permission.PROJECT_MANAGE);

    // When
    HttpResponse<String> response =
        http.send("PATCH", projectPath(project), token, "{\"name\": \"Renamed\"}");

    // Then: the rename's first lock re-checks the organization; nothing changed
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project not found");
    assertThat(jdbc.queryForObject("SELECT name FROM projects WHERE id = ?", String.class, project))
        .isEqualTo("Payments");
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  // ==================== EMAIL VERIFICATION ====================

  @Test
  void givenUnverifiedEmail_whenCallingProjectRoutes_then403EmailNotVerified() throws Exception {
    // Given: an owner whose email is not verified (yet)
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    String token = fixtures.token(owner);

    // When / Then: the routes documented with EmailNotVerified
    for (HttpResponse<String> response :
        List.of(
            http.get(projectsPath(organization), token), http.get(projectPath(project), token))) {
      OpenApiContract.expect(response, 403);
      OpenApiContract.expectExample(response, "EmailNotVerified");
    }
    // Then: the routes whose 403 is ConsoleForbidden answer it as their documented alternative
    for (HttpResponse<String> response :
        List.of(
            http.send(
                "POST",
                projectsPath(organization),
                token,
                "{\"name\": \"x\", \"environment\": \"staging\"}"),
            http.send("PATCH", projectPath(project), token, "{\"name\": \"x\"}"))) {
      OpenApiContract.expect(response, 403);
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:email-not-verified");
    }
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  // ==================== HELPERS ====================

  private static String projectsPath(UUID organization) {
    return "/v1/console/organizations/" + organization + "/projects";
  }

  private static String projectPath(UUID project) {
    return "/v1/console/projects/" + project;
  }

  private HttpResponse<String> create(
      ConsoleUser user, UUID organization, String name, String environment) throws Exception {
    return http.send(
        "POST",
        projectsPath(organization),
        fixtures.token(user),
        "{\"name\": "
            + mapper.writeValueAsString(name)
            + ", \"environment\": \""
            + environment
            + "\"}");
  }

  private HttpResponse<String> rename(ConsoleUser user, UUID project, String name)
      throws Exception {
    return http.send(
        "PATCH",
        projectPath(project),
        fixtures.token(user),
        "{\"name\": " + mapper.writeValueAsString(name) + "}");
  }
}
