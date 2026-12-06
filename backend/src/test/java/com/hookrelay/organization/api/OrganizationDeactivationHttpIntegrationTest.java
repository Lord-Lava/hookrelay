package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.user.AccountDeletionNotConfirmedException;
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
import com.hookrelay.testsupport.keycloak.KeycloakAdminStub;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.sql.PsqlProcedure;
import com.hookrelay.testsupport.sql.PsqlProcedure.Result;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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
 * Organization deactivation over real HTTP ({@code docs/AUTH_PLAN.md} step A.7, H.3, I and J;
 * ADR-032): the application on a random port with the console enabled against {@link
 * TestOidcProvider}, {@link KeycloakAdminStub} for the account deletion of a deactivated
 * organization's last owner, real PostgreSQL and RabbitMQ, and the delivery engine running ({@link
 * AbstractDispatcherEnabledIntegrationTest}) so a queued delivery of an accepted event is shown to
 * reach its terminal state after the deactivation.
 *
 * <p>The operator's reactivation and owner assignment run the SQL of {@code
 * docs/identity-operations.md} as written ({@link PsqlProcedure}), so the documented procedure is
 * what is proven. The retry of the queued delivery is made due by moving {@code next_attempt_at},
 * as in {@code EndToEndDeliveryIntegrationTest}; every wait is bounded polling.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrganizationDeactivationHttpIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final KeycloakAdminStub KEYCLOAK = KeycloakAdminStub.start();
  private static final String ORGANIZATIONS = "/v1/console/organizations";
  private static final String ME = "/v1/console/me";
  private static final String NAME = "Acme";
  private static final String MISMATCH = "The confirmation does not match the organization name";
  private static final Path IDENTITY_OPERATIONS = Path.of("../docs/identity-operations.md");
  private static final String OWNER_ASSIGNMENT =
      "Assigning an owner to an organization without one";
  private static final String REACTIVATION = "Reactivating a deactivated organization";
  private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(200);

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    KEYCLOAK.register(registry);
    // One step of 30 minutes: a failed attempt stays RETRY_SCHEDULED until the test makes it due.
    registry.add("hookrelay.delivery.retry.schedule", () -> "30m");
  }

  @AfterAll
  static void stopProviders() {
    OIDC.close();
    KEYCLOAK.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private DataSource dataSource;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;

  private ConsoleFixtures fixtures;
  private ConsoleHttp http;
  private HttpClient machine;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
    machine = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    KEYCLOAK.reset();
    receiver.clearRecordings();
  }

  @AfterEach
  void cleanUp() {
    http.close();
    machine.close();
    fixtures.truncate();
  }

  // ==================== DEACTIVATE ====================

  @Test
  void givenOwner_whenDeactivate_then200KeysRevokedAndMachineApi401() throws Exception {
    // Given: an organization with two projects, three keys (one revoked already), one open and one
    // expired-unrevoked invitation; the owner types the name with surrounding blanks
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    UUID organization = fixtures.organization(NAME, members(owner, "owner", admin, "admin"));
    UUID first = fixtures.project(organization, "First");
    UUID second = fixtures.project(organization, "Second", "production");
    StoredApiKey firstKey = fixtures.apiKey(first, "first");
    StoredApiKey secondKey = fixtures.apiKey(second, "second");
    StoredApiKey earlierRevoked = fixtures.apiKey(first, "earlier");
    jdbc.update(
        "UPDATE api_keys SET revoked_at = now() - interval '1 day' WHERE id = ?",
        earlierRevoked.id());
    Instant earlierRevokedAt = revokedAt(earlierRevoked);
    StoredInvitation pending =
        fixtures.invitation(organization, "pending@example.com", "viewer", owner.id());
    StoredInvitation expired =
        fixtures.expiredInvitation(organization, "expired@example.com", "viewer", owner.id());
    UUID otherOrganization = fixtures.organization("Other", members(owner, "owner"));
    UUID otherProject = fixtures.project(otherOrganization, "Other project");
    StoredApiKey otherKey = fixtures.apiKey(otherProject, "other");
    OpenApiContract.expect(ingest(firstKey, "order.created"), 202);
    String token = fixtures.token(owner);

    // When
    HttpResponse<String> response = deactivate(organization, token, "  " + NAME + "  ");

    // Then: 200 with the counts and the database's deactivation instant
    OpenApiContract.expect(response, 200);
    assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("revokedApiKeys").asInt()).isEqualTo(2);
    assertThat(body.path("revokedInvitations").asInt()).isEqualTo(2);
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT deactivated_at, deactivated_by_user_id FROM organizations WHERE id = ?",
            organization);
    assertThat(row).containsEntry("deactivated_by_user_id", owner.id());
    assertThat(Instant.parse(body.path("deactivatedAt").asString()))
        .isEqualTo(((Timestamp) row.get("deactivated_at")).toInstant());
    // Then: the machine API refuses the organization's keys on the very next request
    OpenApiContract.expect(ingest(firstKey, "order.created"), 401);
    OpenApiContract.expect(ingest(secondKey, "order.created"), 401);
    // Then: every key and open invitation revoked by the owner; the earlier revocation unchanged
    for (StoredApiKey key : List.of(firstKey, secondKey)) {
      assertThat(fixtures.apiKeyRow(key.id()))
          .containsEntry("revoked_by_user_id", owner.id())
          .extractingByKey("revoked_at")
          .isNotNull();
    }
    assertThat(revokedAt(earlierRevoked)).isEqualTo(earlierRevokedAt);
    assertThat(fixtures.openInvitations(organization)).isZero();
    for (StoredInvitation invitation : List.of(pending, expired)) {
      assertThat(fixtures.invitationRow(invitation.id()))
          .containsEntry("revoked_by_user_id", owner.id());
    }
    // Then: one audit row with the counts; memberships stay for the audit and a reactivation
    List<Map<String, Object>> audit = fixtures.auditRows(organization);
    assertThat(audit)
        .singleElement()
        .satisfies(entry ->
            assertThat(entry)
                .containsEntry("action", "ORGANIZATION_DEACTIVATED")
                .containsEntry("target_type", "ORGANIZATION")
                .containsEntry("target_id", organization)
                .containsEntry("actor_type", "USER")
                .containsEntry("actor_user_id", owner.id())
                .containsEntry(
                    "details", "{\"revokedApiKeys\": \"2\", \"revokedInvitations\": \"2\"}"));
    assertThat(fixtures.role(organization, owner.id())).isEqualTo("owner");
    assertThat(fixtures.role(organization, admin.id())).isEqualTo("admin");
    // Then: the console no longer lists or opens it; the owner's other organization is untouched
    JsonNode me = mapper.readTree(http.get(ME, token).body());
    List<String> listed = new ArrayList<>();
    me.path("memberships").forEach(m -> listed.add(m.path("organizationId").asString()));
    assertThat(listed).containsExactly(otherOrganization.toString());
    OpenApiContract.expect(http.get(ORGANIZATIONS + "/" + organization, token), 404);
    OpenApiContract.expect(ingest(otherKey, "order.created"), 202);
  }

  @Test
  void givenAdmin_whenDeactivate_then403() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    UUID organization = fixtures.organization(NAME, members(owner, "owner", admin, "admin"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Project"), "key");
    fixtures.invitation(organization, "pending@example.com", "viewer", owner.id());
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = deactivate(organization, fixtures.token(admin), NAME);

    // Then: the role problem; nothing revoked, nothing audited
    OpenApiContract.expect(response, 403);
    assertThat(mapper.readTree(response.body()).path("type").asString())
        .isEqualTo("urn:hookrelay:problem:insufficient-role");
    assertNothingChanged(organization, key, before);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"confirmName\":\"acme\"}",
        "{\"confirmName\":\"Acme Inc\"}",
        "{\"confirmName\":\"Ac me\"}",
        "{\"confirmName\":\"\"}",
        "{\"confirmName\":null}",
        "{}"
      })
  void givenWrongConfirmName_whenDeactivate_then400AndNothingChanged(String json) throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization(NAME, members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Project"), "key");
    fixtures.invitation(organization, "pending@example.com", "viewer", owner.id());
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("POST", deactivatePath(organization), fixtures.token(owner), json);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(mapper.readTree(response.body()).path("detail").asString()).isEqualTo(MISMATCH);
    assertNothingChanged(organization, key, before);
  }

  @Test
  void givenUnverifiedEmail_whenDeactivate_then403EmailNotVerified() throws Exception {
    // Given: an owner whose email is not verified (yet)
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization(NAME, members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Project"), "key");
    fixtures.invitation(organization, "pending@example.com", "viewer", owner.id());
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = deactivate(organization, fixtures.token(owner), NAME);

    // Then: the documented alternative of the 403
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "EmailNotVerified");
    assertNothingChanged(organization, key, before);
  }

  @Test
  void givenUnsupportedContentType_whenDeactivate_then415ConsoleUnsupportedMediaType()
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization(NAME, members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Project"), "key");
    fixtures.invitation(organization, "pending@example.com", "viewer", owner.id());
    Map<String, Integer> before = fixtures.rowCounts();
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + deactivatePath(organization)))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + fixtures.token(owner))
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofString("confirmName=" + NAME))
            .build();

    // When
    HttpResponse<String> response = machine.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    OpenApiContract.expect(response, 415);
    OpenApiContract.expectExample(response, "ConsoleUnsupportedMediaType");
    assertNothingChanged(organization, key, before);
  }

  // ==================== ACCEPTED WORK ====================

  @Test
  void givenQueuedDeliveries_whenOrganizationDeactivated_thenDeliveriesStillDelivered()
      throws Exception {
    // Given: an accepted event whose delivery failed once and waits for its retry
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization(NAME, members(owner, "owner"));
    UUID project = fixtures.project(organization, "Project");
    StoredApiKey key = fixtures.apiKey(project, "key");
    String path = "/deactivated-" + UUID.randomUUID();
    receiver
        .script(path)
        .enqueue(ScriptedResponse.status(503))
        .defaultResponse(ScriptedResponse.status(200));
    UUID endpoint = registerReceiverEndpoint(project, path, "order.created");
    HttpResponse<String> accepted = ingest(key, "order.created");
    OpenApiContract.expect(accepted, 202);
    UUID event = UUID.fromString(mapper.readTree(accepted.body()).path("eventId").asString());
    awaitDelivery(project, event, "RETRY_SCHEDULED");
    Map<String, Object> endpointBefore = endpointRow(project, endpoint);

    // When: the owner deactivates the organization, then the retry becomes due
    OpenApiContract.expect(deactivate(organization, fixtures.token(owner), NAME), 200);
    OpenApiContract.expect(ingest(key, "order.created"), 401);
    int madeDue =
        jdbc.update(
            "UPDATE deliveries SET next_attempt_at = clock_timestamp()"
                + " WHERE project_id = ? AND event_id = ? AND status = 'RETRY_SCHEDULED'",
            project,
            event);
    assertThat(madeDue).isOne();

    // Then: the dispatcher still delivers it (G1: nothing accepted is dropped); the endpoint and
    // its subscription are untouched
    awaitDelivery(project, event, "DELIVERED");
    assertThat(
            jdbc.queryForObject(
                "SELECT attempt_count FROM deliveries WHERE project_id = ? AND event_id = ?",
                Integer.class,
                project,
                event))
        .isEqualTo(2);
    assertThat(receiver.requests().stream().filter(r -> r.requestTarget().equals(path))).hasSize(2);
    assertThat(endpointRow(project, endpoint)).isEqualTo(endpointBefore);
  }

  // ==================== DEACTIVATED ORGANIZATION ====================

  static Stream<Operation> tenantRoutes() {
    return OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
        .filter(operation ->
            operation.pathParameters().contains("organizationId")
                || operation.pathParameters().contains("projectId"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tenantRoutes")
  void givenDeactivatedOrganization_whenAnyConsoleRoute_then404(Operation operation)
      throws Exception {
    // Given: an organization the owner deactivated, with a project and a member
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser member = fixtures.user("member");
    UUID organization = fixtures.organization(NAME, members(owner, "owner", member, "developer"));
    UUID project = fixtures.project(organization, "Project");
    String token = fixtures.token(owner);
    OpenApiContract.expect(deactivate(organization, token, NAME), 200);
    Map<String, Integer> before = fixtures.rowCounts();
    String path =
        operation.path(name ->
            switch (name) {
              case "organizationId" -> organization.toString();
              case "projectId" -> project.toString();
              case "userId" -> member.id().toString();
              case "eventType" -> "order.created";
              default -> UUID.randomUUID().toString();
            });
    Map<String, String> headers =
        operation.pathTemplate().endsWith("/replay")
            ? Map.of("Idempotency-Key", "deactivated-" + UUID.randomUUID())
            : Map.of();

    // When: the former owner calls the route with its own, well-formed IDs
    HttpResponse<String> response =
        http.send(operation.httpMethod(), path, token, ContractRequests.body(operation), headers);

    // Then: 404 as for an organization that does not exist; not a row changed
    OpenApiContract.expect(response, 404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isIn("Organization not found", "Project not found");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  @Test
  void givenDeactivatedOrganization_whenLastOwnerDeletesAccount_then204() throws Exception {
    // Given: the only owner of an organization it deactivated (an active one would block, 409)
    ConsoleUser owner = keycloakUser(fixtures.user("owner"));
    ConsoleUser member = fixtures.user("member");
    UUID organization = fixtures.organization(NAME, members(owner, "owner", member, "viewer"));
    String token = fixtures.token(owner);
    OpenApiContract.expect(deactivate(organization, token, NAME), 200);

    // When
    HttpResponse<String> response = deleteMe(token);

    // Then: deleted; the organization keeps its other member and has no owner
    OpenApiContract.expect(response, 204);
    assertThat(KEYCLOAK.hasUser(owner.subject())).isFalse();
    assertThat(
            jdbc.queryForObject("SELECT status FROM users WHERE id = ?", String.class, owner.id()))
        .isEqualTo("DELETED");
    assertThat(fixtures.role(organization, owner.id())).isNull();
    assertThat(fixtures.role(organization, member.id())).isEqualTo("viewer");
    assertThat(fixtures.auditRows(organization))
        .extracting(entry -> entry.get("action"))
        .containsExactlyInAnyOrder("ORGANIZATION_DEACTIVATED", "USER_DELETED");
  }

  @Test
  void
      givenDeactivatedOrganizationWithoutOwner_whenOperatorReactivates_thenRefusedUntilActiveOwnerAssigned()
          throws Exception {
    // Given: a deactivated organization whose only owner deleted the account; a revoked key
    ConsoleUser owner = keycloakUser(fixtures.user("owner"));
    UUID organization = fixtures.organization(NAME, members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Project"), "key");
    String ownerToken = fixtures.token(owner);
    OpenApiContract.expect(deactivate(organization, ownerToken, NAME), 200);
    OpenApiContract.expect(deleteMe(ownerToken), 204);
    Map<String, Object> deactivated = organizationRow(organization);
    Map<String, String> variables = new HashMap<>();
    variables.put("organization_id", organization.toString());

    // When: the operator runs the documented reactivation
    List<Result> refused = runProcedure(REACTIVATION, 0, variables);

    // Then: UPDATE 0, nothing changed, the key still revoked
    assertThat(updateCount(refused, "UPDATE organizations")).isZero();
    assertThat(organizationRow(organization)).isEqualTo(deactivated);
    OpenApiContract.expect(ingest(key, "order.created"), 401);

    // When: a verified successor signs in once, the operator finds the organization without an
    // owner and assigns the successor as its owner
    ConsoleUser successor = fixtures.user("successor");
    String successorToken = fixtures.token(successor);
    assertThat(http.get(ME, successorToken).statusCode()).isEqualTo(200);
    List<Result> ownerless = runProcedure(OWNER_ASSIGNMENT, 0, variables);
    variables.put("email", successor.email().toUpperCase(Locale.ROOT));
    List<Result> assigned = runProcedure(OWNER_ASSIGNMENT, 1, variables);

    // Then: listed as ownerless and deactivated; INSERT 0 1 of the owner and its audit row
    assertThat(ownerless.getFirst().rows())
        .anySatisfy(found ->
            assertThat(found)
                .containsEntry("id", organization.toString())
                .extractingByKey("deactivated_at")
                .isNotNull());
    assertThat(variables).containsEntry("user_id", successor.id().toString());
    assertThat(updateCount(assigned, "WITH added AS")).isOne();
    assertThat(fixtures.role(organization, successor.id())).isEqualTo("owner");
    assertThat(organizationRow(organization)).isEqualTo(deactivated);

    // When: the operator runs the reactivation again
    List<Result> reactivated = runProcedure(REACTIVATION, 0, variables);

    // Then: UPDATE 1; the successor opens it; the revoked key stays revoked
    assertThat(updateCount(reactivated, "UPDATE organizations")).isOne();
    assertThat(organizationRow(organization))
        .containsEntry("deactivated_at", null)
        .containsEntry("deactivated_by_user_id", null);
    OpenApiContract.expect(http.get(ORGANIZATIONS + "/" + organization, successorToken), 200);
    OpenApiContract.expect(ingest(key, "order.created"), 401);
    assertThat(fixtures.activeApiKeys(projectOf(organization))).isZero();
    assertThat(fixtures.auditRows(organization))
        .extracting(entry -> entry.get("action") + " " + entry.get("actor_type"))
        .containsExactlyInAnyOrder(
            "ORGANIZATION_DEACTIVATED USER", "USER_DELETED USER", "MEMBERSHIP_ADDED OPERATOR");
  }

  // ==================== HELPERS ====================

  private ConsoleUser keycloakUser(ConsoleUser user) {
    KEYCLOAK.putUser(user.subject(), user.email(), user.emailVerified());
    return user;
  }

  private static String deactivatePath(UUID organization) {
    return ORGANIZATIONS + "/" + organization + "/deactivate";
  }

  private HttpResponse<String> deactivate(UUID organization, String token, String confirmName)
      throws IOException, InterruptedException {
    return http.send(
        "POST",
        deactivatePath(organization),
        token,
        mapper.writeValueAsString(Map.of("confirmName", confirmName)));
  }

  private HttpResponse<String> deleteMe(String token) throws IOException, InterruptedException {
    return http.send(
        "DELETE",
        ME,
        token,
        null,
        Map.of(
            AccountDeletionNotConfirmedException.HEADER,
            AccountDeletionNotConfirmedException.VALUE));
  }

  /** {@code POST /v1/events} with the key. */
  private HttpResponse<String> ingest(StoredApiKey key, String eventType)
      throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/events"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .header("X-Api-Key", key.rawKey())
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"eventType\":\"" + eventType + "\",\"data\":{\"id\":\"order-1\"}}"))
            .build();
    return machine.send(request, HttpResponse.BodyHandlers.ofString());
  }

  /** Registers the receiver path as an endpoint of the project subscribed to {@code eventType}. */
  private UUID registerReceiverEndpoint(UUID project, String path, String eventType) {
    UUID endpoint =
        endpointService.createEndpoint(project, receiverUrl(path), "deactivation").endpoint().id();
    // The receiver's ephemeral port (AbstractDispatcherEnabledIntegrationTest, ruling X-01)
    jdbc.update(
        "UPDATE endpoints SET url = ? WHERE project_id = ? AND id = ?",
        receiverDeliveryUrl(path),
        project,
        endpoint);
    subscriptionService.createOrUpdateSubscription(project, endpoint, eventType);
    return endpoint;
  }

  private void awaitDelivery(UUID project, UUID event, String status) {
    Poll.untilEquals(
        DELIVERY_TIMEOUT,
        POLL_INTERVAL,
        "delivery of event " + event + " reaching " + status,
        status,
        () ->
            jdbc
                .queryForList(
                    "SELECT status FROM deliveries WHERE project_id = ? AND event_id = ?",
                    String.class,
                    project,
                    event)
                .stream()
                .findFirst()
                .orElse(null));
  }

  private Map<String, Object> endpointRow(UUID project, UUID endpoint) {
    return jdbc.queryForMap(
        "SELECT e.url, e.enabled, e.deleted_at, e.updated_at, s.event_type FROM endpoints e"
            + " JOIN endpoint_subscriptions s ON s.endpoint_id = e.id"
            + " WHERE e.project_id = ? AND e.id = ?",
        project,
        endpoint);
  }

  private Map<String, Object> organizationRow(UUID organization) {
    return jdbc.queryForMap(
        "SELECT name, deactivated_at, deactivated_by_user_id, updated_at FROM organizations"
            + " WHERE id = ?",
        organization);
  }

  private UUID projectOf(UUID organization) {
    return jdbc.queryForObject(
        "SELECT id FROM projects WHERE organization_id = ?", UUID.class, organization);
  }

  private Instant revokedAt(StoredApiKey key) {
    return jdbc.queryForObject(
            "SELECT revoked_at FROM api_keys WHERE id = ?", Timestamp.class, key.id())
        .toInstant();
  }

  /**
   * Nothing of the organization changed: still active, its key and its one open invitation not
   * revoked, no row added.
   */
  private void assertNothingChanged(
      UUID organization, StoredApiKey key, Map<String, Integer> before) {
    assertThat(organizationRow(organization)).containsEntry("deactivated_at", null);
    assertThat(fixtures.apiKeyRow(key.id())).containsEntry("revoked_at", null);
    assertThat(fixtures.openInvitations(organization)).isOne();
    assertThat(fixtures.auditRows(organization)).isEmpty();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  /** Runs block {@code index} of the procedure under {@code heading} as {@code psql} would. */
  private List<Result> runProcedure(String heading, int index, Map<String, String> variables)
      throws SQLException {
    String block = PsqlProcedure.sqlBlocks(IDENTITY_OPERATIONS, heading).get(index);
    try (Connection connection = dataSource.getConnection()) {
      return PsqlProcedure.run(connection, block, variables);
    }
  }

  private static int updateCount(List<Result> results, String statementStart) {
    return results.stream()
        .filter(result -> result.statement().startsWith(statementStart))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no statement " + statementStart))
        .updateCount();
  }
}
