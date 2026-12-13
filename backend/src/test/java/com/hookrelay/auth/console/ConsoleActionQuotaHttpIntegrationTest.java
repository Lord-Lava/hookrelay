package com.hookrelay.auth.console;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.hookrelay.console.ConsoleAction;
import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredInvitation;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The console's per-action quotas over real HTTP and PostgreSQL ({@code docs/AUTH_PLAN.md} step
 * A.8, G and J), with the approved default limits and the default request window. Acceptance is
 * charged on attempt, in its own committed statement before the accept transaction, so failed token
 * guesses count and the request holds one pool connection at a time (account deletion is charged on
 * attempt too, {@code AccountDeletionHttpIntegrationTest}); every other action is charged inside
 * its operation's transaction and only when it commits, so a failed key creation or rotation is not
 * charged. Console secret rotations are charged per project and machine rotations never. Every
 * limited action at its quota is 429 {@code console-rate-limited} with nothing changed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleActionQuotaHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final String ACCEPT = "/v1/console/invitations/accept";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HikariDataSource dataSource;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;

  /** The real limiter; one test records the thread's state when acceptance is charged. */
  @MockitoSpyBean private ConsoleActionLimiter actionLimiter;

  /** The real repository; one test records the accept transaction's first lock. */
  @MockitoSpyBean private InvitationRepository invitations;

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

  /** An organization with an owner and a developer, and one project of it. */
  private record Team(UUID organization, UUID project, ConsoleUser owner, ConsoleUser developer) {}

  private Team team() {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser developer = fixtures.user("developer");
    UUID organization =
        fixtures.organization("Acme", members(owner, "owner", developer, "developer"));
    return new Team(organization, fixtures.project(organization, "Payments"), owner, developer);
  }

  // ==================== INVITATION ACCEPTANCE (CHARGE-ON-ATTEMPT) ====================

  @Test
  void givenInvalidInvitationTokens_whenAcceptedTwentyOneTimes_thenLastIs429() throws Exception {
    // Given: a verified user guessing well-formed tokens
    ConsoleUser guesser = fixtures.user("guesser");
    String token = fixtures.token(guesser);

    // When: twenty guesses, each the documented 404
    for (int guess = 0; guess < 20; guess++) {
      HttpResponse<String> invalid = accept(token, ConsoleFixtures.newToken());
      OpenApiContract.expect(invalid, 404);
      OpenApiContract.expectExample(invalid, "InvitationInvalid");
    }
    HttpResponse<String> limited = accept(token, ConsoleFixtures.newToken());

    // Then: every failed guess counted, the twenty-first is refused before it runs
    OpenApiContract.expect(limited, 429);
    OpenApiContract.expectExample(limited, "ConsoleRateLimited");
    assertThat(Integer.parseInt(limited.headers().firstValue("Retry-After").orElseThrow()))
        .isBetween(1, 3600);
    assertThat(count(ConsoleAction.INVITATION_ACCEPT, guesser.id())).isEqualTo(20);
    // Then: within the hour even a valid invitation of the user is refused
    Team team = team();
    StoredInvitation real =
        fixtures.invitation(team.organization(), guesser.email(), "viewer", team.owner().id());
    OpenApiContract.expect(accept(token, real.token()), 429);
    assertThat(fixtures.role(team.organization(), guesser.id())).isNull();
  }

  @Test
  void
      givenInvitationAccept_whenCharged_thenChargeCommittedBeforeAcceptTransactionAndAtMostOneConnectionHeld()
          throws Exception {
    // Given: an invitation of a verified user, a spy at the charge and one at the accept
    // transaction's first lock (the user row)
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    List<Boolean> transactionAtCharge = new ArrayList<>();
    List<Integer> connectionsAtCharge = new ArrayList<>();
    List<Boolean> transactionAtAccept = new ArrayList<>();
    List<Integer> connectionsAtAccept = new ArrayList<>();
    List<Integer> committedAtAccept = new ArrayList<>();
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0) == ConsoleAction.INVITATION_ACCEPT) {
                transactionAtCharge.add(
                    TransactionSynchronizationManager.isActualTransactionActive());
                connectionsAtCharge.add(activeConnections());
              }
              return invocation.callRealMethod();
            })
        .when(actionLimiter)
        .acquire(any(), any());
    ExecutorService probe = Executors.newSingleThreadExecutor();
    List<Future<?>> probes = new ArrayList<>();
    doAnswer(
            invocation -> {
              transactionAtAccept.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              connectionsAtAccept.add(activeConnections());
              // Another connection sees the charge only if it was committed before this transaction
              Future<Integer> committed =
                  probe.submit(() -> count(ConsoleAction.INVITATION_ACCEPT, invitee.id()));
              probes.add(committed);
              committedAtAccept.add(committed.get(10, TimeUnit.SECONDS));
              return invocation.callRealMethod();
            })
        .when(invitations)
        .lockUser(any());

    // When
    HttpResponse<String> accepted;
    try {
      accepted = accept(fixtures.token(invitee), invitation.token());
    } finally {
      BoundedShutdown.stopOrFail(probe, Duration.ofSeconds(5), probes.toArray(Future<?>[]::new));
    }

    // Then: accepted; at the charge no transaction was active and the request held no
    // connection; the accept transaction then held exactly one, with the charge already committed
    OpenApiContract.expect(accepted, 200);
    assertThat(transactionAtCharge).containsExactly(false);
    assertThat(connectionsAtCharge).containsExactly(0);
    assertThat(transactionAtAccept).containsExactly(true);
    assertThat(connectionsAtAccept).containsExactly(1);
    assertThat(committedAtAccept).containsExactly(1);
    assertThat(fixtures.role(team.organization(), invitee.id())).isEqualTo("developer");
  }

  // ==================== SECRET ROTATION (CONSOLE ONLY) ====================

  @Test
  void givenConsoleRotationsAtQuota_whenRotated_then429() throws Exception {
    // Given: a developer's thirty console rotations of one endpoint in the hour
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    String token = fixtures.token(team.developer());
    for (int rotation = 0; rotation < 30; rotation++) {
      OpenApiContract.expect(rotate(token, team.project(), endpoint), 200);
    }
    Map<String, Object> secretBefore = secret(endpoint);

    // When: a thirty-first
    HttpResponse<String> limited = rotate(token, team.project(), endpoint);

    // Then: 429 before any lock or re-encryption: the secret and the audit log are unchanged
    OpenApiContract.expect(limited, 429);
    OpenApiContract.expectExample(limited, "ConsoleRateLimited");
    assertThat(secret(endpoint)).isEqualTo(secretBefore);
    assertThat(count(ConsoleAction.ENDPOINT_SECRET_ROTATE, team.project())).isEqualTo(30);
    assertThat(fixtures.auditRows(team.organization()))
        .filteredOn(row -> "ENDPOINT_SECRET_ROTATED".equals(row.get("action")))
        .hasSize(30);
  }

  @Test
  void givenInviterOneBelowTheEmailQuota_whenInvitingTwice_thenCreatedThenLimited()
      throws Exception {
    // Given: limit - 1 invitation emails of the owner in the window (R1, features review L5)
    Team team = team();
    int limit = ConsoleAction.INVITATION_EMAIL_USER.defaultLimit();
    seed(ConsoleAction.INVITATION_EMAIL_USER, team.owner().id(), limit - 1);
    String token = fixtures.token(team.owner());

    // When: the invitation that reaches the quota, then one above it
    HttpResponse<String> last = invite(token, team.organization(), "last-one@example.com");
    HttpResponse<String> over = invite(token, team.organization(), "one-more@example.com");

    // Then
    OpenApiContract.expect(last, 201);
    OpenApiContract.expect(over, 429);
    OpenApiContract.expectExample(over, "ConsoleRateLimited");
    assertThat(count(ConsoleAction.INVITATION_EMAIL_USER, team.owner().id())).isEqualTo(limit);
  }

  @Test
  void givenMachineRotations_whenRotated_thenNotCharged() throws Exception {
    // Given: a project's API key
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    StoredApiKey key = fixtures.apiKey(team.project(), "machine");

    // When: thirty-one machine rotations, one more than the console's hourly quota
    for (int rotation = 0; rotation < 31; rotation++) {
      HttpResponse<String> rotated =
          machine.send(
              "POST", "/v1/endpoints/" + endpoint + "/rotate-secret", key.rawKey(), null, Map.of());

      // Then: each one succeeds
      OpenApiContract.expect(rotated, 200);
    }
    // Then: none was charged, and the console's quota is whole
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM console_action_limits WHERE subject_id = ?",
                Integer.class,
                team.project()))
        .isZero();
    OpenApiContract.expect(rotate(fixtures.token(team.developer()), team.project(), endpoint), 200);
    assertThat(count(ConsoleAction.ENDPOINT_SECRET_ROTATE, team.project())).isEqualTo(1);
  }

  @Test
  void givenFailedConsoleRotation_whenRetried_thenFailedAttemptNotCharged() throws Exception {
    // Given: a project one console rotation below its quota
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    String token = fixtures.token(team.developer());
    seed(ConsoleAction.ENDPOINT_SECRET_ROTATE, team.project(), 29);

    // When: a rotation of an endpoint the project does not have fails inside its transaction
    HttpResponse<String> failed = rotate(token, team.project(), UUID.randomUUID());

    // Then: its charge rolled back with it
    OpenApiContract.expect(failed, 404);
    assertThat(count(ConsoleAction.ENDPOINT_SECRET_ROTATE, team.project())).isEqualTo(29);

    // When: retried on the real endpoint, then once more
    HttpResponse<String> retried = rotate(token, team.project(), endpoint);
    HttpResponse<String> beyond = rotate(token, team.project(), endpoint);

    // Then: the retry used the last rotation of the window, the next one is refused
    OpenApiContract.expect(retried, 200);
    OpenApiContract.expect(beyond, 429);
    assertThat(count(ConsoleAction.ENDPOINT_SECRET_ROTATE, team.project())).isEqualTo(30);
  }

  // ==================== API-KEY CREATION (CHARGE-ON-SUCCESS) ====================

  @Test
  void givenFailedApiKeyCreation_whenRetried_thenFailedAttemptNotCharged() throws Exception {
    // Given: a project at its 20 active keys
    Team team = team();
    List<StoredApiKey> keys = new ArrayList<>();
    for (int index = 0; index < 20; index++) {
      keys.add(fixtures.apiKey(team.project(), "key-" + index));
    }
    String token = fixtures.token(team.developer());

    // When: a creation refused by the key limit
    HttpResponse<String> refused = createKey(token, team.project());

    // Then: 409 and nothing charged
    OpenApiContract.expect(refused, 409);
    OpenApiContract.expectExample(refused, "ApiKeyLimitReached");
    assertThat(countOrZero(ConsoleAction.API_KEY_CREATE, team.project())).isZero();

    // When: a key is revoked and the creation retried
    OpenApiContract.expect(
        http.delete(
            "/v1/console/projects/" + team.project() + "/api-keys/" + keys.getFirst().id(), token),
        204);
    HttpResponse<String> created = createKey(token, team.project());

    // Then: only the creation that committed is charged
    OpenApiContract.expect(created, 201);
    assertThat(count(ConsoleAction.API_KEY_CREATE, team.project())).isEqualTo(1);
  }

  // ==================== EVERY LIMITED ACTION ====================

  @ParameterizedTest
  @EnumSource(value = ConsoleAction.class, names = "CHECKOUT_START", mode = EnumSource.Mode.EXCLUDE)
  void givenActionQuotaUsed_whenLimitedConsoleActionRequested_then429AndNothingChanged(
      ConsoleAction action) throws Exception {
    // Given: the action's quota used for its subject, and the caller's request window open
    Team team = team();
    UUID endpoint = resources.endpoint(team.project());
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "viewer", team.owner().id());
    ConsoleUser caller =
        switch (action) {
          case API_KEY_CREATE, ENDPOINT_SECRET_ROTATE -> team.developer();
          case INVITATION_ACCEPT -> invitee;
          default -> team.owner();
        };
    UUID subject =
        switch (action.subject()) {
          case USER -> caller.id();
          case ORGANIZATION -> team.organization();
          case PROJECT -> team.project();
        };
    seed(action, subject, action.defaultLimit());
    String token = fixtures.token(caller);
    OpenApiContract.expect(http.get("/v1/console/me", token), 200);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> limited =
        switch (action) {
          case ORGANIZATION_CREATE ->
              http.send("POST", "/v1/console/organizations", token, "{\"name\":\"Second\"}");
          case INVITATION_CREATE, INVITATION_EMAIL_USER ->
              http.send(
                  "POST",
                  "/v1/console/organizations/" + team.organization() + "/invitations",
                  token,
                  "{\"email\":\"new-member@example.com\",\"role\":\"viewer\"}");
          case INVITATION_ACCEPT -> accept(token, invitation.token());
          case API_KEY_CREATE -> createKey(token, team.project());
          case ENDPOINT_SECRET_ROTATE -> rotate(token, team.project(), endpoint);
          case ACCOUNT_DELETE ->
              http.send(
                  "DELETE",
                  "/v1/console/me",
                  token,
                  null,
                  Map.of("X-Confirm-Delete", "delete-my-account"));
          case ORGANIZATION_DEACTIVATE ->
              http.send(
                  "POST",
                  "/v1/console/organizations/" + team.organization() + "/deactivate",
                  token,
                  "{\"confirmName\":\"Acme\"}");
          case CHECKOUT_START -> throw new IllegalStateException("no Phase A route");
        };

    // Then: the typed 429 within the window, no row added or removed, the quota not exceeded
    OpenApiContract.expect(limited, 429);
    OpenApiContract.expectExample(limited, "ConsoleRateLimited");
    assertThat(Integer.parseInt(limited.headers().firstValue("Retry-After").orElseThrow()))
        .isBetween(1, 1800);
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(count(action, subject)).isEqualTo(action.defaultLimit());
    assertThat(
            jdbc.queryForObject("SELECT status FROM users WHERE id = ?", String.class, caller.id()))
        .isEqualTo("ACTIVE");
    assertThat(
            jdbc.queryForObject(
                "SELECT deactivated_at IS NULL FROM organizations WHERE id = ?",
                Boolean.class,
                team.organization()))
        .isTrue();
  }

  // ==================== HELPERS ====================

  private HttpResponse<String> accept(String token, String invitationToken) throws Exception {
    return http.send("POST", ACCEPT, token, "{\"token\":\"" + invitationToken + "\"}");
  }

  private HttpResponse<String> rotate(String token, UUID project, UUID endpoint) throws Exception {
    return http.send(
        "POST",
        "/v1/console/projects/" + project + "/endpoints/" + endpoint + "/rotate-secret",
        token,
        null);
  }

  private HttpResponse<String> createKey(String token, UUID project) throws Exception {
    return http.send(
        "POST", "/v1/console/projects/" + project + "/api-keys", token, "{\"name\":\"CI key\"}");
  }

  private HttpResponse<String> invite(String token, UUID organization, String email)
      throws Exception {
    return http.send(
        "POST",
        "/v1/console/organizations/" + organization + "/invitations",
        token,
        "{\"email\":\"" + email + "\",\"role\":\"viewer\"}");
  }

  /** The action's window of {@code subject}, used to {@code count}, ending in 30 minutes. */
  private void seed(ConsoleAction action, UUID subject, int count) {
    jdbc.update(
        "INSERT INTO console_action_limits (action, subject_id, window_end, count)"
            + " VALUES (?, ?, clock_timestamp() + interval '30 minutes', ?)",
        action.key(),
        subject,
        count);
  }

  private int count(ConsoleAction action, UUID subject) {
    return jdbc.queryForObject(
        "SELECT count FROM console_action_limits WHERE action = ? AND subject_id = ?",
        Integer.class,
        action.key(),
        subject);
  }

  private int countOrZero(ConsoleAction action, UUID subject) {
    return jdbc.queryForObject(
        "SELECT coalesce(sum(count), 0)::integer FROM console_action_limits"
            + " WHERE action = ? AND subject_id = ?",
        Integer.class,
        action.key(),
        subject);
  }

  private Map<String, Object> secret(UUID endpoint) {
    return jdbc.queryForMap(
        "SELECT signing_secret_ciphertext, encode(signing_secret_nonce, 'hex') AS nonce"
            + " FROM endpoints WHERE id = ?",
        endpoint);
  }

  private int activeConnections() {
    return dataSource.getHikariPoolMXBean().getActiveConnections();
  }
}
