package com.hookrelay.event.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.application.DeliveryPolicyProvider;
import com.hookrelay.delivery.repository.DeliveryStore;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.http.HttpResponse;
import java.util.Map;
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
 * The console mirror of {@code GET /v1/events/{eventId}} over real HTTP ({@code docs/AUTH_PLAN.md}
 * step A.6, J): the event and its data as the machine API returns them for the same project, any
 * member may read it, another project's event answers the twin's 404, and the console has no
 * ingestion route.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleEventHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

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
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private DeliveryStore deliveryStore;
  @Autowired private DeliveryPolicyProvider policies;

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

  /** An organization with a viewer, one project and its API key. */
  private record Team(UUID organization, UUID project, ConsoleUser viewer, StoredApiKey key) {}

  private Team team() {
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization = fixtures.organization("Acme", members(viewer, "viewer"));
    UUID project = fixtures.project(organization, "Payments");
    return new Team(organization, project, viewer, fixtures.apiKey(project, "machine key"));
  }

  // ==================== READ ====================

  @Test
  void givenEvent_whenReadThroughConsoleAndMachineApi_thenSameBody() throws Exception {
    // Given: an event with a number and a nested object, and an event sent through the machine API
    Team team = team();
    UUID stored = resources.event(team.project());
    HttpResponse<String> accepted =
        machine.send(
            "POST",
            "/v1/events",
            team.key().rawKey(),
            "{\"eventType\": \"order.paid\", \"data\": {\"total\": 99.990, \"lines\": [1, 2]}}",
            Map.of("Idempotency-Key", "console-event-1"));
    OpenApiContract.expect(accepted, 202);
    UUID ingested = UUID.fromString(mapper.readTree(accepted.body()).path("eventId").asString());

    for (UUID event : new UUID[] {stored, ingested}) {
      // When: a viewer through the console, and the project's key through the machine API
      HttpResponse<String> console =
          http.get(
              "/v1/console/projects/" + team.project() + "/events/" + event,
              fixtures.token(team.viewer()));
      HttpResponse<String> twin = machine.get("/v1/events/" + event, team.key().rawKey());

      // Then: the same event and data, never stored
      OpenApiContract.expect(console, 200);
      OpenApiContract.expect(twin, 200);
      JsonNode body = mapper.readTree(console.body());
      assertThat(body).isEqualTo(mapper.readTree(twin.body()));
      assertThat(body.path("id").asString()).isEqualTo(event.toString());
      assertThat(console.headers().allValues("Cache-Control")).containsExactly("no-store");
    }
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenEventOfOtherProject_whenReadUnderAuthorizedProject_then404SameProblemAsMachineApi()
      throws Exception {
    // Given: an event of another project of the same organization
    Team team = team();
    UUID otherProject = fixtures.project(team.organization(), "Refunds");
    UUID foreign = resources.event(otherProject);

    // When
    HttpResponse<String> console =
        http.get(
            "/v1/console/projects/" + team.project() + "/events/" + foreign,
            fixtures.token(team.viewer()));
    HttpResponse<String> twin = machine.get("/v1/events/" + foreign, team.key().rawKey());

    // Then: the twin's fixed 404; no event data
    OpenApiContract.expect(console, 404);
    OpenApiContract.expect(twin, 404);
    assertThat(mapper.readTree(console.body()).path("detail").asString())
        .isEqualTo(mapper.readTree(twin.body()).path("detail").asString())
        .isEqualTo("Event not found");
    assertThat(console.body()).doesNotContain("amount", "order.created");
  }

  @Test
  void givenMember_whenPostingEventThroughConsole_thenNoIngestionRoute() throws Exception {
    // Given
    Team team = team();
    int eventsBefore =
        jdbc.queryForObject(
            "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, team.project());

    // When: a POST to the console path where the machine API ingests
    HttpResponse<String> response =
        http.send(
            "POST",
            "/v1/console/projects/" + team.project() + "/events",
            fixtures.token(team.viewer()),
            "{\"eventType\": \"order.created\", \"data\": {}}");

    // Then: no console operation ingests (open question Q-A09); nothing is stored
    assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("The requested resource does not exist");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, team.project()))
        .isEqualTo(eventsBefore);
  }
}
