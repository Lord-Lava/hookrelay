package com.hookrelay.endpoint.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;

import com.hookrelay.console.Permission;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.organization.application.OrganizationAuditService;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.console.ProjectResourceFixtures.DeadLetter;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * The console mirrors of the endpoint and subscription routes over real HTTP ({@code
 * docs/AUTH_PLAN.md} step A.6, J): the application on a random port with the console enabled
 * against {@link TestOidcProvider}, real PostgreSQL, and the machine API on the same port with a
 * project API key. A mirror answers what its machine twin answers for the same project and input,
 * with the console's credential, permission check and headers; every console change writes exactly
 * one organization audit row (none for an idempotent no-op), every machine change none. Another
 * organization's project answers 404 on every mirrored route, and another project's endpoint under
 * an authorized project answers the twin's 404. The endpoint subscription limit is 3 here, so the
 * limit's 409 is cheap to reach.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleEndpointHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();

  /** {@code hookrelay.endpoints.max-subscriptions-per-endpoint} of this class's context. */
  private static final int SUBSCRIPTION_LIMIT = 3;

  /** The console's path prefix of a project's resources. */
  private static final String PROJECT_PREFIX = "/v1/console/projects/{projectId}";

  /** The whole signing secret of a creation or rotation (D-09): whsec_ and 32 bytes of base64. */
  private static final String SIGNING_SECRET = "whsec_[A-Za-z0-9+/]{43}=";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.endpoints.max-subscriptions-per-endpoint", () -> SUBSCRIPTION_LIMIT);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;

  /** The real access service; one test deactivates the organization right after its check. */
  @MockitoSpyBean private ConsoleAccessService access;

  /** The real signing service; one test reports it unconfigured, as without a signing key. */
  @MockitoSpyBean private SigningSecretService signing;

  /** The real audit service; one test pauses a console change right before its audit row. */
  @MockitoSpyBean private OrganizationAuditService audit;

  private ConsoleFixtures fixtures;
  private ProjectResourceFixtures resources;
  private ConsoleHttp http;
  private MachineHttp machine;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    resources =
        new ProjectResourceFixtures(
            jdbc, endpointService, subscriptionService, fanoutStore, deliveryStore, policies);
    http = new ConsoleHttp(port);
    machine = new MachineHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    machine.close();
    fixtures.truncate();
  }

  /** An organization with an owner, a developer and a viewer, one project and its API key. */
  private record Team(
      UUID organization,
      UUID project,
      ConsoleUser owner,
      ConsoleUser developer,
      ConsoleUser viewer,
      StoredApiKey key) {}

  private Team team() throws Exception {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser developer = fixtures.user("developer");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization =
        fixtures.organization(
            "Acme", members(owner, "owner", developer, "developer", viewer, "viewer"));
    UUID project = fixtures.project(organization, "Payments");
    StoredApiKey key = fixtures.apiKey(project, "machine key");
    warmUp(key);
    return new Team(organization, project, owner, developer, viewer, key);
  }

  /**
   * One machine request of the project, so that its request-quota row exists before a test counts
   * rows: the first machine request of a window creates it, a console request never does.
   */
  private void warmUp(StoredApiKey key) throws Exception {
    assertThat(machine.get("/v1/endpoints", key.rawKey()).statusCode()).isEqualTo(200);
  }

  // ==================== CREATE ====================

  @Test
  void givenDeveloper_whenCreateEndpointThroughConsole_then201SameBodyAsMachineApiAndAuditRow()
      throws Exception {
    // Given: a developer of the project's organization, and the project's API key
    Team team = team();
    String url = ProjectResourceFixtures.newUrl();

    // When
    HttpResponse<String> created =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            fixtures.token(team.developer()),
            "{\"url\": \"" + url + "\", \"description\": \"Orders\"}");

    // Then: the twin's 201 for the authorized project, never to be stored
    assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    OpenApiContract.expect(created, 201);
    assertThat(created.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode body = mapper.readTree(created.body());
    UUID endpoint = UUID.fromString(body.path("id").asString());
    assertThat(body.path("projectId").asString()).isEqualTo(team.project().toString());
    assertThat(body.path("url").asString()).isEqualTo(url);
    assertThat(body.path("description").asString()).isEqualTo("Orders");
    assertThat(body.path("enabled").asBoolean()).isTrue();
    assertThat(body.path("signingSecret").asString()).matches(SIGNING_SECRET);

    // When: the machine API creates an endpoint of the same project with the same request shape
    HttpResponse<String> machineCreated =
        machine.send(
            "POST",
            "/v1/endpoints",
            team.key().rawKey(),
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\", \"description\": \"Orders\"}",
            Map.of());

    // Then: the same body, member for member; the secret has the machine API's form
    OpenApiContract.expect(machineCreated, 201);
    JsonNode machineBody = mapper.readTree(machineCreated.body());
    assertThat(body.propertyNames())
        .containsExactlyInAnyOrderElementsOf(machineBody.propertyNames());
    assertThat(machineBody.path("signingSecret").asString()).matches(SIGNING_SECRET);
    // Then: the machine API reads the console's endpoint back exactly, without the secret
    HttpResponse<String> read = machine.get("/v1/endpoints/" + endpoint, team.key().rawKey());
    OpenApiContract.expect(read, 200);
    ObjectNode withoutSecret = (ObjectNode) body.deepCopy();
    withoutSecret.remove("signingSecret");
    assertThat(mapper.readTree(read.body())).isEqualTo(withoutSecret);
    // Then: one audit row for the console creation, none for the machine's
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "ENDPOINT_CREATED");
          assertThat(row).containsEntry("target_type", "ENDPOINT");
          assertThat(row).containsEntry("target_id", endpoint);
          assertThat(row).containsEntry("actor_type", "USER");
          assertThat(row).containsEntry("actor_user_id", team.developer().id());
          assertThat(row.get("details").toString()).isEqualTo("{}");
          assertThat(row.get("request_id")).isNotNull();
        });
    assertThat(auditProjects(team.organization())).containsExactly(team.project());
  }

  @Test
  void givenViewer_whenCreateEndpointThroughConsole_then403AndNoEndpoint() throws Exception {
    // Given
    Team team = team();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            fixtures.token(team.viewer()),
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}");

    // Then: viewers hold ENDPOINT_READ only
    OpenApiContract.expect(response, 403);
    assertThat(mapper.readTree(response.body()).path("type").asString())
        .isEqualTo("urn:hookrelay:problem:insufficient-role");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(resources.liveEndpoints(team.project())).isZero();
  }

  @Test
  void
      givenOrganizationDeactivatedAfterAuthorization_whenConsoleCreateEndpoint_then404AndNoEndpoint()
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
        .authorizeProject(team.developer().id(), team.project(), Permission.ENDPOINT_WRITE);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            token,
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}");

    // Then: the mutation listener's first lock re-checks deactivated_at IS NULL, so it is a 404
    // and no endpoint exists
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Project not found");
    assertThat(response.body()).doesNotContain("whsec_");
    assertThat(resources.liveEndpoints(team.project())).isZero();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    Mockito.verify(access)
        .authorizeProject(team.developer().id(), team.project(), Permission.ENDPOINT_WRITE);
  }

  @Test
  void givenSigningKeyMissing_whenConsoleCreateEndpoint_then503SigningUnavailable()
      throws Exception {
    // Given: an endpoint of the project, then a signing service without a key
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    doReturn(false).when(signing).isConfigured();
    Map<String, Integer> before = fixtures.rowCounts();
    String token = fixtures.token(team.developer());

    // When: the two endpoint operations that issue a secret
    HttpResponse<String> created =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            token,
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}");
    HttpResponse<String> rotated =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints/" + endpoint + "/rotate-secret"),
            token,
            null);

    // Then: the twin's SigningUnavailable 503 with Retry-After 5, and nothing written
    for (HttpResponse<String> response : List.of(created, rotated)) {
      OpenApiContract.expect(response, 503);
      OpenApiContract.expectExample(response, "SigningUnavailable");
      assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
      assertThat(response.body()).doesNotContain("whsec_");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenDuplicateUrl_whenCreateOrUpdateThroughConsole_then409ConsoleConflict()
      throws Exception {
    // Given: two endpoints of the project
    Team team = team();
    String token = fixtures.token(team.developer());
    String url = ProjectResourceFixtures.newUrl();
    HttpResponse<String> first =
        http.send(
            "POST", consolePath(team.project(), "/endpoints"), token, "{\"url\": \"" + url + "\"}");
    OpenApiContract.expect(first, 201);
    UUID other = resources.endpoint(team.project());
    Map<String, Integer> before = fixtures.rowCounts();

    // When: a second endpoint with the first one's URL, and the other endpoint moved to it
    HttpResponse<String> created =
        http.send(
            "POST", consolePath(team.project(), "/endpoints"), token, "{\"url\": \"" + url + "\"}");
    HttpResponse<String> updated =
        http.send(
            "PATCH",
            consolePath(team.project(), "/endpoints/" + other),
            token,
            "{\"url\": \"" + url + "\"}");
    HttpResponse<String> machineCreated =
        machine.send(
            "POST", "/v1/endpoints", team.key().rawKey(), "{\"url\": \"" + url + "\"}", Map.of());

    // Then: the twin's 409 problem with the console's headers, no second audit row
    OpenApiContract.expect(created, 409);
    OpenApiContract.expectExample(created, "ConsoleConflict");
    OpenApiContract.expect(updated, 409);
    OpenApiContract.expect(machineCreated, 409);
    assertThat(problem(created)).isEqualTo(problem(machineCreated));
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.auditRows(team.organization())).hasSize(1);
  }

  @Test
  void givenUnsupportedContentType_whenWritingThroughConsole_then415ConsoleUnsupportedMediaType()
      throws Exception {
    // Given
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    String token = fixtures.token(team.developer());
    Map<String, Integer> before = fixtures.rowCounts();

    // When: a text/plain body on the create and update mirrors
    List<HttpResponse<String>> responses = new ArrayList<>();
    for (String[] call :
        List.of(
            new String[] {"POST", consolePath(team.project(), "/endpoints")},
            new String[] {"PATCH", consolePath(team.project(), "/endpoints/" + endpoint)})) {
      responses.add(sendText(call[0], call[1], token));
    }

    // Then: the documented 415 with Accept, and nothing written
    for (HttpResponse<String> response : responses) {
      OpenApiContract.expect(response, 415);
      OpenApiContract.expectExample(response, "ConsoleUnsupportedMediaType");
      assertThat(response.headers().firstValue("Accept")).isPresent();
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenInvalidUrlOrEventType_whenWritingThroughConsole_then400SameProblemAsMachineApi()
      throws Exception {
    // Given
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    String token = fixtures.token(team.developer());
    Map<String, Integer> before = fixtures.rowCounts();

    // When: a URL the SSRF policy refuses (not HTTPS), and a canonical but invalid event type,
    // on both APIs
    String plainHttp = "{\"url\": \"http://8.8.8.8/hook\"}";
    HttpResponse<String> consoleUrl =
        http.send("POST", consolePath(team.project(), "/endpoints"), token, plainHttp);
    HttpResponse<String> machineUrl =
        machine.send("POST", "/v1/endpoints", team.key().rawKey(), plainHttp, Map.of());
    String subscription = "/endpoints/" + endpoint + "/subscriptions/Order.Created";
    HttpResponse<String> consoleType =
        http.send("PUT", consolePath(team.project(), subscription), token, null);
    HttpResponse<String> machineType =
        machine.send("PUT", "/v1" + subscription, team.key().rawKey(), null, Map.of());

    // Then: the twin's problem, with the console's headers on the console's
    OpenApiContract.expect(consoleUrl, 400);
    OpenApiContract.expect(machineUrl, 400);
    OpenApiContract.expect(consoleType, 400);
    OpenApiContract.expect(machineType, 400);
    assertThat(problem(consoleUrl)).isEqualTo(problem(machineUrl));
    assertThat(problem(consoleType)).isEqualTo(problem(machineType));
    assertThat(consoleType.headers().allValues("Cache-Control")).containsExactly("no-store");
    assertThat(machineType.headers().firstValue("Cache-Control")).isEmpty();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void
      givenPercentEncodedPathVariable_whenConsoleMirrorCalled_then400PathRejectedNotTwinValidationProblem()
          throws Exception {
    // Given: an event type whose first letter is percent-encoded ("%4F" is "O"), invalid as a
    // value (upper case) and non-canonical as a console path
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    String subscription = "/endpoints/" + endpoint + "/subscriptions/%4Frder.created";
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> console =
        http.send(
            "PUT", consolePath(team.project(), subscription), fixtures.token(team.owner()), null);
    HttpResponse<String> twin =
        machine.send("PUT", "/v1" + subscription, team.key().rawKey(), null, Map.of());

    // Then: the console refuses the path itself (step A.2's raw-URI check, before the handler)
    // with the PathRejected problem; the machine twin decodes it and validates the event type
    assertThat(console.statusCode()).as(console.body()).isEqualTo(400);
    OpenApiContract.expectExample(console, "PathRejected");
    assertThat(console.headers().allValues("Cache-Control")).containsExactly("no-store");
    OpenApiContract.expect(twin, 400);
    assertThat(mapper.readTree(twin.body()).path("detail").asString())
        .isEqualTo(
            "eventType must be lowercase and contain only letters, numbers, dots, underscores or"
                + " hyphens");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  // ==================== READS: THE TWIN'S BODY (M.2) ====================

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "/endpoints?page=0&size=2",
        "/endpoints?page=1&size=2",
        "/endpoints/{endpointId}",
        "/endpoints/{endpointId}/subscriptions?page=0&size=2",
        "/endpoints/{endpointId}/subscriptions?page=1&size=2"
      })
  void givenEndpointsAndSubscriptions_whenReadThroughConsoleAndMachineApi_thenSameBodies(
      String route) throws Exception {
    // Given: three endpoints, one of them disabled, and three subscriptions of the first
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    resources.endpoint(team.project());
    resources.disabledEndpoint(team.project());
    for (String eventType : List.of("order.created", "order.paid", "refund.issued")) {
      resources.subscribe(team.project(), endpoint, eventType);
    }
    String path = route.replace("{endpointId}", endpoint.toString());

    // When: a viewer through the console, and the project's key through the machine API
    HttpResponse<String> console =
        http.get(consolePath(team.project(), path), fixtures.token(team.viewer()));
    HttpResponse<String> twin = machine.get("/v1" + path, team.key().rawKey());

    // Then: the same JSON body for the same project and query
    OpenApiContract.expect(console, 200);
    OpenApiContract.expect(twin, 200);
    assertThat(mapper.readTree(console.body())).isEqualTo(mapper.readTree(twin.body()));
    assertThat(console.headers().allValues("Cache-Control")).containsExactly("no-store");
  }

  @Test
  void givenEndpointOfOtherProject_whenFetchedUnderAuthorizedProject_then404() throws Exception {
    // Given: a second project of the same organization with an endpoint
    Team team = team();
    UUID otherProject = fixtures.project(team.organization(), "Refunds");
    UUID foreign = resources.endpoint(otherProject);

    // When: the authorized project with the other project's endpoint
    HttpResponse<String> response =
        http.get(
            consolePath(team.project(), "/endpoints/" + foreign), fixtures.token(team.owner()));
    HttpResponse<String> twin = machine.get("/v1/endpoints/" + foreign, team.key().rawKey());

    // Then: the twin's 404, which names only the ID the caller sent
    OpenApiContract.expect(response, 404);
    OpenApiContract.expect(twin, 404);
    assertThat(problem(response)).isEqualTo(problem(twin));
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("Endpoint not found: " + foreign);
    assertThat(response.body()).doesNotContain("Refunds", "https://");
  }

  // ==================== MUTATIONS AND THE AUDIT LOG (M.4) ====================

  @Test
  void givenDeveloper_whenEveryEndpointMutationThroughConsole_thenOneAuditRowEachExceptNoOps()
      throws Exception {
    // Given
    Team team = team();
    String token = fixtures.token(team.developer());
    HttpResponse<String> created =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            token,
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}");
    OpenApiContract.expect(created, 201);
    UUID endpoint = UUID.fromString(mapper.readTree(created.body()).path("id").asString());
    String path = consolePath(team.project(), "/endpoints/" + endpoint);

    // When: every mutation, each no-op right after the change it repeats
    HttpResponse<String> updated =
        http.send("PATCH", path, token, "{\"description\": \"Order events\"}");
    HttpResponse<String> disabled = http.send("POST", path + "/disable", token, null);
    HttpResponse<String> disabledAgain = http.send("POST", path + "/disable", token, null);
    HttpResponse<String> enabled = http.send("POST", path + "/enable", token, null);
    HttpResponse<String> enabledAgain = http.send("POST", path + "/enable", token, null);
    HttpResponse<String> rotated = http.send("POST", path + "/rotate-secret", token, null);
    HttpResponse<String> subscribed =
        http.send("PUT", path + "/subscriptions/order.created", token, null);
    HttpResponse<String> subscribedAgain =
        http.send("PUT", path + "/subscriptions/order.created", token, null);
    HttpResponse<String> unsubscribed =
        http.send("DELETE", path + "/subscriptions/order.created", token, null);
    HttpResponse<String> deleted = http.delete(path, token);

    // Then: the twins' statuses and bodies, never stored
    OpenApiContract.expect(updated, 200);
    OpenApiContract.expect(disabled, 200);
    OpenApiContract.expect(disabledAgain, 200);
    OpenApiContract.expect(enabled, 200);
    OpenApiContract.expect(enabledAgain, 200);
    OpenApiContract.expect(rotated, 200);
    OpenApiContract.expect(subscribed, 201);
    OpenApiContract.expect(subscribedAgain, 200);
    OpenApiContract.expect(unsubscribed, 204);
    OpenApiContract.expect(deleted, 204);
    assertThat(mapper.readTree(updated.body()).path("description").asString())
        .isEqualTo("Order events");
    assertThat(mapper.readTree(rotated.body()).path("signingSecret").asString())
        .matches(SIGNING_SECRET);
    for (HttpResponse<String> response :
        List.of(disabled, enabled, unsubscribed, deleted, subscribed)) {
      assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    }
    // Then: one audit row per change, in order, none for the three no-ops; subscriptions record
    // the validated event type and nothing records a URL or a secret
    List<Map<String, Object>> rows = fixtures.auditRows(team.organization());
    assertThat(rows)
        .extracting(row -> row.get("action"))
        .containsExactly(
            "ENDPOINT_CREATED",
            "ENDPOINT_UPDATED",
            "ENDPOINT_DISABLED",
            "ENDPOINT_ENABLED",
            "ENDPOINT_SECRET_ROTATED",
            "SUBSCRIPTION_ADDED",
            "SUBSCRIPTION_REMOVED",
            "ENDPOINT_DELETED");
    assertThat(rows)
        .allSatisfy(row -> {
          assertThat(row).containsEntry("target_type", "ENDPOINT");
          assertThat(row).containsEntry("target_id", endpoint);
          assertThat(row).containsEntry("actor_user_id", team.developer().id());
          assertThat(row.get("details").toString()).doesNotContain("https", "whsec_");
        });
    assertThat(rows.get(5).get("details").toString())
        .isEqualTo("{\"eventType\": \"order.created\"}");
    assertThat(rows.get(6).get("details").toString())
        .isEqualTo("{\"eventType\": \"order.created\"}");
    // Then: the endpoint's own rotation audit is the twin's, unchanged
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM endpoint_audit_events WHERE endpoint_id = ?",
                Integer.class,
                endpoint))
        .isOne();
  }

  @Test
  void givenNoOpPatches_whenSentThroughConsole_then200WithoutAuditRowOrOrganizationLock()
      throws Exception {
    // Given: an endpoint with a description, and another transaction holding the organization
    // row, which every console mutation locks first
    Team team = team();
    String token = fixtures.token(team.developer());
    UUID endpoint = createEndpoint(team, token, "Order events");
    String path = consolePath(team.project(), "/endpoints/" + endpoint);
    String before =
        jdbc.queryForObject(
            "SELECT updated_at::text FROM endpoints WHERE id = ?", String.class, endpoint);
    int auditRows = fixtures.auditRows(team.organization()).size();

    // The holder closes first (resources close in reverse order), so its rollback releases the
    // lock before the executor waits for a request that might still be blocked on it
    try (ExecutorService requests = Executors.newSingleThreadExecutor();
        Connection holder = jdbc.getDataSource().getConnection()) {
      holder.setAutoCommit(false);
      try (PreparedStatement lock =
          holder.prepareStatement("SELECT 1 FROM organizations WHERE id = ? FOR UPDATE")) {
        lock.setObject(1, team.organization());
        lock.executeQuery().close();
      }

      // When: patches that change nothing: no field, and the current values again
      List<HttpResponse<String>> responses = new ArrayList<>();
      for (String body : List.of("{}", "{\"description\": \"Order events\", \"enabled\": true}")) {
        Future<HttpResponse<String>> patch =
            requests.submit(() -> http.send("PATCH", path, token, body));
        responses.add(patch.get(10, TimeUnit.SECONDS));
      }
      holder.rollback();

      // Then: answered while the organization row is held, so no mutation lock was taken; the
      // endpoint is returned unchanged, with no write and no audit row
      for (HttpResponse<String> response : responses) {
        OpenApiContract.expect(response, 200);
        assertThat(mapper.readTree(response.body()).path("description").asString())
            .isEqualTo("Order events");
      }
    }
    assertThat(fixtures.auditRows(team.organization())).hasSize(auditRows);
    assertThat(
            jdbc.queryForObject(
                "SELECT updated_at::text FROM endpoints WHERE id = ?", String.class, endpoint))
        .isEqualTo(before);
  }

  @Test
  void givenEnabledFlagPatches_whenSentThroughConsole_thenAuditedAsDisabledAndEnabled()
      throws Exception {
    // Given
    Team team = team();
    String token = fixtures.token(team.developer());
    UUID endpoint = createEndpoint(team, token, null);
    String path = consolePath(team.project(), "/endpoints/" + endpoint);

    // When: PATCH flips the flag twice, then changes the description and disables together
    HttpResponse<String> disabled = http.send("PATCH", path, token, "{\"enabled\": false}");
    HttpResponse<String> enabled = http.send("PATCH", path, token, "{\"enabled\": true}");
    HttpResponse<String> both =
        http.send("PATCH", path, token, "{\"description\": \"Paused\", \"enabled\": false}");

    // Then: the same actions as POST .../disable and .../enable, and an update row for the
    // description only
    OpenApiContract.expect(disabled, 200);
    OpenApiContract.expect(enabled, 200);
    OpenApiContract.expect(both, 200);
    assertThat(mapper.readTree(both.body()).path("enabled").asBoolean()).isFalse();
    List<Object> actions =
        fixtures.auditRows(team.organization()).stream().map(row -> row.get("action")).toList();
    assertThat(actions).hasSize(5);
    assertThat(actions.subList(0, 3))
        .containsExactly("ENDPOINT_CREATED", "ENDPOINT_DISABLED", "ENDPOINT_ENABLED");
    // the last patch's two rows share its transaction's timestamp, so their order is not defined
    assertThat(actions.subList(3, 5))
        .containsExactlyInAnyOrder("ENDPOINT_UPDATED", "ENDPOINT_DISABLED");
  }

  @Test
  void givenMachineRequest_whenEndpointCreated_thenNoOrganizationAuditRow() throws Exception {
    // Given: the console is enabled and the project belongs to an organization with members
    Team team = team();
    String key = team.key().rawKey();

    // When: the machine API makes every kind of endpoint change
    HttpResponse<String> created =
        machine.send(
            "POST",
            "/v1/endpoints",
            key,
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}",
            Map.of());
    OpenApiContract.expect(created, 201);
    String path = "/v1/endpoints/" + mapper.readTree(created.body()).path("id").asString();
    List<HttpResponse<String>> changes =
        List.of(
            machine.send("PATCH", path, key, "{\"description\": \"machine\"}", Map.of()),
            machine.send("POST", path + "/disable", key, null, Map.of()),
            machine.send("POST", path + "/enable", key, null, Map.of()),
            machine.send("POST", path + "/rotate-secret", key, null, Map.of()),
            machine.send("PUT", path + "/subscriptions/order.created", key, null, Map.of()),
            machine.send("DELETE", path + "/subscriptions/order.created", key, null, Map.of()),
            machine.send("DELETE", path, key, null, Map.of()));

    // Then: the machine statuses as before, and not one organization audit row
    assertThat(changes)
        .extracting(HttpResponse::statusCode)
        .containsExactly(200, 200, 200, 200, 201, 204, 204);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organization_audit_events", Integer.class))
        .isZero();
  }

  @Test
  void givenEndpointAtSubscriptionLimit_whenSubscribeThroughConsole_then409AndNoAuditRow()
      throws Exception {
    // Given: an endpoint with the most subscriptions this context allows
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    for (int index = 0; index < SUBSCRIPTION_LIMIT; index++) {
      resources.subscribe(team.project(), endpoint, "order.type" + index);
    }
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send(
            "PUT",
            consolePath(team.project(), "/endpoints/" + endpoint + "/subscriptions/order.extra"),
            fixtures.token(team.developer()),
            null);
    HttpResponse<String> twin =
        machine.send(
            "PUT",
            "/v1/endpoints/" + endpoint + "/subscriptions/order.extra",
            team.key().rawKey(),
            null,
            Map.of());

    // Then: the twin's 409, nothing written
    OpenApiContract.expect(response, 409);
    OpenApiContract.expect(twin, 409);
    assertThat(problem(response)).isEqualTo(problem(twin));
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void
      givenConsoleDeletionPausedBeforeItsAuditRow_whenMachineCreatesTheSameUrl_thenNoDeadlockAndBothSucceed()
          throws Exception {
    // Given: an endpoint, and a console deletion of it paused inside its transaction after the
    // soft delete, right before its audit row (whose composite foreign key checks the project row)
    Team team = team();
    String url = ProjectResourceFixtures.newUrl();
    UUID endpoint = endpointService.createEndpoint(team.project(), url, "racing").endpoint().id();
    String token = fixtures.token(team.developer());
    CountDownLatch paused = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    Mockito.doAnswer(
            invocation -> {
              paused.countDown();
              assertThat(resume.await(20, TimeUnit.SECONDS)).isTrue();
              return invocation.callRealMethod();
            })
        .when(audit)
        .record(
            eq(team.organization()),
            eq(team.project()),
            eq(AuditAction.ENDPOINT_DELETED),
            eq(AuditTargetType.ENDPOINT),
            eq(endpoint),
            any());

    try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
      Future<HttpResponse<String>> deletion =
          requests.submit(
              () -> http.delete(consolePath(team.project(), "/endpoints/" + endpoint), token));
      assertThat(paused.await(20, TimeUnit.SECONDS)).isTrue();

      // When: the machine client creates an endpoint with the same URL while the deletion holds
      // its rows, and waits for one of the deletion's locks; then the deletion continues
      Future<HttpResponse<String>> creation =
          requests.submit(() ->
              machine.send(
                  "POST",
                  "/v1/endpoints",
                  team.key().rawKey(),
                  "{\"url\": \"" + url + "\"}",
                  Map.of()));
      Poll.until(
          Duration.ofSeconds(10),
          "the machine creation waits for a lock of the paused console deletion",
          () -> lockWaiters() >= 1);
      resume.countDown();
      HttpResponse<String> deleted = deletion.get(30, TimeUnit.SECONDS);
      HttpResponse<String> created = creation.get(30, TimeUnit.SECONDS);

      // Then: no deadlock: the console deletion took the project row's key-share lock with its
      // first lock, and the creation's project row lock (FOR NO KEY UPDATE since the second ADR-019
      // amendment of 2026-12-15) does not conflict with it either, so the creation waited for the
      // deletion's commit on the URL; the URL is free again after the deletion, and each change
      // has its audit as before
      assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
      assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
      OpenApiContract.expect(deleted, 204);
      OpenApiContract.expect(created, 201);
    }
    assertThat(fixtures.auditRows(team.organization()))
        .extracting(row -> row.get("action"))
        .containsExactly("ENDPOINT_DELETED");
    assertThat(resources.liveEndpoints(team.project())).isOne();
  }

  // ==================== EVERY MIRRORED ROUTE ====================

  /** The 18 console mirrors of the machine project routes ({@code docs/openapi.yaml}). */
  static Stream<Operation> mirroredRoutes() {
    List<Operation> machineOperations = OpenApiContract.operations(SecurityScheme.API_KEY);
    List<Operation> mirrors =
        OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
            .filter(operation -> operation.pathTemplate().startsWith(PROJECT_PREFIX + "/"))
            .filter(operation ->
                machineOperations.stream()
                    .anyMatch(twin ->
                        twin.method().equals(operation.method())
                            && twin.pathTemplate().equals(twinPath(operation))))
            .toList();
    assertThat(mirrors).hasSize(18);
    return mirrors.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("mirroredRoutes")
  void givenProjectOfOtherOrganization_whenAnyConsoleProjectRoute_then404AndNoRowsChanged(
      Operation operation) throws Exception {
    // Given: the caller owns an organization with a project; another organization's project has an
    // endpoint with a subscription, an event and a dead-lettered delivery
    ConsoleUser caller = fixtures.user("caller");
    UUID own = fixtures.organization("Own", members(caller, "owner"));
    UUID ownProject = fixtures.project(own, "Own project");
    ConsoleUser foreignOwner = fixtures.user("foreign");
    UUID foreign = fixtures.organization("Foreign", members(foreignOwner, "owner"));
    UUID foreignProject = fixtures.project(foreign, "Foreign project");
    DeadLetter foreignResources = resources.deadLetter(foreignProject);
    String token = fixtures.token(caller);
    assertThat(http.get("/v1/console/me", token).statusCode()).isEqualTo(200);
    Map<String, Integer> before = fixtures.rowCounts();
    Map<String, Object> endpointBefore = resources.endpointRow(foreignResources.endpoint());
    Map<String, Object> deliveryBefore = resources.deliveryRow(foreignResources.delivery());

    // When: the other organization's project with its resources, and, for routes with a resource
    // ID, the caller's own project with the other organization's resources
    List<HttpResponse<String>> responses = new ArrayList<>();
    responses.add(send(operation, foreignProject, foreignResources, token));
    if (operation.pathParameters().size() > 1) {
      responses.add(send(operation, ownProject, foreignResources, token));
    }

    // Then: 404 with a fixed detail (or the twin's, naming at most the endpoint ID sent), never
    // 403, never data: only the problem's members, whose instance is the request path; not a row
    // changed anywhere
    String endpoint = foreignResources.endpoint().toString();
    for (HttpResponse<String> response : responses) {
      OpenApiContract.expect(response, 404);
      JsonNode problem = mapper.readTree(response.body());
      assertThat(problem.path("detail").asString())
          .isIn(
              "Project not found",
              "Delivery not found",
              "Event not found",
              "Endpoint not found",
              "Endpoint not found: " + endpoint);
      assertThat(problem.propertyNames())
          .isSubsetOf("type", "title", "status", "detail", "timestamp", "instance");
      assertThat(response.body()).doesNotContain("Foreign", "https://", "whsec_");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(resources.endpointRow(foreignResources.endpoint())).isEqualTo(endpointBefore);
    assertThat(resources.deliveryRow(foreignResources.delivery())).isEqualTo(deliveryBefore);
    assertThat(fixtures.auditRows(foreign)).isEmpty();
  }

  @Test
  void givenUnverifiedEmail_whenCallingMirroredRoutes_then403EmailNotVerified() throws Exception {
    // Given: an owner whose email is not verified (yet), with a project and its resources
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    DeadLetter story = resources.deadLetter(project);
    String token = fixtures.token(owner);
    Map<String, Integer> before = fixtures.rowCounts();
    List<Operation> routes = mirroredRoutes().toList();

    // When / Then: every mirror refuses with the email problem, documented as the 403 itself on
    // reads and as the ConsoleForbidden 403's alternative on changes
    for (Operation operation : routes) {
      HttpResponse<String> response = send(operation, project, story, token);
      OpenApiContract.expect(response, 403);
      assertThat(mapper.readTree(response.body()).path("type").asString())
          .as("%s", operation)
          .isEqualTo("urn:hookrelay:problem:email-not-verified");
    }
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  // ==================== HELPERS ====================

  /** Creates an endpoint through the console and returns its ID. */
  private UUID createEndpoint(Team team, String token, String description) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("url", ProjectResourceFixtures.newUrl());
    if (description != null) {
      body.put("description", description);
    }
    HttpResponse<String> created =
        http.send(
            "POST",
            consolePath(team.project(), "/endpoints"),
            token,
            mapper.writeValueAsString(body));
    OpenApiContract.expect(created, 201);
    return UUID.fromString(mapper.readTree(created.body()).path("id").asString());
  }

  private static String consolePath(UUID project, String suffix) {
    return "/v1/console/projects/" + project + suffix;
  }

  /** The machine path template a console mirror's template stands for. */
  private static String twinPath(Operation mirror) {
    return "/v1" + mirror.pathTemplate().substring(PROJECT_PREFIX.length());
  }

  /** {@code operation} under {@code project} with the given resources, body and replay key. */
  private HttpResponse<String> send(
      Operation operation, UUID project, DeadLetter resources, String token) throws Exception {
    String path =
        operation.path(name ->
            switch (name) {
              case "projectId" -> project.toString();
              case "endpointId" -> resources.endpoint().toString();
              case "eventId" -> resources.event().toString();
              case "deliveryId" -> resources.delivery().toString();
              case "eventType" -> "order.created";
              default -> throw new IllegalArgumentException("Unexpected path variable " + name);
            });
    Map<String, String> headers =
        operation.pathTemplate().endsWith("/replay")
            ? Map.of("Idempotency-Key", "cross-tenant-" + UUID.randomUUID())
            : Map.of();
    return http.send(
        operation.httpMethod(), path, token, ContractRequests.body(operation), headers);
  }

  private HttpResponse<String> sendText(String method, String path, String token) throws Exception {
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
              .timeout(Duration.ofSeconds(20))
              .header("Authorization", "Bearer " + token)
              .header("Content-Type", "text/plain")
              .method(method, HttpRequest.BodyPublishers.ofString("url=https://8.8.8.8/x"))
              .build();
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  /** The problem's type, title, status, detail and field errors (not its time or path). */
  private Map<String, Object> problem(HttpResponse<String> response) throws Exception {
    JsonNode body = mapper.readTree(response.body());
    return Map.of(
        "type", body.path("type").asString(),
        "title", body.path("title").asString(),
        "status", body.path("status").asInt(),
        "detail", body.path("detail").asString(),
        "errors", body.path("errors").toString());
  }

  /** The backends of this context's database that wait for a lock. */
  private int lockWaiters() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
            + " AND wait_event_type = 'Lock'",
        Integer.class);
  }

  private List<UUID> auditProjects(UUID organization) {
    return jdbc.queryForList(
        "SELECT project_id FROM organization_audit_events WHERE organization_id = ?",
        UUID.class,
        organization);
  }
}
