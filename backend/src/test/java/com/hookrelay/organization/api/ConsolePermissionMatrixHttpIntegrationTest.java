package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredInvitation;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.console.ProjectResourceFixtures.DeadLetter;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

/**
 * The role-escalation and cross-tenant regression net of the console ({@code docs/AUTH_PLAN.md}
 * step A.3, I and J). The matrix restates Section 6.3 for every console route of this step, route
 * by role, and calls each with a real token of a member of that role: the status must match, and a
 * successful mutation must have written exactly one audit row (none for a no-op). Member routes
 * appear twice, with another member and with the caller as the target, so "developer removes self
 * is 204" and "developer removes another is 403" are both rows. Step A.4 adds {@link
 * #invitationMatrix()}: the invitation routes, with the rank rule on the invited role and on the
 * role of the invitation revoked. Step A.5 adds {@link #projectMatrix()}: the project and API-key
 * routes. Step A.6 adds {@link #mirrorMatrix()}: the console mirrors of the machine project routes
 * (endpoints, subscriptions, events, deliveries, attempts, cycles, replay). Step A.7 adds {@link
 * #offboardingMatrix()}: the account deletion and the organization deactivation; {@link
 * #givenDocumentedConsoleOperations_whenComparedWithMatrix_thenEveryOperationHasARow} fails when a
 * documented console operation has no row, and (step A.9) {@link
 * #givenRunningApplication_whenConsoleHandlerMappingsListed_thenEqualDocumentedOperations} when the
 * application serves a console route the document does not list, or the reverse.
 *
 * <p>The cross-tenant tests call every organization route with another organization's ID (and its
 * member's or invitation's ID), and every project route with another organization's project (and
 * its API key's ID, or for the mirrors of step A.6 any resource ID), and require 404 with no row
 * changed anywhere: a guessed ID is never authorization, and never an existence oracle. Step A.9
 * adds the five routes without a selector (the caller's own profile, organizations, account and
 * invitation acceptance): with another organization's data present, and its ID or invitation token
 * in the request where the route takes a body, they disclose nothing of it and change none of its
 * rows; {@link
 * #givenDocumentedConsoleOperations_whenComparedWithCrossTenantTests_thenEveryOperationCovered}
 * pins the three groups to all documented console operations.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsolePermissionMatrixHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final List<String> ROLES = List.of("owner", "admin", "developer", "viewer");

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private ApplicationContext context;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;
  private ConsoleFixtures fixtures;
  private ProjectResourceFixtures resources;
  private ConsoleHttp http;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    resources =
        new ProjectResourceFixtures(
            jdbc, endpointService, subscriptionService, fanoutStore, deliveryStore, policies);
    http = new ConsoleHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    fixtures.truncate();
  }

  /** Whom a member route acts on. */
  enum Target {
    /** No member in the path. */
    NONE,
    /** Another member, a viewer. */
    OTHER,
    /** The caller. */
    SELF
  }

  /**
   * One row of Section 6.3 for this step.
   *
   * @param method the HTTP method
   * @param template the documented path template
   * @param target whom a member route acts on
   * @param body the JSON body, or null
   * @param statuses the expected status for owner, admin, developer and viewer
   * @param audited the audit rows a successful call writes, per role (0 for a no-op or a read)
   */
  record Route(
      String method,
      String template,
      Target target,
      String body,
      List<Integer> statuses,
      List<Integer> audited) {

    String name() {
      return method + " " + template + (target == Target.NONE ? "" : " (" + target + ")");
    }
  }

  /** Section 6.3, restated for the routes of step A.3. */
  static List<Route> matrix() {
    String organization = "/v1/console/organizations/{organizationId}";
    String member = organization + "/members/{userId}";
    return List.of(
        new Route("GET", "/v1/console/me", Target.NONE, null, all(200), List.of(0, 0, 0, 0)),
        new Route(
            "GET", "/v1/console/organizations", Target.NONE, null, all(200), List.of(0, 0, 0, 0)),
        new Route(
            "POST",
            "/v1/console/organizations",
            Target.NONE,
            "{\"name\": \"Another\"}",
            all(201),
            List.of(1, 1, 1, 1)),
        new Route("GET", organization, Target.NONE, null, all(200), List.of(0, 0, 0, 0)),
        new Route(
            "PATCH",
            organization,
            Target.NONE,
            "{\"name\": \"Renamed\"}",
            List.of(200, 200, 403, 403),
            List.of(1, 1, 0, 0)),
        new Route(
            "GET", organization + "/members", Target.NONE, null, all(200), List.of(0, 0, 0, 0)),
        new Route(
            "PATCH",
            member,
            Target.OTHER,
            "{\"role\": \"developer\"}",
            List.of(200, 200, 403, 403),
            List.of(1, 1, 0, 0)),
        new Route(
            "PATCH", member, Target.SELF, "{\"role\": \"viewer\"}", all(200), List.of(1, 1, 1, 0)),
        new Route(
            "DELETE", member, Target.OTHER, null, List.of(204, 204, 403, 403), List.of(1, 1, 0, 0)),
        new Route("DELETE", member, Target.SELF, null, all(204), List.of(1, 1, 1, 1)),
        new Route(
            "GET",
            organization + "/audit-events",
            Target.NONE,
            null,
            List.of(200, 200, 403, 403),
            List.of(0, 0, 0, 0)));
  }

  static Stream<Arguments> routesByRole() {
    List<Arguments> cases = new ArrayList<>();
    for (Route route : matrix()) {
      for (int index = 0; index < ROLES.size(); index++) {
        cases.add(
            Arguments.of(
                route.name(),
                ROLES.get(index),
                route,
                route.statuses().get(index),
                route.audited().get(index)));
      }
    }
    return cases.stream();
  }

  /**
   * One row of Section 6.3 for an invitation route (step A.4).
   *
   * @param label what the row exercises
   * @param method the HTTP method
   * @param template the documented path template
   * @param invitationRole the role of the open invitation a revocation acts on; null otherwise
   * @param body the JSON body, or null; an acceptance sends the token of an invitation of another
   *     organization to the caller's address
   * @param statuses the expected status for owner, admin, developer and viewer
   * @param audited the audit rows a successful call writes, per role
   */
  record InvitationRoute(
      String label,
      String method,
      String template,
      String invitationRole,
      String body,
      List<Integer> statuses,
      List<Integer> audited) {

    String name() {
      return method + " " + template + " (" + label + ")";
    }
  }

  /**
   * Section 6.3 restated for the invitation routes of step A.4: {@code INVITATION_MANAGE} (owner,
   * admin) with the rank rule on the invited role and on the revoked invitation's role (an admin
   * grants and revokes developer and viewer only), and acceptance for every signed-in user.
   */
  static List<InvitationRoute> invitationMatrix() {
    String invitations = "/v1/console/organizations/{organizationId}/invitations";
    return List.of(
        new InvitationRoute(
            "invite a viewer",
            "POST",
            invitations,
            null,
            "{\"email\": \"new@example.com\", \"role\": \"viewer\"}",
            List.of(201, 201, 403, 403),
            List.of(1, 1, 0, 0)),
        new InvitationRoute(
            "invite an admin",
            "POST",
            invitations,
            null,
            "{\"email\": \"new@example.com\", \"role\": \"admin\"}",
            List.of(201, 403, 403, 403),
            List.of(1, 0, 0, 0)),
        new InvitationRoute(
            "list",
            "GET",
            invitations,
            null,
            null,
            List.of(200, 200, 403, 403),
            List.of(0, 0, 0, 0)),
        new InvitationRoute(
            "revoke a developer invitation",
            "DELETE",
            invitations + "/{invitationId}",
            "developer",
            null,
            List.of(204, 204, 403, 403),
            List.of(1, 1, 0, 0)),
        new InvitationRoute(
            "revoke an owner invitation",
            "DELETE",
            invitations + "/{invitationId}",
            "owner",
            null,
            List.of(204, 403, 403, 403),
            List.of(1, 0, 0, 0)),
        new InvitationRoute(
            "accept",
            "POST",
            "/v1/console/invitations/accept",
            null,
            null,
            all(200),
            List.of(2, 2, 2, 2)));
  }

  static Stream<Arguments> invitationRoutesByRole() {
    List<Arguments> cases = new ArrayList<>();
    for (InvitationRoute route : invitationMatrix()) {
      for (int index = 0; index < ROLES.size(); index++) {
        cases.add(
            Arguments.of(
                route.name(),
                ROLES.get(index),
                route,
                route.statuses().get(index),
                route.audited().get(index)));
      }
    }
    return cases.stream();
  }

  /**
   * One row of Section 6.3 for a project or API-key route (step A.5).
   *
   * @param method the HTTP method
   * @param template the documented path template
   * @param body the JSON body, or null
   * @param statuses the expected status for owner, admin, developer and viewer
   * @param audited the audit rows a successful call writes, per role
   */
  record ProjectRoute(
      String method, String template, String body, List<Integer> statuses, List<Integer> audited) {

    String name() {
      return method + " " + template;
    }
  }

  /**
   * Section 6.3 restated for the routes of step A.5: PROJECT_READ and API_KEY_READ for every
   * member, PROJECT_MANAGE for owners and admins, API_KEY_MANAGE for every role but viewer.
   */
  static List<ProjectRoute> projectMatrix() {
    String projects = "/v1/console/organizations/{organizationId}/projects";
    String project = "/v1/console/projects/{projectId}";
    return List.of(
        new ProjectRoute("GET", projects, null, all(200), List.of(0, 0, 0, 0)),
        new ProjectRoute(
            "POST",
            projects,
            "{\"name\": \"Another\", \"environment\": \"staging\"}",
            List.of(201, 201, 403, 403),
            List.of(1, 1, 0, 0)),
        new ProjectRoute("GET", project, null, all(200), List.of(0, 0, 0, 0)),
        new ProjectRoute(
            "PATCH",
            project,
            "{\"name\": \"Renamed\"}",
            List.of(200, 200, 403, 403),
            List.of(1, 1, 0, 0)),
        new ProjectRoute("GET", project + "/api-keys", null, all(200), List.of(0, 0, 0, 0)),
        new ProjectRoute(
            "POST",
            project + "/api-keys",
            "{\"name\": \"Matrix key\"}",
            List.of(201, 201, 201, 403),
            List.of(1, 1, 1, 0)),
        new ProjectRoute(
            "DELETE",
            project + "/api-keys/{apiKeyId}",
            null,
            List.of(204, 204, 204, 403),
            List.of(1, 1, 1, 0)));
  }

  static Stream<Arguments> projectRoutesByRole() {
    List<Arguments> cases = new ArrayList<>();
    for (ProjectRoute route : projectMatrix()) {
      for (int index = 0; index < ROLES.size(); index++) {
        cases.add(
            Arguments.of(
                route.name(),
                ROLES.get(index),
                route,
                route.statuses().get(index),
                route.audited().get(index)));
      }
    }
    return cases.stream();
  }

  /**
   * One row of Section 6.3 for an offboarding route (step A.7).
   *
   * @param method the HTTP method
   * @param template the documented path template
   * @param headers the extra request headers
   * @param body the JSON body, or null
   * @param statuses the expected status for owner, admin, developer and viewer
   * @param audited the audit rows a successful call writes, per role
   */
  record OffboardingRoute(
      String method,
      String template,
      Map<String, String> headers,
      String body,
      List<Integer> statuses,
      List<Integer> audited) {

    String name() {
      return method + " " + template;
    }
  }

  /**
   * Section 6.3 restated for the routes of step A.7: every member may delete its own account (an
   * AUTHENTICATED route; here 202, because this context has no Keycloak admin client configured, so
   * the deletion stays pending with the caller's membership removed and audited), and only owners
   * deactivate (ORG_DEACTIVATE).
   */
  static List<OffboardingRoute> offboardingMatrix() {
    return List.of(
        new OffboardingRoute(
            "DELETE",
            "/v1/console/me",
            Map.of("X-Confirm-Delete", "delete-my-account"),
            null,
            all(202),
            List.of(1, 1, 1, 1)),
        new OffboardingRoute(
            "POST",
            "/v1/console/organizations/{organizationId}/deactivate",
            Map.of(),
            "{\"confirmName\": \"Matrix\"}",
            List.of(200, 403, 403, 403),
            List.of(1, 0, 0, 0)));
  }

  static Stream<Arguments> offboardingRoutesByRole() {
    List<Arguments> cases = new ArrayList<>();
    for (OffboardingRoute route : offboardingMatrix()) {
      for (int index = 0; index < ROLES.size(); index++) {
        cases.add(
            Arguments.of(
                route.name(),
                ROLES.get(index),
                route,
                route.statuses().get(index),
                route.audited().get(index)));
      }
    }
    return cases.stream();
  }

  /**
   * One row of Section 6.3 for a console mirror of a machine project route (step A.6).
   *
   * @param method the HTTP method
   * @param template the documented path template
   * @param disabledEndpoint whether {@code {endpointId}} is a disabled endpoint (to enable it)
   * @param body the JSON body, or null
   * @param statuses the expected status for owner, admin, developer and viewer
   * @param audited the audit rows a successful call writes, per role
   */
  record MirrorRoute(
      String method,
      String template,
      boolean disabledEndpoint,
      String body,
      List<Integer> statuses,
      List<Integer> audited) {

    String name() {
      return method + " " + template;
    }
  }

  /**
   * Section 6.3 restated for the mirrors of step A.6: ENDPOINT_READ, EVENT_READ and DELIVERY_READ
   * for every member, ENDPOINT_WRITE and DELIVERY_REPLAY for every role but viewer. Each change
   * acts on a state where it really changes a row (the enable route on a disabled endpoint, the
   * subscription PUT with a new event type, the DELETE with an existing one), so it writes exactly
   * one audit row.
   */
  static List<MirrorRoute> mirrorMatrix() {
    String project = "/v1/console/projects/{projectId}";
    String endpoint = project + "/endpoints/{endpointId}";
    String delivery = project + "/deliveries/{deliveryId}";
    List<Integer> read = all(200);
    List<Integer> none = List.of(0, 0, 0, 0);
    List<Integer> writes = List.of(1, 1, 1, 0);
    return List.of(
        new MirrorRoute("GET", project + "/endpoints", false, null, read, none),
        new MirrorRoute(
            "POST",
            project + "/endpoints",
            false,
            "{\"url\": \"https://8.8.8.8/matrix\"}",
            List.of(201, 201, 201, 403),
            writes),
        new MirrorRoute("GET", endpoint, false, null, read, none),
        new MirrorRoute(
            "PATCH",
            endpoint,
            false,
            "{\"description\": \"Matrix\"}",
            List.of(200, 200, 200, 403),
            writes),
        new MirrorRoute("DELETE", endpoint, false, null, List.of(204, 204, 204, 403), writes),
        new MirrorRoute(
            "POST", endpoint + "/enable", true, null, List.of(200, 200, 200, 403), writes),
        new MirrorRoute(
            "POST", endpoint + "/disable", false, null, List.of(200, 200, 200, 403), writes),
        new MirrorRoute(
            "POST", endpoint + "/rotate-secret", false, null, List.of(200, 200, 200, 403), writes),
        new MirrorRoute(
            "PUT",
            endpoint + "/subscriptions/{eventType}",
            false,
            null,
            List.of(201, 201, 201, 403),
            writes),
        new MirrorRoute(
            "DELETE",
            endpoint + "/subscriptions/{eventType}",
            false,
            null,
            List.of(204, 204, 204, 403),
            writes),
        new MirrorRoute("GET", endpoint + "/subscriptions", false, null, read, none),
        new MirrorRoute("GET", project + "/events/{eventId}", false, null, read, none),
        new MirrorRoute("GET", project + "/events/{eventId}/deliveries", false, null, read, none),
        new MirrorRoute("GET", project + "/deliveries", false, null, read, none),
        new MirrorRoute("GET", delivery, false, null, read, none),
        new MirrorRoute("GET", delivery + "/attempts", false, null, read, none),
        new MirrorRoute("GET", delivery + "/cycles", false, null, read, none),
        new MirrorRoute(
            "POST", delivery + "/replay", false, "{}", List.of(202, 202, 202, 403), writes));
  }

  static Stream<Arguments> mirrorRoutesByRole() {
    List<Arguments> cases = new ArrayList<>();
    for (MirrorRoute route : mirrorMatrix()) {
      for (int index = 0; index < ROLES.size(); index++) {
        cases.add(
            Arguments.of(
                route.name(),
                ROLES.get(index),
                route,
                route.statuses().get(index),
                route.audited().get(index)));
      }
    }
    return cases.stream();
  }

  // ==================== ROLE MATRIX ====================

  @ParameterizedTest(name = "{0} as {1} -> {3}")
  @MethodSource("routesByRole")
  void givenConsoleRolesMatrix_whenEveryConsoleRouteCalledByEveryRole_thenStatusMatchesMatrix(
      String name, String role, Route route, int expected, int audited) throws Exception {
    // Given: an organization with a second owner (so an owner may lower its role or leave), the
    // caller with the role under test and another member, a viewer
    ConsoleUser caller = fixtures.user("caller");
    ConsoleUser secondOwner = fixtures.user("owner");
    ConsoleUser other = fixtures.user("other");
    UUID organization =
        fixtures.organization(
            "Matrix", members(secondOwner, "owner", caller, role, other, "viewer"));
    String path =
        route
            .template()
            .replace("{organizationId}", organization.toString())
            .replace("{userId}", (route.target() == Target.SELF ? caller : other).id().toString());
    int auditBefore = auditCount();

    // When
    HttpResponse<String> response =
        http.send(route.method(), path, fixtures.token(caller), route.body());

    // Then: the documented status, and the audit rows of a successful change
    assertThat(response.statusCode())
        .as("%s as %s: %s", name, role, response.body())
        .isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:insufficient-role");
    }
    assertThat(auditCount() - auditBefore)
        .as("audit rows of %s as %s", name, role)
        .isEqualTo(audited);
  }

  @ParameterizedTest(name = "{0} as {1} -> {3}")
  @MethodSource("invitationRoutesByRole")
  void givenInvitationRoutes_whenCalledByEveryRole_thenMatrixHolds(
      String name, String role, InvitationRoute route, int expected, int audited) throws Exception {
    // Given: the caller with the role under test in an organization with another owner, an open
    // invitation of the route's role there, and an invitation of another organization to the
    // caller's address
    ConsoleUser caller = fixtures.user("caller");
    ConsoleUser secondOwner = fixtures.user("owner");
    UUID organization =
        fixtures.organization("Matrix", members(secondOwner, "owner", caller, role));
    StoredInvitation open =
        fixtures.invitation(
            organization,
            "invited@example.com",
            route.invitationRole() == null ? "viewer" : route.invitationRole(),
            secondOwner.id());
    ConsoleUser inviter = fixtures.user("inviter");
    UUID inviting = fixtures.organization("Inviting", members(inviter, "owner"));
    StoredInvitation forCaller =
        fixtures.invitation(inviting, caller.email(), "developer", inviter.id());
    String path =
        route
            .template()
            .replace("{organizationId}", organization.toString())
            .replace("{invitationId}", open.id().toString());
    String body =
        route.template().endsWith("/accept")
            ? "{\"token\": \"" + forCaller.token() + "\"}"
            : route.body();
    int auditBefore = auditCount();

    // When
    HttpResponse<String> response = http.send(route.method(), path, fixtures.token(caller), body);

    // Then: the documented status, and the audit rows of a successful change
    assertThat(response.statusCode())
        .as("%s as %s: %s", name, role, response.body())
        .isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:insufficient-role");
    }
    assertThat(auditCount() - auditBefore)
        .as("audit rows of %s as %s", name, role)
        .isEqualTo(audited);
  }

  @ParameterizedTest(name = "{0} as {1} -> {3}")
  @MethodSource("offboardingRoutesByRole")
  void givenOffboardingRoutes_whenCalledByEveryRole_thenMatrixHolds(
      String name, String role, OffboardingRoute route, int expected, int audited)
      throws Exception {
    // Given: the caller with the role under test in an organization with another owner (so the
    // caller is never its last owner), a project of it and an active key of the project
    ConsoleUser caller = fixtures.user("caller");
    ConsoleUser secondOwner = fixtures.user("owner");
    UUID organization =
        fixtures.organization("Matrix", members(secondOwner, "owner", caller, role));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Matrix project"), "key");
    String path = route.template().replace("{organizationId}", organization.toString());
    int auditBefore = auditCount();

    // When
    HttpResponse<String> response =
        http.send(route.method(), path, fixtures.token(caller), route.body(), route.headers());

    // Then: the documented status, and the audit rows of a successful change
    assertThat(response.statusCode())
        .as("%s as %s: %s", name, role, response.body())
        .isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:insufficient-role");
      assertThat(fixtures.apiKeyRow(key.id())).containsEntry("revoked_at", null);
    }
    assertThat(auditCount() - auditBefore)
        .as("audit rows of %s as %s", name, role)
        .isEqualTo(audited);
  }

  @ParameterizedTest(name = "{0} as {1} -> {3}")
  @MethodSource("projectRoutesByRole")
  void givenProjectAndApiKeyRoutes_whenCalledByEveryRole_thenMatrixHolds(
      String name, String role, ProjectRoute route, int expected, int audited) throws Exception {
    // Given: the caller with the role under test in an organization with another owner, a project
    // of it and an active key of the project
    ConsoleUser caller = fixtures.user("caller");
    ConsoleUser secondOwner = fixtures.user("owner");
    UUID organization =
        fixtures.organization("Matrix", members(secondOwner, "owner", caller, role));
    UUID project = fixtures.project(organization, "Matrix project");
    StoredApiKey key = fixtures.apiKey(project, "matrix key");
    String path =
        route
            .template()
            .replace("{organizationId}", organization.toString())
            .replace("{projectId}", project.toString())
            .replace("{apiKeyId}", key.id().toString());
    int auditBefore = auditCount();

    // When
    HttpResponse<String> response =
        http.send(route.method(), path, fixtures.token(caller), route.body());

    // Then: the documented status, and the audit rows of a successful change
    assertThat(response.statusCode())
        .as("%s as %s: %s", name, role, response.body())
        .isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:insufficient-role");
      assertThat(fixtures.apiKeyRow(key.id())).containsEntry("revoked_at", null);
    }
    assertThat(auditCount() - auditBefore)
        .as("audit rows of %s as %s", name, role)
        .isEqualTo(audited);
  }

  @ParameterizedTest(name = "{0} as {1} -> {3}")
  @MethodSource("mirrorRoutesByRole")
  void givenMirroredProjectRoutes_whenCalledByEveryRole_thenMatrixHolds(
      String name, String role, MirrorRoute route, int expected, int audited) throws Exception {
    // Given: the caller with the role under test in an organization with another owner, and a
    // project of it with an enabled endpoint subscribed to matrix.subscribed, a disabled endpoint
    // and a dead-lettered delivery with its event
    ConsoleUser caller = fixtures.user("caller");
    ConsoleUser secondOwner = fixtures.user("owner");
    UUID organization =
        fixtures.organization("Matrix", members(secondOwner, "owner", caller, role));
    UUID project = fixtures.project(organization, "Matrix project");
    UUID endpoint = resources.endpoint(project);
    resources.subscribe(project, endpoint, "matrix.subscribed");
    UUID disabled = resources.disabledEndpoint(project);
    DeadLetter story = resources.deadLetter(project);
    String eventType = route.method().equals("PUT") ? "matrix.added" : "matrix.subscribed";
    String path =
        route
            .template()
            .replace("{projectId}", project.toString())
            .replace("{endpointId}", (route.disabledEndpoint() ? disabled : endpoint).toString())
            .replace("{eventType}", eventType)
            .replace("{eventId}", story.event().toString())
            .replace("{deliveryId}", story.delivery().toString());
    Map<String, String> headers =
        route.template().endsWith("/replay")
            ? Map.of("Idempotency-Key", "matrix-" + UUID.randomUUID())
            : Map.of();
    Map<String, Object> endpointBefore = resources.endpointRow(endpoint);
    int auditBefore = auditCount();

    // When
    HttpResponse<String> response =
        http.send(route.method(), path, fixtures.token(caller), route.body(), headers);

    // Then: the documented status, the audit rows of a successful change, and for a refused
    // change no row changed
    assertThat(response.statusCode())
        .as("%s as %s: %s", name, role, response.body())
        .isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:insufficient-role");
      assertThat(resources.endpointRow(endpoint)).isEqualTo(endpointBefore);
      assertThat(resources.cycles(project, story.delivery())).isOne();
    }
    assertThat(auditCount() - auditBefore)
        .as("audit rows of %s as %s", name, role)
        .isEqualTo(audited);
  }

  @Test
  void givenDocumentedConsoleOperations_whenComparedWithMatrix_thenEveryOperationHasARow() {
    // Given
    Set<String> documented = new TreeSet<>();
    for (Operation operation : OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)) {
      documented.add(operation.httpMethod() + " " + operation.pathTemplate());
    }

    // When
    Set<String> covered = new TreeSet<>();
    matrix().forEach(route -> covered.add(route.method() + " " + route.template()));
    invitationMatrix().forEach(route -> covered.add(route.method() + " " + route.template()));
    projectMatrix().forEach(route -> covered.add(route.method() + " " + route.template()));
    mirrorMatrix().forEach(route -> covered.add(route.method() + " " + route.template()));
    offboardingMatrix().forEach(route -> covered.add(route.method() + " " + route.template()));

    // Then: 11 rows x 4 roles = 44 cases, 6 invitation rows x 4 roles = 24 cases, 7 project and
    // API-key rows x 4 roles = 28 cases, 18 mirror rows x 4 roles = 72 cases and 2 offboarding
    // rows x 4 roles = 8 cases cover the 40 documented console operations
    assertThat(covered).isEqualTo(documented);
    assertThat(documented).hasSize(40);
    assertThat(routesByRole().count()).isEqualTo(44);
    assertThat(invitationRoutesByRole().count()).isEqualTo(24);
    assertThat(projectRoutesByRole().count()).isEqualTo(28);
    assertThat(mirrorRoutesByRole().count()).isEqualTo(72);
    assertThat(offboardingRoutesByRole().count()).isEqualTo(8);
  }

  @Test
  void givenRunningApplication_whenConsoleHandlerMappingsListed_thenEqualDocumentedOperations() {
    // Given
    Set<String> documented = new TreeSet<>();
    OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)
        .forEach(operation -> documented.add(operation.toString()));

    // When: every method and pattern under /v1/console that the application's handler mappings
    // serve (step A.9: the matrix and the cross-tenant tests iterate over the documented
    // operations, so this ties them to the routes that really exist)
    Set<String> mapped = new TreeSet<>();
    for (RequestMappingHandlerMapping mapping :
        context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
      mapping
          .getHandlerMethods()
          .keySet()
          .forEach(info ->
              info.getPatternValues().stream()
                  .filter(pattern -> pattern.startsWith("/v1/console"))
                  .forEach(pattern -> {
                    assertThat(info.getMethodsCondition().getMethods())
                        .as("HTTP methods of %s", pattern)
                        .isNotEmpty();
                    info.getMethodsCondition()
                        .getMethods()
                        .forEach(method -> mapped.add(method.name() + " " + pattern));
                  }));
    }

    // Then
    assertThat(mapped).isEqualTo(documented).hasSize(40);
  }

  // ==================== CROSS-TENANT ====================

  static Stream<Operation> organizationRoutes() {
    return OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
        .filter(operation -> operation.pathParameters().contains("organizationId"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("organizationRoutes")
  void givenOtherOrganizationsIdsInEveryRoute_whenCalled_then404AndNoRowsChanged(
      Operation operation) throws Exception {
    // Given: the caller owns its organization; another organization has an owner and a viewer
    ConsoleUser caller = fixtures.user("caller");
    UUID own = fixtures.organization("Own", members(caller, "owner"));
    ConsoleUser foreignOwner = fixtures.user("foreign");
    ConsoleUser foreignViewer = fixtures.user("viewer");
    UUID foreign =
        fixtures.organization("Foreign", members(foreignOwner, "owner", foreignViewer, "viewer"));
    fixtures.project(foreign, "foreign project");
    StoredInvitation foreignInvitation =
        fixtures.invitation(foreign, "invited@example.com", "viewer", foreignOwner.id());
    Map<String, Object> foreignInvitationBefore = fixtures.invitationRow(foreignInvitation.id());
    String token = fixtures.token(caller);
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Map<String, Integer> before = fixtures.rowCounts();
    String body = ContractRequests.body(operation);

    // When: the other organization's ID with its member or invitation, and, for member and
    // invitation routes, the caller's own organization with the other organization's member or
    // invitation
    List<HttpResponse<String>> responses = new ArrayList<>();
    responses.add(
        http.send(
            operation.httpMethod(),
            path(operation, foreign, foreignViewer.id(), foreignInvitation.id()),
            token,
            body));
    if (operation.pathParameters().contains("userId")
        || operation.pathParameters().contains("invitationId")) {
      responses.add(
          http.send(
              operation.httpMethod(),
              path(operation, own, foreignViewer.id(), foreignInvitation.id()),
              token,
              body));
    }

    // Then: 404 with a fixed detail, never 403, never data; not a row changed anywhere
    for (HttpResponse<String> response : responses) {
      OpenApiContract.expect(response, 404);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isIn("Organization not found", "Member not found", "Invitation not found");
      assertThat(response.body())
          .doesNotContain("Foreign", foreignViewer.email(), "invited@example.com");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.role(foreign, foreignViewer.id())).isEqualTo("viewer");
    assertThat(fixtures.invitationRow(foreignInvitation.id())).isEqualTo(foreignInvitationBefore);
  }

  static Stream<Operation> projectRoutes() {
    return OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
        .filter(operation -> operation.pathParameters().contains("projectId"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("projectRoutes")
  void givenOtherOrganizationsProjectInEveryProjectRoute_whenCalled_then404AndNoRowsChanged(
      Operation operation) throws Exception {
    // Given: the caller owns its organization with a project; another organization has a project
    // with an active key
    ConsoleUser caller = fixtures.user("caller");
    UUID own = fixtures.organization("Own", members(caller, "owner"));
    UUID ownProject = fixtures.project(own, "Own project");
    ConsoleUser foreignOwner = fixtures.user("foreign");
    UUID foreign = fixtures.organization("Foreign", members(foreignOwner, "owner"));
    UUID foreignProject = fixtures.project(foreign, "Foreign project");
    StoredApiKey foreignKey = fixtures.apiKey(foreignProject, "foreign key");
    Map<String, Object> foreignKeyBefore = fixtures.apiKeyRow(foreignKey.id());
    String token = fixtures.token(caller);
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Map<String, Integer> before = fixtures.rowCounts();
    String body = ContractRequests.body(operation);

    // When: the other organization's project with its key, and, for the key route, the caller's
    // own project with the other organization's key
    List<HttpResponse<String>> responses = new ArrayList<>();
    responses.add(
        http.send(
            operation.httpMethod(),
            projectPath(operation, foreignProject, foreignKey.id()),
            token,
            body));
    if (operation.pathParameters().contains("apiKeyId")) {
      responses.add(
          http.send(
              operation.httpMethod(),
              projectPath(operation, ownProject, foreignKey.id()),
              token,
              body));
    }

    // Then: 404 with a fixed detail, never 403, never data; not a row changed anywhere, and the
    // foreign key still authenticates (it is unchanged)
    for (HttpResponse<String> response : responses) {
      OpenApiContract.expect(response, 404);
      assertThat(mapper.readTree(response.body()).path("detail").asString())
          .isIn("Project not found", "API key not found");
      assertThat(response.body()).doesNotContain("Foreign", foreignKey.prefix());
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.apiKeyRow(foreignKey.id())).isEqualTo(foreignKeyBefore);
  }

  /**
   * The documented answer of each console route without an organization or project selector (scope
   * {@code AUTHENTICATED}), to a caller who is a developer of its own organization: the account
   * deletion stays pending (202) because this context has no Keycloak admin client, and the other
   * organization's invitation is not addressed to the caller (403).
   */
  private static final Map<String, Integer> USER_ROUTES =
      Map.of(
          "GET /v1/console/me", 200,
          "DELETE /v1/console/me", 202,
          "GET /v1/console/organizations", 200,
          "POST /v1/console/organizations", 201,
          "POST /v1/console/invitations/accept", 403);

  static Stream<Operation> userRoutes() {
    return OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
        .filter(operation ->
            !operation.pathParameters().contains("organizationId")
                && !operation.pathParameters().contains("projectId"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("userRoutes")
  void
      givenOtherOrganizationsData_whenUserScopedRouteCalled_thenNothingDisclosedAndNoRowOfItChanged(
          Operation operation) throws Exception {
    // Given: the caller is a developer of its own organization; another organization has an
    // owner, a viewer, a project with an active key and an open invitation to another address
    ConsoleUser ownOwner = fixtures.user("owner");
    ConsoleUser caller = fixtures.user("caller");
    UUID own = fixtures.organization("Own", members(ownOwner, "owner", caller, "developer"));
    ConsoleUser foreignOwner = fixtures.user("foreign");
    ConsoleUser foreignViewer = fixtures.user("viewer");
    UUID foreign =
        fixtures.organization("Foreign", members(foreignOwner, "owner", foreignViewer, "viewer"));
    StoredApiKey foreignKey = fixtures.apiKey(fixtures.project(foreign, "Foreign project"), "key");
    StoredInvitation foreignInvitation =
        fixtures.invitation(foreign, "invited@example.com", "admin", foreignOwner.id());
    Map<String, List<Map<String, Object>>> foreignBefore = organizationState(foreign);
    Integer expected = USER_ROUTES.get(operation.toString());
    assertThat(expected).as("documented answer of %s", operation).isNotNull();
    String body =
        switch (operation.toString()) {
          case "POST /v1/console/organizations" ->
              "{\"name\": \"Mine\", \"organizationId\": \"" + foreign + "\"}";
          case "POST /v1/console/invitations/accept" ->
              "{\"token\": \"" + foreignInvitation.token() + "\"}";
          default -> ContractRequests.body(operation);
        };
    Map<String, String> headers =
        operation.httpMethod().equals("DELETE")
            ? Map.of("X-Confirm-Delete", "delete-my-account")
            : Map.of();

    // When: the route itself has no selector; where it takes a body, the body names the other
    // organization (its ID, or its invitation's token)
    HttpResponse<String> response =
        http.send(
            operation.httpMethod(),
            operation.pathTemplate(),
            fixtures.token(caller),
            body,
            headers);

    // Then: the documented answer, nothing of the other organization in it, none of its rows
    // changed, and the caller still not a member of it
    assertThat(response.statusCode()).as("%s: %s", operation, response.body()).isEqualTo(expected);
    OpenApiContract.expect(response, expected);
    assertThat(response.body())
        .doesNotContain(
            foreign.toString(),
            "Foreign",
            foreignOwner.email(),
            foreignViewer.email(),
            "invited@example.com",
            foreignKey.prefix());
    assertThat(organizationState(foreign)).isEqualTo(foreignBefore);
    assertThat(fixtures.role(foreign, caller.id())).isNull();
    if (operation.toString().equals("GET /v1/console/me")
        || operation.toString().equals("GET /v1/console/organizations")) {
      assertThat(response.body()).contains(own.toString());
    }
    if (expected == 403) {
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .isEqualTo("urn:hookrelay:problem:invitation-email-mismatch");
    }
  }

  @Test
  void
      givenDocumentedConsoleOperations_whenComparedWithCrossTenantTests_thenEveryOperationCovered() {
    // Given
    Set<String> documented = new TreeSet<>();
    OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)
        .forEach(operation -> documented.add(operation.toString()));

    // When
    Set<String> organization = names(organizationRoutes());
    Set<String> project = names(projectRoutes());
    Set<String> user = names(userRoutes());

    // Then: 12 organization routes, 23 project routes and the 5 routes without a selector are the
    // 40 documented console operations, each in exactly one cross-tenant test
    assertThat(organization).hasSize(12);
    assertThat(project).hasSize(23);
    assertThat(user).isEqualTo(USER_ROUTES.keySet());
    Set<String> covered = new TreeSet<>(organization);
    covered.addAll(project);
    covered.addAll(user);
    assertThat(covered).isEqualTo(documented).hasSize(40);
    assertThat(organization).doesNotContainAnyElementsOf(project);
  }

  // ==================== HELPERS ====================

  private static Set<String> names(Stream<Operation> operations) {
    Set<String> names = new TreeSet<>();
    operations.forEach(operation -> names.add(operation.toString()));
    return names;
  }

  /**
   * Every row of {@code organization} and its members, projects, keys, invitations and audit log,
   * and its members' user rows, for a before-and-after comparison.
   */
  private Map<String, List<Map<String, Object>>> organizationState(UUID organization) {
    Map<String, List<Map<String, Object>>> state = new LinkedHashMap<>();
    state.put(
        "organizations",
        jdbc.queryForList("SELECT * FROM organizations WHERE id = ?", organization));
    state.put(
        "memberships",
        jdbc.queryForList(
            "SELECT * FROM organization_memberships WHERE organization_id = ? ORDER BY user_id",
            organization));
    state.put(
        "users",
        jdbc.queryForList(
            "SELECT u.* FROM users u JOIN organization_memberships m ON m.user_id = u.id"
                + " WHERE m.organization_id = ? ORDER BY u.id",
            organization));
    state.put(
        "projects",
        jdbc.queryForList(
            "SELECT * FROM projects WHERE organization_id = ? ORDER BY id", organization));
    state.put(
        "api_keys",
        jdbc.queryForList(
            "SELECT k.* FROM api_keys k JOIN projects p ON p.id = k.project_id"
                + " WHERE p.organization_id = ? ORDER BY k.id",
            organization));
    state.put(
        "invitations",
        jdbc.queryForList(
            "SELECT * FROM organization_invitations WHERE organization_id = ? ORDER BY id",
            organization));
    state.put("audit", fixtures.auditRows(organization));
    return state;
  }

  private static List<Integer> all(int status) {
    return List.of(status, status, status, status);
  }

  private int auditCount() {
    return jdbc.queryForObject("SELECT count(*) FROM organization_audit_events", Integer.class);
  }

  /**
   * {@code operation} under {@code project}; the API-key route acts on {@code apiKey}, the mirrors
   * of step A.6 on fresh resource IDs and a valid event type (the project's 404 comes first).
   */
  private static String projectPath(Operation operation, UUID project, UUID apiKey) {
    return operation.path(name ->
        switch (name) {
          case "projectId" -> project.toString();
          case "apiKeyId" -> apiKey.toString();
          case "endpointId", "eventId", "deliveryId" -> UUID.randomUUID().toString();
          case "eventType" -> "matrix.event";
          default -> throw new IllegalArgumentException("Unexpected path variable " + name);
        });
  }

  private static String path(Operation operation, UUID organization, UUID user, UUID invitation) {
    return operation.path(name ->
        switch (name) {
          case "organizationId" -> organization.toString();
          case "userId" -> user.toString();
          case "invitationId" -> invitation.toString();
          default -> throw new IllegalArgumentException("Unexpected path variable " + name);
        });
  }
}
