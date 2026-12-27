package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.DockerClient;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Health semantics on the private management port (remediation step R6.2, audit M-02, decision
 * D-11, ADR-022): readiness is the application's readiness state plus PostgreSQL and never
 * RabbitMQ, liveness is the liveness state plus {@code ping}, and the aggregate has no {@code
 * rabbit} component.
 *
 * <p>The broker address points at a loopback port that was bound and closed, so every connection
 * attempt is refused, as during a broker outage. {@code spring.rabbitmq.addresses} takes precedence
 * over the host and port the base class registers. PostgreSQL is the real shared server; the pause
 * test freezes its container through the Docker API and always unfreezes it. Test classes run one
 * after another in one JVM, and every other context of the JVM is closed by then
 * ({@code @DirtiesContext(AFTER_CLASS)}), so the pause affects this context only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HealthGroupsIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration DATABASE_DEADLINE = Duration.ofSeconds(30);

  /**
   * The rate at which liveness is sampled and readiness probed again. Every readiness probe opens a
   * session of its own ({@code DatabaseHealthIndicator}), so the pool does not matter here.
   */
  private static final Duration PROBE_INTERVAL = Duration.ofSeconds(1);

  private static final int CLOSED_BROKER_PORT = closedLoopbackPort();

  @LocalManagementPort private int managementPort;
  @Autowired private ObjectMapper mapper;
  @Autowired private ApplicationContext context;
  @Autowired private DataSource pool;

  private HttpClient client;

  @DynamicPropertySource
  static void unreachableBroker(DynamicPropertyRegistry registry) {
    registry.add("spring.rabbitmq.addresses", () -> "127.0.0.1:" + CLOSED_BROKER_PORT);
  }

  @BeforeEach
  void createClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterEach
  void closeClient() {
    client.close();
  }

  // ==================== BROKER INDEPENDENCE TESTS ====================

  @Test
  void givenBrokerUnreachable_whenReadinessProbed_thenUpWithOnlyReadinessStateAndDb()
      throws Exception {
    // Given: no broker listens on the configured address

    // When
    HttpResponse<String> readiness = probe("/actuator/health/readiness");

    // Then
    assertThat(readiness.statusCode()).as(readiness.body()).isEqualTo(200);
    JsonNode body = mapper.readTree(readiness.body());
    assertThat(body.path("status").asString()).isEqualTo("UP");
    assertThat(componentNames(body)).containsExactlyInAnyOrder("readinessState", "db");
  }

  @Test
  void givenBrokerUnreachable_whenAggregateHealthProbed_thenRabbitAbsentAndStatusUp()
      throws Exception {
    // Given: no broker listens on the configured address

    // When
    HttpResponse<String> health = probe("/actuator/health");

    // Then
    assertThat(health.statusCode()).as(health.body()).isEqualTo(200);
    JsonNode body = mapper.readTree(health.body());
    assertThat(body.path("status").asString()).isEqualTo("UP");
    assertThat(componentNames(body)).contains("db").doesNotContain("rabbit");
  }

  @Test
  void givenBrokerUnreachable_whenLivenessProbed_thenUp() throws Exception {
    // Given: no broker listens on the configured address

    // When
    HttpResponse<String> liveness = probe("/actuator/health/liveness");

    // Then
    assertThat(liveness.statusCode()).as(liveness.body()).isEqualTo(200);
    JsonNode body = mapper.readTree(liveness.body());
    assertThat(body.path("status").asString()).isEqualTo("UP");
    assertThat(componentNames(body)).isSubsetOf("livenessState", "ping");
  }

  // ==================== READINESS STATE TESTS ====================

  @Test
  void givenReadinessRefusingTraffic_whenProbed_thenServiceUnavailable() throws Exception {
    // Given: the application refuses traffic, as during graceful shutdown
    AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
    try {
      // When
      HttpResponse<String> refusing = probe("/actuator/health/readiness");

      // Then
      assertThat(refusing.statusCode()).as(refusing.body()).isEqualTo(503);
      assertThat(mapper.readTree(refusing.body()).path("status").asString())
          .isEqualTo("OUT_OF_SERVICE");
    } finally {
      AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
    }

    // And when traffic is accepted again, readiness recovers
    HttpResponse<String> accepting = probe("/actuator/health/readiness");
    assertThat(accepting.statusCode()).as(accepting.body()).isEqualTo(200);
  }

  // ==================== DATABASE DEPENDENCY TESTS ====================

  @Test
  void givenDatabasePaused_whenReadinessProbed_thenServiceUnavailableWhileLivenessStaysUp()
      throws Exception {
    // Given: readiness is up, then the PostgreSQL container is frozen
    assertThat(probe("/actuator/health/readiness").statusCode()).isEqualTo(200);
    PostgreSQLContainer postgres = SharedContainers.postgres();
    DockerClient docker = postgres.getDockerClient();
    AtomicInteger livenessProbes = new AtomicInteger();
    long pausedAt = System.nanoTime();
    docker.pauseContainerCmd(postgres.getContainerId()).exec();
    try {
      // When / Then: readiness turns 503 within the deadline while liveness stays 200
      Poll.until(
          DATABASE_DEADLINE,
          PROBE_INTERVAL,
          "readiness 503 with PostgreSQL paused",
          () -> readinessSamplingLiveness(livenessProbes) == 503);
      Duration untilNotReady = Duration.ofNanos(System.nanoTime() - pausedAt);
      System.out.printf(
          "R6.2 pause test: readiness 503 %d ms after the pause; %d liveness probes, all 200%n",
          untilNotReady.toMillis(), livenessProbes.get());
      // Liveness was sampled about once a second (half that rate leaves room for slow probes)
      assertThat(livenessProbes.get()).isGreaterThanOrEqualTo((int) untilNotReady.toSeconds() / 2);
    } finally {
      docker.unpauseContainerCmd(postgres.getContainerId()).exec();
    }

    // And when the database is back, readiness recovers
    long unpausedAt = System.nanoTime();
    Poll.until(
        DATABASE_DEADLINE,
        PROBE_INTERVAL,
        "readiness 200 after PostgreSQL resumed",
        () -> statusOrTimeout("/actuator/health/readiness") == 200);
    System.out.printf(
        "R6.2 pause test: readiness 200 again %d ms after the unpause%n",
        Duration.ofNanos(System.nanoTime() - unpausedAt).toMillis());
    assertThat(probe("/actuator/health/liveness").statusCode()).isEqualTo(200);
  }

  @Test
  void givenPoolExhausted_whenReadinessProbed_thenUpBecausePostgresAnswers() throws Exception {
    // Given: every pooled connection is in use, as while commits are slow
    List<Connection> borrowed = new ArrayList<>();
    try {
      int poolSize = pool.unwrap(HikariDataSource.class).getMaximumPoolSize();
      for (int connection = 0; connection < poolSize; connection++) {
        borrowed.add(pool.getConnection());
      }

      // When
      HttpResponse<String> readiness = probe("/actuator/health/readiness");

      // Then: the instance stays in rotation, so the edge does not refuse every request
      assertThat(readiness.statusCode()).as(readiness.body()).isEqualTo(200);
      assertThat(componentNames(mapper.readTree(readiness.body())))
          .containsExactlyInAnyOrder("readinessState", "db");
    } finally {
      for (Connection connection : borrowed) {
        connection.close();
      }
    }
  }

  // ==================== HELPERS ====================

  private void assertLivenessUp(AtomicInteger livenessProbes) {
    try {
      HttpResponse<String> liveness = probe("/actuator/health/liveness");
      livenessProbes.incrementAndGet();
      assertThat(liveness.statusCode()).as("liveness while paused").isEqualTo(200);
    } catch (IOException exception) {
      throw new AssertionError("liveness probe failed while PostgreSQL was paused", exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", exception);
    }
  }

  /**
   * Sends one readiness probe and, while it is outstanding (it can block until the HTTP timeout
   * while PostgreSQL is frozen), probes liveness once per {@link #PROBE_INTERVAL}, so liveness is
   * sampled about once a second throughout the pause rather than once per readiness probe.
   *
   * @return the readiness status code, or -1 when readiness did not answer within the HTTP timeout
   */
  private int readinessSamplingLiveness(AtomicInteger livenessProbes) {
    CompletableFuture<HttpResponse<String>> readiness =
        client.sendAsync(
            request("/actuator/health/readiness"), HttpResponse.BodyHandlers.ofString());
    assertLivenessUp(livenessProbes);
    while (true) {
      try {
        return readiness.get(PROBE_INTERVAL.toMillis(), TimeUnit.MILLISECONDS).statusCode();
      } catch (TimeoutException stillWaiting) {
        assertLivenessUp(livenessProbes);
      } catch (ExecutionException failure) {
        if (failure.getCause() instanceof HttpTimeoutException) {
          return -1;
        }
        throw new AssertionError("readiness probe failed", failure.getCause());
      } catch (InterruptedException exception) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted", exception);
      }
    }
  }

  /** The probe's status code, or -1 when the probe did not answer within the HTTP timeout. */
  private int statusOrTimeout(String path) {
    try {
      return probe(path).statusCode();
    } catch (HttpTimeoutException timeout) {
      return -1;
    } catch (IOException exception) {
      throw new AssertionError("probe " + path + " failed", exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", exception);
    }
  }

  private HttpResponse<String> probe(String path) throws IOException, InterruptedException {
    return client.send(request(path), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + path))
        .timeout(HTTP_TIMEOUT)
        .GET()
        .build();
  }

  private static Set<String> componentNames(JsonNode body) {
    return new HashSet<>(body.path("components").propertyNames());
  }

  private static int closedLoopbackPort() {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    } catch (IOException exception) {
      throw new IllegalStateException("Could not reserve a loopback port", exception);
    }
  }
}
