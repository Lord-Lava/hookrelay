package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Finding R9.1-D3 (S-A3 of {@code docs/verification/phase-a-identity.md} in its strong form): while
 * the JWKS endpoint does not answer, a wave of console requests whose tokens name an unknown key
 * ID, larger than Tomcat's request threads, must not hold those threads for the JWKS read timeout.
 * The cached-kid console request and the machine request sent while the wave fills every thread
 * stay fast, each unknown-kid request is refused with the console 401 well before the read timeout,
 * and the wave costs at most the two fetches per refetch interval of the rate limit.
 *
 * <p>Tomcat runs {@value #REQUEST_THREADS} request threads and the wave is {@value
 * #UNKNOWN_KID_WAVE} requests; every console setting is the {@code application.yml} default (2 s
 * connect and read timeouts, a 5-minute cache, two fetches per 30 s, {@code jwks-unknown-kid-wait}
 * 100 ms). The test provider holds its JWKS answers ({@link TestOidcProvider#holdJwks()}), so the
 * backend's fetch ends only at its own read timeout: the in-process equivalent of Keycloak
 * answering late. Before the fix every unknown-kid request waited for that fetch on its request
 * thread, and the cached-kid and machine requests waited about 2 s for a free thread.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleJwksSlowEndpointHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final int REQUEST_THREADS = 6;

  /**
   * Three times the request threads: each unknown-kid request holds its thread for the 100 ms wait,
   * so the pool stays full for about 300 ms, long enough for the 5 ms poll below to see it under CI
   * load, while the cached-kid and machine requests queue behind at most two rounds of the wave and
   * answer in about 300 ms (measured 304 to 318 ms), well inside the 1 s bound.
   */
  private static final int UNKNOWN_KID_WAVE = 18;

  /** Half the default 2 s JWKS read timeout, which bounded every request of the wave before. */
  private static final Duration BOUND = Duration.ofSeconds(1);

  private static final Duration REFETCH_INTERVAL = Duration.ofSeconds(30);
  private static final String ME = "/v1/console/me";
  private static final String UNAUTHENTICATED =
      "urn:hookrelay:problem:console-authentication-required";

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("server.tomcat.threads.max", () -> REQUEST_THREADS);
    registry.add("server.tomcat.threads.min-spare", () -> REQUEST_THREADS);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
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
    requests = Executors.newFixedThreadPool(UNKNOWN_KID_WAVE + 2);
    sampler = Executors.newSingleThreadScheduledExecutor();
  }

  @AfterEach
  void closeClients() {
    OIDC.releaseJwks();
    BoundedShutdown.stopOrFail(requests, Duration.ofSeconds(10));
    BoundedShutdown.stopOrFail(sampler, Duration.ofSeconds(5));
    console.close();
    machine.close();
  }

  // ==================== R9.1-D3: UNKNOWN-KID WAVE AGAINST A SLOW JWKS ====================

  @Test
  void givenJwksNotAnswering_whenUnknownKidWaveFillsEveryThread_thenCachedKidAndMachineStayFast()
      throws Exception {
    // Given: a cached key (the first request fetched the set) and a machine API key
    String cachedKid = OIDC.token().sign();
    OpenApiContract.expect(console.get(ME, cachedKid), 200);
    String apiKey = machineApiKey();
    OpenApiContract.expect(ingest(apiKey), 202);
    ObjectName threadPool = threadPoolOf(port);
    AtomicLong busyThreads = new AtomicLong();
    sampler.scheduleAtFixedRate(
        () -> busyThreads.accumulateAndGet(busyThreads(threadPool), Math::max),
        0,
        10,
        TimeUnit.MILLISECONDS);

    // When: the JWKS stops answering; more unknown-kid requests than request threads arrive at
    // once, and while they fill every thread a cached-kid console request and a machine request
    OIDC.holdJwks();
    int fetchesBefore = OIDC.jwksRequests();
    double expiriesBefore = waitExpiries();
    Instant slowSince = Instant.now();
    List<Future<Timed>> wave = new ArrayList<>();
    for (int request = 0; request < UNKNOWN_KID_WAVE; request++) {
      String unknownKid = OIDC.token().signWithUnknownKey();
      wave.add(requests.submit(() -> timed("unknown-kid", () -> console.get(ME, unknownKid))));
    }
    Poll.until(
        Duration.ofSeconds(5),
        Duration.ofMillis(5),
        "the unknown-kid wave filling every request thread",
        () -> busyThreads(threadPool) >= REQUEST_THREADS);
    Future<Timed> cached =
        requests.submit(() -> timed("cached-kid", () -> console.get(ME, cachedKid)));
    Future<Timed> machineCall = requests.submit(() -> timed("machine", () -> ingest(apiKey)));
    Timed cachedResult = cached.get(30, TimeUnit.SECONDS);
    Timed machineResult = machineCall.get(30, TimeUnit.SECONDS);
    List<Timed> unknown = new ArrayList<>();
    for (Future<Timed> result : wave) {
      unknown.add(result.get(30, TimeUnit.SECONDS));
    }
    Duration slowPhase = Duration.between(slowSince, Instant.now());
    int slowFetches = OIDC.jwksRequests() - fetchesBefore;
    LoggerFactory.getLogger(ConsoleJwksSlowEndpointHttpIntegrationTest.class)
        .info(
            "R9.1-D3 wave: {}; {}; unknown-kid {}; JWKS fetches {}; busy threads max {}",
            cachedResult,
            machineResult,
            unknown,
            slowFetches,
            busyThreads.get());

    // Then: the wave really filled the pool
    assertThat(busyThreads.get()).isEqualTo(REQUEST_THREADS);
    // Then: the cached key and the machine API are unaffected, well under the read timeout
    OpenApiContract.expect(cachedResult.response(), 200);
    assertThat(cachedResult.latency()).as("cached-kid latency").isLessThan(BOUND);
    OpenApiContract.expect(machineResult.response(), 202);
    assertThat(machineResult.latency()).as("machine latency").isLessThan(BOUND);
    // Then: every unknown-kid request is the console 401, well before the read timeout, never 5xx
    assertThat(unknown).hasSize(UNKNOWN_KID_WAVE);
    for (Timed timed : unknown) {
      OpenApiContract.expect(timed.response(), 401);
      assertThat(JSON.readTree(timed.response().body()).path("type").asString())
          .isEqualTo(UNAUTHENTICATED);
      assertThat(timed.latency()).as("unknown-kid latency").isLessThan(BOUND);
    }
    // Then: each unknown-kid request was refused because its wait expired, the refetch running
    assertThat(waitExpiries() - expiriesBefore).isEqualTo(UNKNOWN_KID_WAVE);
    // Then: the wave cost at most the two fetches per refetch interval
    assertThat(slowPhase).isLessThan(REFETCH_INTERVAL);
    assertThat(slowFetches).isBetween(1, 2);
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
        "{\"eventType\":\"console.jwks\",\"data\":{\"slow\":true}}",
        Map.of());
  }

  /** A project with a usable API key; the key is never printed. */
  private String machineApiKey() {
    ConsoleFixtures fixtures = new ConsoleFixtures(jdbc, OIDC);
    UUID organization = fixtures.organization("jwks-slow-" + UUID.randomUUID(), Map.of());
    UUID project = fixtures.project(organization, "jwks-slow-" + UUID.randomUUID());
    return fixtures.apiKey(project, "jwks-slow").rawKey();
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
}
