package com.hookrelay.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.keycloak.DelayedJwksProxy;
import com.hookrelay.testsupport.keycloak.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakHttp;
import com.hookrelay.testsupport.keycloak.KeycloakSessions;
import com.hookrelay.testsupport.keycloak.KeycloakSessions.Tokens;
import com.hookrelay.testsupport.keycloak.KeycloakTestContainer;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.management.ManagementFactory;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterAll;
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

/**
 * Identity failure injection S-A3 of {@code docs/verification/phase-a-identity.md} section 8
 * (handed to remediation step R9.1): the JWKS endpoint answers five seconds late while console
 * requests with an unknown key ID arrive.
 *
 * <p>In-process equivalent of {@code tc qdisc ... netem delay 5s} on Keycloak's interface, which
 * section 8 allows: the backend's JWKS URI is a {@link DelayedJwksProxy} in front of the real
 * Keycloak test container, which forwards the real key set and can hold its answer. Every other
 * console setting is the {@code application.yml} default (2 s connect and read timeouts, a 100 ms
 * {@code jwks-unknown-kid-wait}, a 5-minute cache, at most two fetches per 30 s refetch interval).
 * Tokens are real Keycloak tokens from the code flow with PKCE; an unknown key ID is the real token
 * with a header naming a key the realm never published ({@link KeycloakSessions#withUnknownKid}).
 *
 * <p>The criterion is section 8's, as amended for finding R9.1-D3: each unknown-kid request holds a
 * request thread for at most the configured wait while the refetch it shares is in flight, and
 * everyone else's latency stays bounded, also while a wave larger than {@code
 * server.tomcat.threads.max} runs. Tomcat therefore runs {@value #REQUEST_THREADS} request threads
 * here and the first wave is {@value #FIRST_WAVE} unknown-kid requests, three times the pool, so
 * the pool stays full for about 300 ms; once every thread is busy, a cached-kid console request and
 * a machine request are sent. Before the fix (R9.1-D3 in {@code
 * docs/verification/FAILURE_INJECTION_EVIDENCE.md}) each unknown-kid request held its thread for
 * the 2 s read timeout and both other requests waited about 2 s for a thread.
 */
@Tag(Tags.E2E)
@Tag(Tags.FAILURE_INJECTION)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SlowJwksFailureInjectionTest extends AbstractHookRelayIntegrationTest {

  private static final DelayedJwksProxy JWKS =
      DelayedJwksProxy.start(KeycloakTestContainer.BACKCHANNEL + KeycloakSessions.CERTS_PATH);
  private static final Duration JWKS_DELAY = Duration.ofSeconds(5);

  /** Half the 2 s JWKS read timeout, which bounded every unknown-kid request before the fix. */
  private static final Duration BOUND = Duration.ofSeconds(1);

  private static final Duration REFETCH_INTERVAL = Duration.ofSeconds(30);

  /** Request threads of this context's Tomcat, lowered from 48 so the first wave exceeds them. */
  private static final int REQUEST_THREADS = 6;

  /** Three times the request threads: each holds its thread for the 100 ms wait. */
  private static final int FIRST_WAVE = 18;

  private static final int SECOND_WAVE = 4;
  private static final String ME = "/v1/console/me";
  private static final String UNAUTHENTICATED =
      "urn:hookrelay:problem:console-authentication-required";
  private static final String DASHBOARD_SECRET = KeycloakHttp.randomSecret();
  private static final String BACKEND_ADMIN_SECRET = KeycloakHttp.randomSecret();

  private static KeycloakAdmin admin;
  private static KeycloakSessions sessions;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.console.enabled", () -> "true");
    registry.add("hookrelay.console.oidc.issuer", () -> KeycloakSessions.ISSUER);
    registry.add("hookrelay.console.oidc.jwks-uri", JWKS::url);
    registry.add(
        "hookrelay.console.keycloak-admin.base-url", () -> KeycloakTestContainer.BACKCHANNEL);
    registry.add("hookrelay.console.keycloak-admin.client-secret", () -> BACKEND_ADMIN_SECRET);
    registry.add("server.tomcat.threads.max", () -> REQUEST_THREADS);
    registry.add("server.tomcat.threads.min-spare", () -> REQUEST_THREADS);
  }

  @BeforeAll
  static void configureRealm() throws Exception {
    KeycloakTestContainer keycloak = KeycloakTestContainer.instance();
    admin = new KeycloakAdmin(keycloak);
    KeycloakSessions.configureRealm(admin, DASHBOARD_SECRET, BACKEND_ADMIN_SECRET);
    sessions = new KeycloakSessions(keycloak, DASHBOARD_SECRET);
  }

  @AfterAll
  static void stopStub() {
    JWKS.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;

  private ConsoleHttp console;
  private MachineHttp machine;
  private ExecutorService requests;
  private ScheduledExecutorService sampler;

  @BeforeEach
  void clients() {
    console = new ConsoleHttp(port);
    machine = new MachineHttp(port);
    requests = Executors.newFixedThreadPool(FIRST_WAVE + 2);
    sampler = Executors.newSingleThreadScheduledExecutor();
  }

  @AfterEach
  void closeClients() {
    JWKS.delay(Duration.ZERO);
    BoundedShutdown.stopOrFail(requests, Duration.ofSeconds(10));
    BoundedShutdown.stopOrFail(sampler, Duration.ofSeconds(5));
    console.close();
    machine.close();
  }

  // ==================== S-A3: JWKS ENDPOINT SLOW ====================

  @Test
  void
      givenJwksAnswersFiveSecondsLate_whenUnknownKidWaveExceedsRequestThreads_thenEachFailsWithinTheWaitFetchesStayRateLimitedAndOthersUnaffected()
          throws Exception {
    // Given: a signed-in user whose key the backend fetched while the JWKS answered at once, and
    // a machine tenant
    Tokens tokens = sessions.signIn(admin.createVerifiedUser());
    OpenApiContract.expect(console.get(ME, tokens.accessToken()), 200);
    String apiKey = machineApiKey();
    OpenApiContract.expect(ingest(apiKey), 202);
    // The busy request threads of this application's own connector, read from Tomcat's thread
    // pool MBean for the local port: the tomcat.threads.busy meter can be bound to an earlier
    // embedded Tomcat of the same test JVM (e2eTest starts several) and then reads 0
    ObjectName threadPool = threadPoolOf(port);
    AtomicLong busyThreads = new AtomicLong();
    sampler.scheduleAtFixedRate(
        () -> busyThreads.accumulateAndGet(busyThreads(threadPool), Math::max),
        0,
        5,
        TimeUnit.MILLISECONDS);

    // When: the JWKS answers five seconds late; a wave of unknown-kid requests three times the
    // request threads arrives, and while it fills every thread a cached-kid console request and a
    // machine request, then a second wave
    double expiriesBefore = waitExpiries();
    JWKS.delay(JWKS_DELAY);
    Instant slowSince = Instant.now();
    List<Future<Timed>> firstWave = new ArrayList<>();
    for (int request = 0; request < FIRST_WAVE; request++) {
      firstWave.add(
          requests.submit(() ->
              timed(
                  "unknown-kid",
                  () -> console.get(ME, KeycloakSessions.withUnknownKid(tokens.accessToken())))));
    }
    Poll.until(
        Duration.ofSeconds(5),
        Duration.ofMillis(5),
        "the unknown-kid wave filling every request thread",
        () -> busyThreads(threadPool) >= REQUEST_THREADS);
    Future<Timed> cachedKid =
        requests.submit(() -> timed("cached-kid", () -> console.get(ME, tokens.accessToken())));
    Future<Timed> machineCall = requests.submit(() -> timed("machine", () -> ingest(apiKey)));
    List<Timed> results = new ArrayList<>();
    results.add(cachedKid.get(30, TimeUnit.SECONDS));
    results.add(machineCall.get(30, TimeUnit.SECONDS));
    for (Future<Timed> result : firstWave) {
      results.add(result.get(30, TimeUnit.SECONDS));
    }
    double firstWaveExpiries = waitExpiries() - expiriesBefore;
    List<Callable<Timed>> secondWave = new ArrayList<>();
    for (int request = 0; request < SECOND_WAVE; request++) {
      secondWave.add(() ->
          timed(
              "unknown-kid",
              () -> console.get(ME, KeycloakSessions.withUnknownKid(tokens.accessToken()))));
    }
    for (Future<Timed> result : requests.invokeAll(secondWave, 30, TimeUnit.SECONDS)) {
      results.add(result.get());
    }
    Duration slowPhase = Duration.between(slowSince, Instant.now());
    long slowFetches = JWKS.fetchesSince(slowSince);
    LoggerFactory.getLogger(SlowJwksFailureInjectionTest.class)
        .info(
            "R9.1 S-A3 requests in order: {}; JWKS fetches={}; busy Tomcat threads max {}",
            results,
            slowFetches,
            busyThreads.get());

    // Then: the first wave really filled the pool
    assertThat(busyThreads.get()).isEqualTo(REQUEST_THREADS);
    // Then: every unknown-kid request is the console 401 well before the 2 s read timeout, not
    // after the five-second delay, and never 5xx
    List<Timed> unknown =
        results.stream().filter(timed -> timed.kind().equals("unknown-kid")).toList();
    assertThat(unknown).hasSize(FIRST_WAVE + SECOND_WAVE);
    for (Timed timed : unknown) {
      OpenApiContract.expect(timed.response(), 401);
      assertThat(KeycloakHttp.JSON.readTree(timed.response().body()).path("type").asString())
          .isEqualTo(UNAUTHENTICATED);
      assertThat(timed.latency()).as("unknown-kid latency").isLessThan(BOUND);
    }
    // Then: each request of the first wave was refused because its wait expired, the refetch
    // running off the request thread
    assertThat(firstWaveExpiries).isEqualTo(FIRST_WAVE);
    // Then: at most two fetches reached the JWKS within the refetch interval
    assertThat(slowPhase).isLessThan(REFETCH_INTERVAL);
    assertThat(slowFetches).isBetween(1L, 2L);
    // Then: the cached key and the machine API, sent while the wave filled the pool, are unaffected
    Timed cached =
        results.stream()
            .filter(timed -> timed.kind().equals("cached-kid"))
            .findFirst()
            .orElseThrow();
    OpenApiContract.expect(cached.response(), 200);
    assertThat(cached.latency()).as("cached-kid latency").isLessThan(BOUND);
    Timed machineRequest =
        results.stream().filter(timed -> timed.kind().equals("machine")).findFirst().orElseThrow();
    OpenApiContract.expect(machineRequest.response(), 202);
    assertThat(machineRequest.latency()).as("machine latency").isLessThan(BOUND);
    long p99 = unknown.stream().mapToLong(timed -> timed.latency().toMillis()).max().orElseThrow();
    LoggerFactory.getLogger(SlowJwksFailureInjectionTest.class)
        .info(
            "R9.1 S-A3: {} unknown-kid requests all 401, slowest {} ms; JWKS fetches during the {}"
                + " ms slow phase={}; cached kid {} ms; machine {} ms; busy Tomcat threads max {} of"
                + " {}; first-wave wait expiries {}",
            unknown.size(),
            p99,
            slowPhase.toMillis(),
            slowFetches,
            cached.latency().toMillis(),
            machineRequest.latency().toMillis(),
            busyThreads.get(),
            REQUEST_THREADS,
            (long) firstWaveExpiries);
  }

  // ==================== HELPERS ====================

  private double waitExpiries() {
    return meters.get(HookRelayMeters.CONSOLE_JWKS_UNKNOWN_KID_WAIT_EXPIRIES).counter().count();
  }

  /** One timed request: what it was, its response, how long it took. */
  private record Timed(String kind, HttpResponse<String> response, Duration latency) {
    @Override
    public String toString() {
      return "Timed[" + kind + ", status=" + response.statusCode() + ", " + latency + "]";
    }
  }

  @FunctionalInterface
  private interface Request {
    HttpResponse<String> send() throws Exception;
  }

  private static Timed timed(String kind, Request request) throws Exception {
    long started = System.nanoTime();
    HttpResponse<String> response = request.send();
    return new Timed(kind, response, Duration.ofNanos(System.nanoTime() - started));
  }

  private HttpResponse<String> ingest(String apiKey) throws Exception {
    return machine.send(
        "POST",
        "/v1/events",
        apiKey,
        "{\"eventType\":\"resilience.jwks\",\"data\":{\"r91\":true}}",
        Map.of());
  }

  /** Tomcat's {@code ThreadPool} MBean of the connector listening on {@code localPort}. */
  private static ObjectName threadPoolOf(int localPort) throws JMException {
    MBeanServer server = ManagementFactory.getPlatformMBeanServer();
    for (ObjectName name :
        server.queryNames(new ObjectName("Tomcat:type=ThreadPool,name=*"), null)) {
      if (Integer.valueOf(localPort).equals(server.getAttribute(name, "localPort"))) {
        return name;
      }
    }
    throw new IllegalStateException("No Tomcat thread pool MBean for port " + localPort);
  }

  private static long busyThreads(ObjectName threadPool) {
    try {
      return ((Number)
              ManagementFactory.getPlatformMBeanServer()
                  .getAttribute(threadPool, "currentThreadsBusy"))
          .longValue();
    } catch (JMException unreadable) {
      throw new IllegalStateException("Tomcat thread pool MBean not readable", unreadable);
    }
  }

  /** A project with a usable API key; the key is never printed. */
  private String machineApiKey() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'r91-sa3')", organization);
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, ?, 'development')",
        project,
        organization,
        "r91-sa3-" + project);
    return new ConsoleFixtures(jdbc, null).apiKey(project, "r91-sa3").rawKey();
  }
}
