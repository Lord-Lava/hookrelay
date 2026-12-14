package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.email.EmailContexts;
import com.hookrelay.testsupport.email.InvitationMailbox;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin.TestUser;
import com.hookrelay.testsupport.keycloak.KeycloakHttp;
import com.hookrelay.testsupport.keycloak.KeycloakSessions;
import com.hookrelay.testsupport.keycloak.KeycloakSessions.Tokens;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import java.io.IOException;
import java.net.http.HttpResponse;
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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Identity failure injection S-A4 and S-A5 of {@code docs/verification/phase-a-identity.md} section
 * 8 (handed to remediation step R9.1): a membership removed or a role lowered while the member's
 * session is active, and an organization deactivated while its API key ingests events.
 *
 * <p>Every user is a real Keycloak user signed in through the code flow with PKCE ({@link
 * KeycloakSessions}), and every change is made through the console API with the owner's real token:
 * the organization, the invitation and its acceptance, the project, the API key, the member
 * removal, the role change and the deactivation. The backend runs on a random port with the console
 * enabled and the whole delivery engine against the loopback TLS receiver ({@link
 * AbstractDispatcherEnabledIntegrationTest}); only the endpoint is created through the production
 * endpoint service, because the receiver's ephemeral port must be stored in its URL (ruling X-01).
 * Raw API keys, invitation tokens and access tokens are never printed.
 */
@Tag(Tags.E2E)
@Tag(Tags.FAILURE_INJECTION)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleMembershipFailureInjectionTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final String ME = "/v1/console/me";
  private static final String ORGANIZATIONS = "/v1/console/organizations";
  private static final String INSUFFICIENT_ROLE = "urn:hookrelay:problem:insufficient-role";
  private static final String DASHBOARD_SECRET = KeycloakHttp.randomSecret();
  private static final String BACKEND_ADMIN_SECRET = KeycloakHttp.randomSecret();
  private static final int LOAD_THREADS = 2;
  private static final int ACCEPTED_BEFORE_DEACTIVATION = 10;
  private static final int REFUSED_PER_THREAD_AFTER = 3;
  private static final Duration LOAD_BOUND = Duration.ofSeconds(60);

  private static KeycloakAdmin admin;
  private static KeycloakSessions sessions;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.enabled", () -> "true");
    registry.add("hookrelay.console.oidc.issuer", () -> KeycloakSessions.ISSUER);
    registry.add(
        "hookrelay.console.oidc.jwks-uri",
        () -> KeycloakTestContainer.BACKCHANNEL + KeycloakSessions.CERTS_PATH);
    registry.add(
        "hookrelay.console.keycloak-admin.base-url", () -> KeycloakTestContainer.BACKCHANNEL);
    registry.add("hookrelay.console.keycloak-admin.client-secret", () -> BACKEND_ADMIN_SECRET);
    // Invitations reach the invitee by email only (docs/EMAIL_PLAN.md E3)
    EmailContexts.enableCapture(registry);
  }

  @BeforeAll
  static void configureRealm() throws Exception {
    KeycloakTestContainer keycloak = KeycloakTestContainer.instance();
    admin = new KeycloakAdmin(keycloak);
    KeycloakSessions.configureRealm(admin, DASHBOARD_SECRET, BACKEND_ADMIN_SECRET);
    sessions = new KeycloakSessions(keycloak, DASHBOARD_SECRET);
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EmailContentCipher emailCipher;
  @Autowired private EndpointService endpoints;
  @Autowired private EndpointSubscriptionService subscriptions;
  @Autowired private EventIngestionService ingestion;

  private ConsoleHttp console;
  private MachineHttp machine;
  private DeliveryScenario scenario;
  private ExecutorService load;

  @BeforeEach
  void clients() {
    console = new ConsoleHttp(port);
    machine = new MachineHttp(port);
    scenario = new DeliveryScenario(jdbc, endpoints, subscriptions, ingestion, mapper, receiver);
    load = Executors.newFixedThreadPool(LOAD_THREADS);
  }

  @AfterEach
  void closeClients() {
    BoundedShutdown.stopOrFail(load, Duration.ofSeconds(10));
    console.close();
    machine.close();
  }

  // ==================== S-A4: MEMBERSHIP CHANGED MID-SESSION ====================

  @Test
  void givenMemberRemovedMidSession_whenSameTokenUsed_then404AndOrganizationGoneFromMe()
      throws Exception {
    // Given: a developer of the owner's organization, signed in, who also owns an organization
    // of its own
    Party owner = signedIn();
    Party member = signedIn();
    UUID organization = createOrganization(owner, "R91 S-A4 removal");
    UUID ownOrganization = createOrganization(member, "R91 S-A4 own");
    join(owner, member, organization, "developer");
    OpenApiContract.expect(console.get(ORGANIZATIONS + "/" + organization, member.token()), 200);

    // When: the owner removes the member; the member keeps its still valid access token
    OpenApiContract.expect(
        console.delete(
            ORGANIZATIONS + "/" + organization + "/members/" + member.userId(), owner.token()),
        204);

    // Then: the member's next request to that organization is 404, with the same token; its own
    // organization is unaffected; /me no longer lists the organization; the audit log has it
    HttpResponse<String> removed = console.get(ORGANIZATIONS + "/" + organization, member.token());
    OpenApiContract.expect(removed, 404);
    OpenApiContract.expect(
        console.get(ORGANIZATIONS + "/" + organization + "/members", member.token()), 404);
    OpenApiContract.expect(console.get(ORGANIZATIONS + "/" + ownOrganization, member.token()), 200);
    assertThat(membershipsOf(member))
        .doesNotContain(organization.toString())
        .contains(ownOrganization.toString());
    assertThat(auditActions(organization)).contains("MEMBERSHIP_REMOVED");
  }

  @Test
  void givenRoleLoweredMidSession_whenSameTokenUsed_then403InsufficientRoleAndReadsStillAllowed()
      throws Exception {
    // Given: a developer of the owner's organization, who may create API keys in its project
    Party owner = signedIn();
    Party member = signedIn();
    UUID organization = createOrganization(owner, "R91 S-A4 role");
    UUID project = createProject(owner, organization, "r91-sa4");
    join(owner, member, organization, "developer");
    OpenApiContract.expect(createApiKey(member, project, "before-lowering"), 201);

    // When: the owner lowers the member to viewer; the member keeps its access token
    OpenApiContract.expect(
        console.send(
            "PATCH",
            ORGANIZATIONS + "/" + organization + "/members/" + member.userId(),
            owner.token(),
            "{\"role\":\"viewer\"}"),
        200);

    // Then: the next write of the same token is 403 insufficient-role; reads are still allowed
    HttpResponse<String> refused = createApiKey(member, project, "after-lowering");
    OpenApiContract.expect(refused, 403);
    assertThat(mapper.readTree(refused.body()).path("type").asString())
        .isEqualTo(INSUFFICIENT_ROLE);
    OpenApiContract.expect(console.get("/v1/console/projects/" + project, member.token()), 200);
    assertThat(auditActions(organization)).contains("MEMBERSHIP_ROLE_CHANGED");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM api_keys WHERE project_id = ? AND name = 'after-lowering'",
                Long.class,
                project))
        .isZero();
  }

  // ==================== S-A5: ORGANIZATION DEACTIVATED DURING INGESTION ====================

  @Test
  void
      givenOrganizationDeactivatedDuringIngestion_whenLoadContinues_thenAcceptedEventsDeliveredAndLaterRequestsRefused()
          throws Exception {
    // Given: an organization with a project, an API key created through the console and an
    // endpoint on the TLS receiver; a load generator ingesting with the key
    Party owner = signedIn();
    String name = "R91 S-A5 " + UUID.randomUUID().toString().substring(0, 8);
    UUID organization = createOrganization(owner, name);
    UUID project = createProject(owner, organization, "r91-sa5");
    HttpResponse<String> created = createApiKey(owner, project, "load");
    OpenApiContract.expect(created, 201);
    String apiKey = mapper.readTree(created.body()).path("secret").asString();
    String path = "/r91/sa5";
    receiver.script(path).defaultResponse(ScriptedResponse.status(200));
    scenario.register(project, path);
    AtomicLong deactivatedAt = new AtomicLong(Long.MAX_VALUE);
    AtomicLong accepted = new AtomicLong();
    CountDownLatch enoughAccepted = new CountDownLatch(ACCEPTED_BEFORE_DEACTIVATION);
    // Each generator must have had a request accepted before the deactivation, so that each one's
    // sequence starts with a 202 and the per-generator ordering below is meaningful
    CountDownLatch everyGeneratorAccepted = new CountDownLatch(LOAD_THREADS);
    List<Future<List<Sent>>> generators = new ArrayList<>();
    for (int thread = 0; thread < LOAD_THREADS; thread++) {
      int generator = thread;
      generators.add(
          load.submit(() ->
              generate(
                  generator,
                  apiKey,
                  deactivatedAt,
                  accepted,
                  enoughAccepted,
                  everyGeneratorAccepted)));
    }

    // When: the owner deactivates the organization while the load runs
    assertThat(enoughAccepted.await(LOAD_BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(everyGeneratorAccepted.await(LOAD_BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    HttpResponse<String> deactivation =
        console.send(
            "POST",
            ORGANIZATIONS + "/" + organization + "/deactivate",
            owner.token(),
            mapper.writeValueAsString(Map.of("confirmName", name)));
    deactivatedAt.set(System.nanoTime());
    OpenApiContract.expect(deactivation, 200);
    List<Sent> sent = new ArrayList<>();
    for (Future<List<Sent>> generator : generators) {
      sent.addAll(generator.get(LOAD_BOUND.toSeconds(), TimeUnit.SECONDS));
    }

    // Then: only 202 and 401, never 5xx; per generator every 202 precedes every 401; every
    // request sent after the deactivation answered is 401
    assertThat(sent).extracting(Sent::status).containsOnly(202, 401);
    for (Sent request : sent) {
      OpenApiContract.expect(request.response(), request.status());
    }
    for (int thread = 0; thread < LOAD_THREADS; thread++) {
      int generator = thread;
      List<Integer> statuses =
          sent.stream()
              .filter(request -> request.generator() == generator)
              .map(Sent::status)
              .toList();
      int firstRefused = statuses.indexOf(401);
      assertThat(firstRefused).isPositive();
      assertThat(statuses.subList(firstRefused, statuses.size())).containsOnly(401);
    }
    assertThat(sent.stream().filter(request -> request.sentAt() > deactivatedAt.get()))
        .isNotEmpty()
        .allSatisfy(request -> assertThat(request.status()).isEqualTo(401));
    // Then: every event answered 202 is delivered (one endpoint each): none was lost
    List<UUID> acceptedEvents =
        sent.stream().filter(request -> request.status() == 202).map(Sent::eventId).toList();
    assertThat(acceptedEvents).doesNotHaveDuplicates();
    Poll.untilEquals(
        DeliveryScenario.DELIVERY_TIMEOUT,
        DeliveryScenario.POLL_INTERVAL,
        "every accepted event of the deactivated organization delivered",
        (long) acceptedEvents.size(),
        () ->
            jdbc.queryForObject(
                "SELECT count(*) FROM deliveries WHERE project_id = ? AND status = 'DELIVERED'",
                Long.class,
                project));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Long.class, project))
        .isEqualTo(acceptedEvents.size());
    // Then: the organization's console routes answer 404
    OpenApiContract.expect(console.get(ORGANIZATIONS + "/" + organization, owner.token()), 404);
    OpenApiContract.expect(console.get("/v1/console/projects/" + project, owner.token()), 404);
    long refused = sent.stream().filter(request -> request.status() == 401).count();
    LoggerFactory.getLogger(ConsoleMembershipFailureInjectionTest.class)
        .info(
            "R9.1 S-A5: requests={} accepted={} delivered={} refused={} 5xx=0",
            sent.size(),
            acceptedEvents.size(),
            acceptedEvents.size(),
            refused);
  }

  // ==================== HELPERS ====================

  /** A signed-in Keycloak user: its access token (never printed) and its HookRelay user ID. */
  private record Party(String token, UUID userId, String email) {
    @Override
    public String toString() {
      return "Party[userId=" + userId + ", token=redacted]";
    }
  }

  /** One request of the load generator; {@link #toString()} prints no body. */
  private record Sent(int generator, long sentAt, HttpResponse<String> response, UUID eventId) {
    int status() {
      return response.statusCode();
    }

    @Override
    public String toString() {
      return "Sent[generator=" + generator + ", status=" + status() + ", eventId=" + eventId + "]";
    }
  }

  private Party signedIn() throws IOException, InterruptedException {
    TestUser user = admin.createVerifiedUser();
    Tokens tokens = sessions.signIn(user);
    HttpResponse<String> me = console.get(ME, tokens.accessToken());
    OpenApiContract.expect(me, 200);
    return new Party(
        tokens.accessToken(),
        UUID.fromString(mapper.readTree(me.body()).path("id").asString()),
        user.email());
  }

  private UUID createOrganization(Party owner, String name)
      throws IOException, InterruptedException {
    HttpResponse<String> created =
        console.send(
            "POST", ORGANIZATIONS, owner.token(), mapper.writeValueAsString(Map.of("name", name)));
    OpenApiContract.expect(created, 201);
    return UUID.fromString(mapper.readTree(created.body()).path("id").asString());
  }

  private UUID createProject(Party owner, UUID organization, String name)
      throws IOException, InterruptedException {
    HttpResponse<String> created =
        console.send(
            "POST",
            ORGANIZATIONS + "/" + organization + "/projects",
            owner.token(),
            mapper.writeValueAsString(Map.of("name", name, "environment", "development")));
    OpenApiContract.expect(created, 201);
    return UUID.fromString(mapper.readTree(created.body()).path("id").asString());
  }

  private HttpResponse<String> createApiKey(Party caller, UUID project, String name)
      throws IOException, InterruptedException {
    return console.send(
        "POST",
        "/v1/console/projects/" + project + "/api-keys",
        caller.token(),
        mapper.writeValueAsString(Map.of("name", name)));
  }

  /** The owner invites the member with {@code role}; the member accepts with its own token. */
  private void join(Party owner, Party member, UUID organization, String role)
      throws IOException, InterruptedException {
    HttpResponse<String> invited =
        console.send(
            "POST",
            ORGANIZATIONS + "/" + organization + "/invitations",
            owner.token(),
            mapper.writeValueAsString(Map.of("email", member.email(), "role", role)));
    OpenApiContract.expect(invited, 201);
    String token =
        new InvitationMailbox(jdbc, emailCipher)
            .token(
                UUID.fromString(
                    mapper.readTree(invited.body()).path("invitation").path("id").asString()));
    OpenApiContract.expect(
        console.send(
            "POST",
            "/v1/console/invitations/accept",
            member.token(),
            mapper.writeValueAsString(Map.of("token", token))),
        200);
  }

  private List<String> membershipsOf(Party party) throws IOException, InterruptedException {
    HttpResponse<String> me = console.get(ME, party.token());
    OpenApiContract.expect(me, 200);
    List<String> organizations = new ArrayList<>();
    for (JsonNode membership : mapper.readTree(me.body()).path("memberships")) {
      organizations.add(membership.path("organizationId").asString());
    }
    return organizations;
  }

  private List<String> auditActions(UUID organization) {
    return jdbc.queryForList(
        "SELECT action FROM organization_audit_events WHERE organization_id = ?",
        String.class,
        organization);
  }

  /**
   * Sends events with {@code apiKey} until this generator has seen {@value
   * #REFUSED_PER_THREAD_AFTER} refusals after the deactivation, or the load bound.
   */
  private List<Sent> generate(
      int generator,
      String apiKey,
      AtomicLong deactivatedAt,
      AtomicLong accepted,
      CountDownLatch enoughAccepted,
      CountDownLatch everyGeneratorAccepted)
      throws IOException, InterruptedException {
    List<Sent> sent = new ArrayList<>();
    boolean firstAccept = true;
    long deadline = System.nanoTime() + LOAD_BOUND.toNanos();
    int refusedAfter = 0;
    while (refusedAfter < REFUSED_PER_THREAD_AFTER && System.nanoTime() < deadline) {
      long sentAt = System.nanoTime();
      HttpResponse<String> response =
          machine.send(
              "POST",
              "/v1/events",
              apiKey,
              "{\"eventType\":\"" + DeliveryScenario.EVENT_TYPE + "\",\"data\":{\"n\":1}}",
              Map.of());
      UUID event =
          response.statusCode() == 202
              ? UUID.fromString(mapper.readTree(response.body()).path("eventId").asString())
              : null;
      sent.add(new Sent(generator, sentAt, response, event));
      if (response.statusCode() == 202) {
        accepted.incrementAndGet();
        enoughAccepted.countDown();
        if (firstAccept) {
          firstAccept = false;
          everyGeneratorAccepted.countDown();
        }
      }
      if (sentAt > deactivatedAt.get()) {
        refusedAfter++;
      }
    }
    return sent;
  }
}
