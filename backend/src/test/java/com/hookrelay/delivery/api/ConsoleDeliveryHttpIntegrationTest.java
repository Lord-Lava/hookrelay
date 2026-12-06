package com.hookrelay.delivery.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.security.SigningSecretService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.console.ProjectResourceFixtures.DeadLetter;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The console mirrors of the delivery read API and of replay over real HTTP ({@code
 * docs/AUTH_PLAN.md} step A.6, J): the application on a random port with the console enabled
 * against {@link TestOidcProvider}, real PostgreSQL, and the machine API on the same port with a
 * project API key. Every mirrored read returns the machine body for the same project and query; a
 * console replay records the user as its actor and one organization audit row, an idempotent repeat
 * none; the replay quota is shared with the project's machine replays, the request quota is not
 * charged.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleDeliveryHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();

  /** The default replay quota of a project (ADR-020): requests per window. */
  private static final int REPLAY_QUOTA = 10;

  private static final String KEY = "console-replay-1";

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
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;

  /** The real signing service; one test reports it unconfigured, as without a signing key. */
  @MockitoSpyBean private SigningSecretService signing;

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

  // ==================== READS: THE TWIN'S BODY (M.2) ====================

  @Test
  void givenViewer_whenListDeliveries_then200SameItemsAsMachineApi() throws Exception {
    // Given: three dead letters and one pending delivery of the project, and another project's
    Team team = team();
    for (int index = 0; index < 3; index++) {
      resources.deadLetter(team.project());
    }
    UUID pendingEndpoint = resources.endpoint(team.project());
    resources.delivery(team.project(), pendingEndpoint, resources.event(team.project()));
    UUID otherProject = fixtures.project(team.organization(), "Refunds");
    resources.deadLetter(otherProject);
    String token = fixtures.token(team.viewer());

    // When: every page of the dead letters through both APIs, following each API's own cursor,
    // and the whole list in one page
    String query = "/deliveries?status=DEAD_LETTERED&limit=2";
    HttpResponse<String> consoleFirst = http.get(consolePath(team.project(), query), token);
    HttpResponse<String> twinFirst = machine.get("/v1" + query, team.key().rawKey());
    String cursor = mapper.readTree(consoleFirst.body()).path("nextCursor").asString();
    HttpResponse<String> consoleSecond =
        http.get(consolePath(team.project(), query + "&cursor=" + cursor), token);
    HttpResponse<String> twinSecond =
        machine.get("/v1" + query + "&cursor=" + cursor, team.key().rawKey());
    HttpResponse<String> consoleAll = http.get(consolePath(team.project(), "/deliveries"), token);
    HttpResponse<String> twinAll = machine.get("/v1/deliveries", team.key().rawKey());

    // Then: the same pages, items and cursors, for the same project only
    for (HttpResponse<String> response :
        List.of(consoleFirst, twinFirst, consoleSecond, twinSecond, consoleAll, twinAll)) {
      OpenApiContract.expect(response, 200);
    }
    assertThat(mapper.readTree(consoleFirst.body())).isEqualTo(mapper.readTree(twinFirst.body()));
    assertThat(mapper.readTree(consoleSecond.body())).isEqualTo(mapper.readTree(twinSecond.body()));
    assertThat(mapper.readTree(consoleAll.body())).isEqualTo(mapper.readTree(twinAll.body()));
    assertThat(mapper.readTree(consoleFirst.body()).path("deliveries")).hasSize(2);
    assertThat(mapper.readTree(consoleSecond.body()).path("deliveries")).hasSize(1);
    assertThat(mapper.readTree(consoleAll.body()).path("deliveries")).hasSize(4);
    assertThat(consoleAll.body()).doesNotContain(otherProject.toString());
    assertThat(consoleAll.headers().allValues("Cache-Control")).containsExactly("no-store");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "/deliveries/{deliveryId}",
        "/deliveries/{deliveryId}/attempts",
        "/deliveries/{deliveryId}/attempts?limit=1",
        "/deliveries/{deliveryId}/cycles",
        "/deliveries?eventId={eventId}&endpointId={endpointId}"
      })
  void givenDeliveryHistory_whenReadThroughConsoleAndMachineApi_thenSameBodies(String route)
      throws Exception {
    // Given: a dead letter replayed once by the machine client, so it has two cycles
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());
    HttpResponse<String> replayed =
        machine.send(
            "POST",
            "/v1/deliveries/" + story.delivery() + "/replay",
            team.key().rawKey(),
            null,
            Map.of("Idempotency-Key", KEY));
    OpenApiContract.expect(replayed, 202);
    String path =
        route
            .replace("{deliveryId}", story.delivery().toString())
            .replace("{eventId}", story.event().toString())
            .replace("{endpointId}", story.endpoint().toString());

    // When
    HttpResponse<String> console =
        http.get(consolePath(team.project(), path), fixtures.token(team.viewer()));
    HttpResponse<String> twin = machine.get("/v1" + path, team.key().rawKey());

    // Then
    OpenApiContract.expect(console, 200);
    OpenApiContract.expect(twin, 200);
    assertThat(mapper.readTree(console.body())).isEqualTo(mapper.readTree(twin.body()));
  }

  @Test
  void givenConsoleEventDeliveries_whenListed_thenSameBodyAsMachineEventDeliveries()
      throws Exception {
    // Given: one event fanned out to three endpoints, one of its deliveries dead-lettered
    Team team = team();
    UUID event = resources.event(team.project());
    List<UUID> fannedOut =
        resources.fanOut(
            team.project(),
            event,
            List.of(
                resources.endpoint(team.project()),
                resources.endpoint(team.project()),
                resources.endpoint(team.project())));
    resources.deadLetter(team.project(), fannedOut.getFirst());
    String token = fixtures.token(team.viewer());
    String events = "/events/" + event + "/deliveries";

    // When: the whole list, a filtered one and a first page, through both APIs
    List<String> queries = List.of("", "?status=DEAD_LETTERED", "?limit=2");
    for (String query : queries) {
      HttpResponse<String> console = http.get(consolePath(team.project(), events + query), token);
      HttpResponse<String> twin = machine.get("/v1" + events + query, team.key().rawKey());

      // Then: the route served by ConsoleDeliveryController returns the twin's body
      OpenApiContract.expect(console, 200);
      OpenApiContract.expect(twin, 200);
      assertThat(mapper.readTree(console.body())).as(query).isEqualTo(mapper.readTree(twin.body()));
    }
    HttpResponse<String> all = http.get(consolePath(team.project(), events), token);
    assertThat(mapper.readTree(all.body()).path("deliveries")).hasSize(3);
  }

  @Test
  void givenConsoleReadsAndReplay_whenMade_thenProjectRequestQuotaNotChargedButReplayQuotaIs()
      throws Exception {
    // Given: the project's request quota row, created by one machine request
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());
    int requestsBefore = projectRequests(team.project());
    String token = fixtures.token(team.developer());

    // When: console reads and a console replay of the project
    for (String path : List.of("/deliveries", "/deliveries/" + story.delivery(), "/endpoints")) {
      OpenApiContract.expect(http.get(consolePath(team.project(), path), token), 200);
    }
    OpenApiContract.expect(replay(team.developer(), team.project(), story.delivery(), KEY), 202);

    // Then: the project's request quota is unchanged (console requests are limited per user by
    // step A.8), while the replay was charged to the project's replay quota (ADR-020)
    assertThat(projectRequests(team.project())).isEqualTo(requestsBefore);
    assertThat(
            jdbc.queryForObject(
                "SELECT requests FROM project_replay_limits WHERE project_id = ?",
                Integer.class,
                team.project()))
        .isOne();

    // When: one more machine request of the project
    assertThat(machine.get("/v1/deliveries", team.key().rawKey()).statusCode()).isEqualTo(200);

    // Then: it alone is charged
    assertThat(projectRequests(team.project())).isEqualTo(requestsBefore + 1);
  }

  // ==================== REPLAY ====================

  @Test
  void givenDeveloper_whenReplayThroughConsole_then202ActorUserRecordedAndAuditRow()
      throws Exception {
    // Given: a dead letter of the project
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());

    // When
    HttpResponse<String> response = replay(team.developer(), team.project(), story.delivery(), KEY);

    // Then: the twin's 202 with the new cycle, never stored
    OpenApiContract.expect(response, 202);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("deliveryId").asString()).isEqualTo(story.delivery().toString());
    assertThat(body.path("cycleNumber").asInt()).isEqualTo(1);
    assertThat(body.path("replayed").asBoolean()).isTrue();
    // Then: the cycle and the replay audit row record the user, not an API key (step A.5)
    assertThat(
            jdbc.queryForMap(
                "SELECT actor_api_key_id, actor_user_id FROM delivery_cycles"
                    + " WHERE project_id = ? AND delivery_id = ? AND cycle_number = 1",
                team.project(),
                story.delivery()))
        .containsEntry("actor_api_key_id", null)
        .containsEntry("actor_user_id", team.developer().id());
    assertThat(
            jdbc.queryForMap(
                "SELECT actor_api_key_id, actor_user_id FROM delivery_replay_audit_events"
                    + " WHERE project_id = ? AND delivery_id = ?",
                team.project(),
                story.delivery()))
        .containsEntry("actor_api_key_id", null)
        .containsEntry("actor_user_id", team.developer().id());
    // Then: one organization audit row with the delivery as target and the new cycle number
    assertThat(fixtures.auditRows(team.organization()))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "DELIVERY_REPLAYED");
          assertThat(row).containsEntry("target_type", "DELIVERY");
          assertThat(row).containsEntry("target_id", story.delivery());
          assertThat(row).containsEntry("actor_user_id", team.developer().id());
          assertThat(row.get("details").toString()).isEqualTo("{\"cycleNumber\": \"1\"}");
        });
    // Then: the delivery is due again, exactly as after a machine replay
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM deliveries WHERE id = ?", String.class, story.delivery()))
        .isEqualTo("PENDING");
  }

  @Test
  void givenIdempotentConsoleReplayRepeat_whenReplayed_then200AndNoSecondAuditRow()
      throws Exception {
    // Given: a console replay
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());
    HttpResponse<String> first = replay(team.developer(), team.project(), story.delivery(), KEY);
    OpenApiContract.expect(first, 202);

    // When: the same key and reason again, by another member allowed to replay and by the
    // machine client
    HttpResponse<String> repeat = replay(team.owner(), team.project(), story.delivery(), KEY);
    HttpResponse<String> machineRepeat =
        machine.send(
            "POST",
            "/v1/deliveries/" + story.delivery() + "/replay",
            team.key().rawKey(),
            null,
            Map.of("Idempotency-Key", KEY));

    // Then: 200 with the first cycle (ADR-020); one cycle, one replay audit row, one
    // organization audit row, and the first replay's actor
    OpenApiContract.expect(repeat, 200);
    OpenApiContract.expect(machineRepeat, 200);
    JsonNode firstBody = mapper.readTree(first.body());
    JsonNode repeatBody = mapper.readTree(repeat.body());
    assertThat(repeatBody.path("replayed").asBoolean()).isFalse();
    assertThat(repeatBody.path("cycleNumber")).isEqualTo(firstBody.path("cycleNumber"));
    assertThat(repeatBody.path("replayedAt")).isEqualTo(firstBody.path("replayedAt"));
    assertThat(mapper.readTree(machineRepeat.body())).isEqualTo(repeatBody);
    assertThat(resources.cycles(team.project(), story.delivery())).isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_replay_audit_events WHERE delivery_id = ?",
                Integer.class,
                story.delivery()))
        .isOne();
    assertThat(fixtures.auditRows(team.organization())).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT actor_user_id FROM delivery_cycles WHERE delivery_id = ? AND cycle_number"
                    + " = 1",
                UUID.class,
                story.delivery()))
        .isEqualTo(team.developer().id());
  }

  @Test
  void givenReplayQuotaExhaustedByMachineClient_whenConsoleReplay_then429() throws Exception {
    // Given: the machine client used the project's whole replay quota for this window (one
    // replay and nine idempotent repeats, which count)
    Team team = team();
    DeadLetter used = resources.deadLetter(team.project());
    DeadLetter waiting = resources.deadLetter(team.project());
    for (int request = 0; request < REPLAY_QUOTA; request++) {
      HttpResponse<String> response =
          machine.send(
              "POST",
              "/v1/deliveries/" + used.delivery() + "/replay",
              team.key().rawKey(),
              null,
              Map.of("Idempotency-Key", KEY));
      OpenApiContract.expect(response, request == 0 ? 202 : 200);
    }

    // When: a developer replays another dead letter of the project through the console
    HttpResponse<String> limited =
        replay(team.developer(), team.project(), waiting.delivery(), "console-after-quota");

    // Then: the twin's replay-quota 429, nothing written
    OpenApiContract.expect(limited, 429);
    assertThat(mapper.readTree(limited.body()).path("detail").asString())
        .isEqualTo("Project replay limit exceeded");
    assertThat(limited.headers().firstValue("Retry-After"))
        .hasValueSatisfying(value -> assertThat(Integer.parseInt(value)).isBetween(1, 60));
    assertThat(limited.headers().allValues("Cache-Control")).containsExactly("no-store");
    assertThat(resources.cycles(team.project(), waiting.delivery())).isOne();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenInvalidReplayRequests_whenReplayedThroughConsole_thenSameProblemsAsMachineApi()
      throws Exception {
    // Given: a dead letter, a pending delivery and the project's key
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());
    UUID pending =
        resources.delivery(
            team.project(), resources.endpoint(team.project()), resources.event(team.project()));
    String token = fixtures.token(team.developer());
    String consoleReplay =
        consolePath(team.project(), "/deliveries/" + story.delivery() + "/replay");

    // When / Then: a missing key is the twin's 400
    HttpResponse<String> missingKey = http.send("POST", consoleReplay, token, null);
    HttpResponse<String> machineMissingKey =
        machine.send(
            "POST",
            "/v1/deliveries/" + story.delivery() + "/replay",
            team.key().rawKey(),
            null,
            Map.of());
    OpenApiContract.expect(missingKey, 400);
    OpenApiContract.expect(machineMissingKey, 400);
    assertThat(detail(missingKey)).isEqualTo(detail(machineMissingKey));
    // When / Then: a delivery that is not dead-lettered is the twin's 409
    HttpResponse<String> notDead = replay(team.developer(), team.project(), pending, KEY);
    HttpResponse<String> machineNotDead =
        machine.send(
            "POST",
            "/v1/deliveries/" + pending + "/replay",
            team.key().rawKey(),
            null,
            Map.of("Idempotency-Key", KEY));
    OpenApiContract.expect(notDead, 409);
    OpenApiContract.expect(machineNotDead, 409);
    assertThat(detail(notDead)).isEqualTo(detail(machineNotDead));
    // When / Then: an unknown delivery is the twin's 404
    UUID unknown = UUID.randomUUID();
    HttpResponse<String> missing = replay(team.developer(), team.project(), unknown, KEY);
    OpenApiContract.expect(missing, 404);
    assertThat(detail(missing)).isEqualTo("Delivery not found");
    // When / Then: a text/plain body is the documented 415
    HttpResponse<String> text = sendText(consoleReplay, token);
    OpenApiContract.expect(text, 415);
    OpenApiContract.expectExample(text, "ConsoleUnsupportedMediaType");
    // Then: nothing of the dead letter changed, and no audit row
    assertThat(resources.cycles(team.project(), story.delivery())).isOne();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenSigningKeyMissing_whenConsoleReplay_then503SigningUnavailableAndNoCycle()
      throws Exception {
    // Given: a dead letter, then a signing service without a key
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());
    doReturn(false).when(signing).isConfigured();

    // When
    HttpResponse<String> response = replay(team.developer(), team.project(), story.delivery(), KEY);

    // Then: the twin's SigningUnavailable 503; no cycle, no audit row
    OpenApiContract.expect(response, 503);
    OpenApiContract.expectExample(response, "SigningUnavailable");
    assertThat(response.headers().firstValue("Retry-After")).hasValue("5");
    assertThat(resources.cycles(team.project(), story.delivery())).isOne();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenMachineReplay_whenConsoleEnabled_thenNoOrganizationAuditRow() throws Exception {
    // Given: a dead letter of a project whose organization has members
    Team team = team();
    DeadLetter story = resources.deadLetter(team.project());

    // When
    HttpResponse<String> response =
        machine.send(
            "POST",
            "/v1/deliveries/" + story.delivery() + "/replay",
            team.key().rawKey(),
            null,
            Map.of("Idempotency-Key", KEY));

    // Then: the API key is the actor, as before step A.6, and no organization audit row exists
    OpenApiContract.expect(response, 202);
    assertThat(
            jdbc.queryForObject(
                "SELECT actor_api_key_id FROM delivery_cycles WHERE delivery_id = ? AND"
                    + " cycle_number = 1",
                UUID.class,
                story.delivery()))
        .isEqualTo(team.key().id());
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organization_audit_events", Integer.class))
        .isZero();
  }

  // ==================== HELPERS ====================

  private static String consolePath(UUID project, String suffix) {
    return "/v1/console/projects/" + project + suffix;
  }

  private HttpResponse<String> replay(ConsoleUser user, UUID project, UUID delivery, String key)
      throws Exception {
    return http.send(
        "POST",
        consolePath(project, "/deliveries/" + delivery + "/replay"),
        fixtures.token(user),
        null,
        Map.of("Idempotency-Key", key));
  }

  private HttpResponse<String> sendText(String path, String token) throws Exception {
    try (HttpClient client = HttpClient.newHttpClient()) {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
              .timeout(Duration.ofSeconds(20))
              .header("Authorization", "Bearer " + token)
              .header("Idempotency-Key", KEY)
              .header("Content-Type", "text/plain")
              .POST(HttpRequest.BodyPublishers.ofString("reason=text"))
              .build();
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  private int projectRequests(UUID project) {
    return jdbc.queryForObject(
        "SELECT requests FROM project_request_limits WHERE project_id = ?", Integer.class, project);
  }

  private String detail(HttpResponse<String> response) throws Exception {
    return mapper.readTree(response.body()).path("detail").asString();
  }
}
