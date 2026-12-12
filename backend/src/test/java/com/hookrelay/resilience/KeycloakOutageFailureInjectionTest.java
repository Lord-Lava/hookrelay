package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.event.application.EventIngestionService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin.TestUser;
import com.hookrelay.testsupport.keycloak.KeycloakHttp;
import com.hookrelay.testsupport.keycloak.KeycloakSessions;
import com.hookrelay.testsupport.keycloak.KeycloakSessions.Tokens;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Identity failure injection S-A1 and S-A2 of {@code docs/verification/phase-a-identity.md} section
 * 8 (handed to remediation step R9.1): Keycloak stopped, and Keycloak cut off from its database,
 * while the machine API and signed-in console users keep working.
 *
 * <p>The real Keycloak test container ({@link KeycloakTestContainer}, the image of {@code
 * deploy/keycloak/Dockerfile}) issues real tokens through the code flow with PKCE ({@link
 * KeycloakSessions}); the backend runs on a random port with the console enabled and the whole
 * delivery engine against the loopback TLS receiver ({@link
 * AbstractDispatcherEnabledIntegrationTest}). The console's JWKS cache lasts 2 s here (refetch
 * interval 1 s; the binding's minimums outside the {@code prod} profile) instead of 5 minutes, so
 * "after the cache expired" is reached in seconds; the outage tolerance keeps its 1-hour default.
 * Nimbus reads the system clock for both, so the test waits on the wall clock through bounded
 * polling ({@code docs/testing.md}, wall-clock exceptions).
 *
 * <p>In-process equivalents of the staging injections: S-A1 is {@code docker stop} and {@code
 * docker start} of the Keycloak container (same container, database and fixed port 18180) instead
 * of {@code docker compose stop keycloak}, for seconds instead of 15 minutes; S-A2 refuses every
 * connection to Keycloak's database ({@code ALTER DATABASE ... ALLOW_CONNECTIONS false}) and
 * terminates its sessions, the alternative section 8 names to disconnecting the {@code data}
 * network. Each test leaves Keycloak serving its realm, also after a failed assertion.
 */
@Tag(Tags.E2E)
@Tag(Tags.FAILURE_INJECTION)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KeycloakOutageFailureInjectionTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(KeycloakOutageFailureInjectionTest.class);
  private static final Duration CACHE_TTL = Duration.ofSeconds(2);
  private static final String ME = "/v1/console/me";
  private static final String EVENTS = "/v1/events";
  private static final String UNAUTHENTICATED =
      "urn:hookrelay:problem:console-authentication-required";
  private static final String DASHBOARD_SECRET = KeycloakHttp.randomSecret();
  private static final String BACKEND_ADMIN_SECRET = KeycloakHttp.randomSecret();

  private static KeycloakTestContainer keycloak;
  private static KeycloakAdmin admin;
  private static KeycloakSessions sessions;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.enabled", () -> "true");
    registry.add("hookrelay.console.oidc.issuer", () -> KeycloakSessions.ISSUER);
    registry.add(
        "hookrelay.console.oidc.jwks-uri",
        () -> KeycloakTestContainer.BACKCHANNEL + KeycloakSessions.CERTS_PATH);
    registry.add("hookrelay.console.oidc.jwks-cache-ttl", () -> "2s");
    registry.add("hookrelay.console.oidc.jwks-min-refetch-interval", () -> "1s");
    registry.add(
        "hookrelay.console.keycloak-admin.base-url", () -> KeycloakTestContainer.BACKCHANNEL);
    registry.add("hookrelay.console.keycloak-admin.client-secret", () -> BACKEND_ADMIN_SECRET);
  }

  @BeforeAll
  static void configureRealm() throws Exception {
    keycloak = KeycloakTestContainer.instance();
    admin = new KeycloakAdmin(keycloak);
    KeycloakSessions.configureRealm(admin, DASHBOARD_SECRET, BACKEND_ADMIN_SECRET);
    sessions = new KeycloakSessions(keycloak, DASHBOARD_SECRET);
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpoints;
  @Autowired private EndpointSubscriptionService subscriptions;
  @Autowired private EventIngestionService ingestion;
  @Autowired private MeterRegistry meters;

  private ConsoleHttp console;
  private MachineHttp machine;
  private DeliveryScenario scenario;

  @BeforeEach
  void clients() {
    console = new ConsoleHttp(port);
    machine = new MachineHttp(port);
    scenario = new DeliveryScenario(jdbc, endpoints, subscriptions, ingestion, mapper, receiver);
  }

  @AfterEach
  void closeClients() {
    console.close();
    machine.close();
  }

  // ==================== S-A1: KEYCLOAK STOPPED ====================

  @Test
  void
      givenKeycloakStopped_whenMachineAndConsoleRequestsContinue_thenMachineUnaffectedCachedKeysServeAndBackendRecoversWithoutRestart()
          throws Exception {
    // Given: a signed-in console user whose key is cached, a second user to sign in after the
    // outage, and a machine tenant whose endpoint is the TLS receiver
    TestUser signedIn = admin.createVerifiedUser();
    TestUser later = admin.createVerifiedUser();
    Tokens tokens = sessions.signIn(signedIn);
    OpenApiContract.expect(console.get(ME, tokens.accessToken()), 200);
    MachineTenant tenant = machineTenant("r91-sa1");
    double failuresBefore = jwksFailures();

    Instant stoppedAt;
    try {
      // When: Keycloak stops
      sessions.stopContainer();
      stoppedAt = Instant.now();
      assertThat(sessions.containerRunning()).isFalse();

      // Then: the machine API accepts and delivers as before
      UUID event = ingest(tenant);
      scenario.awaitStatus(tenant.project(), event, "DELIVERED");

      // Then: after the key cache expired, the unexpired token still answers 200 from the last
      // good key set; the failed refetch is counted
      awaitWallClock(stoppedAt.plus(CACHE_TTL).plusMillis(500));
      HttpResponse<String> cached = console.get(ME, tokens.accessToken());
      OpenApiContract.expect(cached, 200);
      assertThat(jwksFailures()).isGreaterThan(failuresBefore);

      // Then: a token whose key was never published is refused with 401, never 5xx
      long started = System.nanoTime();
      HttpResponse<String> unknownKid =
          console.get(ME, KeycloakSessions.withUnknownKid(tokens.accessToken()));
      Duration unknownKidLatency = Duration.ofNanos(System.nanoTime() - started);
      OpenApiContract.expect(unknownKid, 401);
      assertThat(KeycloakHttp.JSON.readTree(unknownKid.body()).path("type").asString())
          .isEqualTo(UNAUTHENTICATED);

      // Then: refresh and new sign-ins fail, so console use ends with the access token
      assertThat(refreshFails(tokens.refreshToken())).isTrue();
      assertThat(signInFails(later)).isTrue();
      LOG.info(
          "R9.1 S-A1 outage: machine 202 and DELIVERED; console 200 from cached keys {} ms after"
              + " the stop; unknown kid 401 in {} ms; refresh and sign-in refused",
          Duration.between(stoppedAt, Instant.now()).toMillis(),
          unknownKidLatency.toMillis());
    } finally {
      // When: Keycloak starts again
      startAndAwaitRealm();
    }

    // Then: the backend recovers without a restart: a new sign-in and its console request answer
    // 200, and the refresh token issued before the stop is redeemed (sessions are persisted)
    Tokens fresh = sessions.signIn(later);
    OpenApiContract.expect(console.get(ME, fresh.accessToken()), 200);
    assertThat(sessions.refresh(tokens.refreshToken()).statusCode()).isEqualTo(200);
    double failuresAfterRecovery = jwksFailures();
    awaitWallClock(Instant.now().plus(CACHE_TTL).plusMillis(500));
    OpenApiContract.expect(console.get(ME, tokens.accessToken()), 200);
    OpenApiContract.expect(console.get(ME, fresh.accessToken()), 200);
    // Then: the failure counter grew only while fetches failed
    assertThat(jwksFailures()).isEqualTo(failuresAfterRecovery);
    UUID afterOutage = ingest(tenant);
    scenario.awaitStatus(tenant.project(), afterOutage, "DELIVERED");
    LOG.info(
        "R9.1 S-A1 recovery: jwks fetch failures counted during the outage={}",
        (long) (failuresAfterRecovery - failuresBefore));
  }

  // ==================== S-A2: KEYCLOAK'S DATABASE CONNECTION LOST ====================

  @Test
  void
      givenKeycloakDatabaseRefused_whenSignInAttempted_thenSignInFailsCachedKeysServeAndSignInRecoversAfterReconnect()
          throws Exception {
    // Given: a signed-in console user, a user to sign in during and after the cut, and a machine
    // tenant
    TestUser signedIn = admin.createVerifiedUser();
    TestUser later = admin.createVerifiedUser();
    Tokens tokens = sessions.signIn(signedIn);
    OpenApiContract.expect(console.get(ME, tokens.accessToken()), 200);
    MachineTenant tenant = machineTenant("r91-sa2");
    assertThat(readiness()).isEqualTo(200);

    Duration readyLost;
    Instant restoredAt;
    Throwable failure = null;
    try {
      // When: Keycloak's database refuses every connection and its sessions are terminated
      Instant cutAt = Instant.now();
      refuseKeycloakDatabase(true);
      Poll.until(
          Duration.ofSeconds(90),
          Duration.ofMillis(500),
          "Keycloak readiness answering 503 without its database",
          () -> readiness() == 503);
      readyLost = Duration.between(cutAt, Instant.now());

      // Then: sign-in and refresh fail; the machine API and the cached key keep working
      assertThat(signInFails(later)).isTrue();
      assertThat(refreshFails(tokens.refreshToken())).isTrue();
      OpenApiContract.expect(console.get(ME, tokens.accessToken()), 200);
      UUID event = ingest(tenant);
      scenario.awaitStatus(tenant.project(), event, "DELIVERED");
    } catch (Throwable thrown) {
      failure = thrown;
      throw thrown;
    } finally {
      // When: the database accepts Keycloak again
      refuseKeycloakDatabase(false);
      restoredAt = Instant.now();
      if (failure != null) {
        awaitReadyAfterFailure(failure);
      }
    }

    // Then: Keycloak serves sign-in again by itself, without a restart
    Tokens fresh =
        Poll.untilPresent(
            KeycloakSessions.startTimeout(),
            Duration.ofSeconds(1),
            "sign-in served again after Keycloak's database came back",
            () -> attemptSignIn(later));
    Duration recovery = Duration.between(restoredAt, Instant.now());
    assertThat(sessions.containerRunning()).isTrue();
    OpenApiContract.expect(console.get(ME, fresh.accessToken()), 200);
    LOG.info(
        "R9.1 S-A2: readiness failed {} ms after the cut; sign-in served again {} ms after the"
            + " database came back, without a restart",
        readyLost.toMillis(),
        recovery.toMillis());
  }

  // ==================== HELPERS ====================

  /** A project with an endpoint on the TLS receiver and a usable API key (never printed). */
  private record MachineTenant(UUID project, String apiKey) {
    @Override
    public String toString() {
      return "MachineTenant[project=" + project + ", apiKey=redacted]";
    }
  }

  private MachineTenant machineTenant(String label) {
    DeliveryScenario.Tenant tenant = scenario.tenant(label);
    String path = "/r91/" + label;
    receiver.script(path).defaultResponse(ScriptedResponse.status(200));
    scenario.register(tenant.project(), path);
    String key = new ConsoleFixtures(jdbc, null).apiKey(tenant.project(), label).rawKey();
    return new MachineTenant(tenant.project(), key);
  }

  private UUID ingest(MachineTenant tenant) throws IOException, InterruptedException {
    HttpResponse<String> accepted =
        machine.send(
            "POST",
            EVENTS,
            tenant.apiKey(),
            "{\"eventType\":\"" + DeliveryScenario.EVENT_TYPE + "\",\"data\":{\"r91\":true}}",
            Map.of());
    OpenApiContract.expect(accepted, 202);
    return UUID.fromString(mapper.readTree(accepted.body()).path("eventId").asString());
  }

  private double jwksFailures() {
    return meters.get(HookRelayMeters.CONSOLE_JWKS_FETCH_FAILURES).counter().count();
  }

  private boolean refreshFails(String refreshToken) throws InterruptedException {
    try {
      return sessions.refresh(refreshToken).statusCode() != 200;
    } catch (IOException unreachable) {
      return true;
    }
  }

  private boolean signInFails(TestUser user) throws InterruptedException {
    try {
      return sessions.trySignIn(user).isEmpty();
    } catch (IOException unreachable) {
      return true;
    }
  }

  private Optional<Tokens> attemptSignIn(TestUser user) {
    try {
      return sessions.trySignIn(user);
    } catch (IOException notYet) {
      return Optional.empty();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted signing in", interrupted);
    }
  }

  private static void awaitWallClock(Instant instant) {
    Poll.until(
        Duration.ofSeconds(30),
        Duration.ofMillis(100),
        "wall clock past " + instant,
        () -> Instant.now().isAfter(instant));
  }

  private static void startAndAwaitRealm() {
    if (!sessions.containerRunning()) {
      sessions.startContainer();
    }
    Poll.until(
        KeycloakSessions.startTimeout(),
        Duration.ofSeconds(1),
        "Keycloak serves realm hookrelay again",
        sessions::realmServed);
  }

  /**
   * Refuses ({@code true}) or admits ({@code false}) every connection to Keycloak's database on the
   * shared server; refusing also terminates the sessions Keycloak holds. The database name is the
   * generated test name of {@link KeycloakTestContainer#database()}; it is still quoted as an
   * identifier for {@code ALTER DATABASE} (identifiers cannot be bound) and bound as a parameter
   * where a value is expected.
   */
  private static void refuseKeycloakDatabase(boolean refuse) throws SQLException {
    PostgreSQLContainer server = SharedContainers.postgres();
    String database = keycloak.database().name();
    try (Connection administrator =
        DriverManager.getConnection(
            server.getJdbcUrl(), server.getUsername(), server.getPassword())) {
      try (Statement statement = administrator.createStatement()) {
        statement.execute(
            "ALTER DATABASE "
                + quotedIdentifier(database)
                + " ALLOW_CONNECTIONS "
                + (refuse ? "false" : "true"));
      }
      if (refuse) {
        try (PreparedStatement terminate =
            administrator.prepareStatement(
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = ?")) {
          terminate.setString(1, database);
          terminate.executeQuery().close();
        }
      }
    }
  }

  /** A PostgreSQL quoted identifier: double quotes around the name, embedded quotes doubled. */
  private static String quotedIdentifier(String name) {
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  /**
   * After a failed assertion during the database cut, waits (bounded) until Keycloak is ready
   * again, so that the next test does not meet a Keycloak still reconnecting to its database; a
   * timeout here is added to the original failure instead of replacing it.
   */
  private static void awaitReadyAfterFailure(Throwable failure) {
    try {
      Poll.until(
          KeycloakSessions.startTimeout(),
          Duration.ofSeconds(1),
          "Keycloak ready again after a failed database-cut test",
          () -> readiness() == 200);
    } catch (AssertionError | RuntimeException notReady) {
      failure.addSuppressed(notReady);
    }
  }

  /** The status of Keycloak's readiness endpoint on its current management port, or -1. */
  private static int readiness() {
    Ports.Binding[] bindings =
        DockerClientFactory.instance()
            .client()
            .inspectContainerCmd(keycloak.container().getContainerId())
            .exec()
            .getNetworkSettings()
            .getPorts()
            .getBindings()
            .get(ExposedPort.tcp(9000));
    if (bindings == null || bindings.length == 0) {
      return -1;
    }
    try {
      return KeycloakHttp.get(
              "http://127.0.0.1:" + bindings[0].getHostPortSpec() + "/health/ready", Map.of())
          .statusCode();
    } catch (IOException unreachable) {
      return -1;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted probing readiness", interrupted);
    }
  }
}
