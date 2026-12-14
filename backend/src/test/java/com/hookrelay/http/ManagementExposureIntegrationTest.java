package com.hookrelay.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The private management listener (remediation step R6.1, ADR-011 amendment, ADR-022): Actuator
 * serves {@code health}, {@code prometheus} and {@code info} on the management port only, and the
 * public listener serves no Actuator path at all.
 *
 * <p>The application runs with outbox publishing, fan-out and the delivery dispatcher enabled
 * ({@link AbstractDispatcherEnabledIntegrationTest}) on the shared PostgreSQL and RabbitMQ, so the
 * scrape holds the engine's meters, the worker pool binder and the HTTP-client pool binder. Under
 * {@code RANDOM_PORT} Spring Boot gives the configured management port a random port of its own,
 * injected with {@link LocalManagementPort}.
 *
 * <p>The cardinality gate inspects every {@code hookrelay.*} meter of the application's registry:
 * tag keys come from the catalogue's closed set, tag values are short enumeration tokens (never an
 * identifier, URL or host), and every meter name appears in {@code docs/observability.md}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ManagementExposureIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final String KEY_PREFIX = "mgmtexp";
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);
  private static final Path CATALOGUE = Path.of("../docs/observability.md");

  /** Tag keys a {@code hookrelay.*} meter may carry (docs/observability.md, "Tag policy"). */
  private static final Set<String> ALLOWED_TAG_KEYS =
      Set.of(
          "application",
          "outcome",
          "status_class",
          "error_code",
          "reason",
          "loop",
          "status",
          "operation",
          "table",
          "kind");

  /** A bounded enumeration token: letters, digits, {@code _ . -}, at most 64 characters. */
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

  private static final Pattern UUID_PREFIX =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-", Pattern.CASE_INSENSITIVE);

  @LocalServerPort private int port;
  @LocalManagementPort private int managementPort;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private MeterRegistry registry;

  private HttpClient client;
  private UUID projectId;
  private String apiKey;

  @BeforeEach
  void seedProjectAndApiKey() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    UUID organizationId = UUID.randomUUID();
    projectId = UUID.randomUUID();
    apiKey = "hr_live_" + KEY_PREFIX + "_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,'management')", organizationId);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        projectId,
        organizationId,
        projectId.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'mgmt',?,?)",
        UUID.randomUUID(),
        projectId,
        KEY_PREFIX,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void releaseApiKeyPrefix() {
    client.close();
    jdbc.update("DELETE FROM api_keys WHERE project_id=? AND key_prefix=?", projectId, KEY_PREFIX);
  }

  // ==================== PRIVATE LISTENER TESTS ====================

  @Test
  void
      givenPrivateManagementPort_whenScrapingPrometheus_thenExpositionContainsHookrelayAndRuntimeMeters()
          throws Exception {
    // Given: one authenticated event ingestion on the public listener; the counter is
    // cumulative for the shared context, so other tests may have counted events before
    double createdBefore = createdEvents();
    OpenApiContract.expect(ingestEvent(), 202);
    double createdAfter = createdEvents();

    // When
    HttpResponse<String> scrape = management("/actuator/prometheus");

    // Then: the exposition is served on the management port and holds the catalogue's meters
    assertThat(scrape.statusCode()).as(scrape.body()).isEqualTo(200);
    assertThat(scrape.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("text/plain"));
    assertThat(createdAfter - createdBefore).isEqualTo(1.0);
    String body = scrape.body();
    assertThat(body)
        .containsPattern(
            sample(
                "hookrelay_events_ingested_total",
                "outcome=\"created\"",
                Double.toString(createdAfter)))
        .containsPattern(sample("hookrelay_auth_requests_total", "outcome=\"authenticated\"", ""))
        .contains("jvm_memory_used_bytes{")
        .contains("hikaricp_connections_active{")
        .contains("tomcat_threads_busy_threads{")
        .contains("http_server_requests_seconds_count{")
        .containsPattern(sample("executor_active_threads", "name=\"delivery-worker\"", ""))
        .containsPattern(sample("httpcomponents_httpclient_pool_total_max", "httpclient=", "16.0"))
        .containsPattern(sample("hookrelay_scheduler_loop_last_success_seconds", "loop=", ""))
        .contains("hookrelay_delivery_queued{")
        .contains("hookrelay_delivery_dead_lettered_oldest_age_seconds{")
        .contains("hookrelay_metrics_sampler_failures_total{")
        .contains("hookrelay_broker_connected{")
        .contains("hookrelay_fanout_paused{")
        .contains("hookrelay_outbox_oldest_unpublished_age_seconds{");
  }

  @Test
  void givenManagementPort_whenRequestingHealthProbes_thenServedWithComponentsWithoutCredentials()
      throws Exception {
    // Given: no API key

    // When
    HttpResponse<String> health = management("/actuator/health");
    HttpResponse<String> readiness = management("/actuator/health/readiness");
    HttpResponse<String> liveness = management("/actuator/health/liveness");

    // Then: the probes answer and the private listener shows the components
    assertThat(health.statusCode()).as(health.body()).isEqualTo(200);
    assertThat(readiness.statusCode()).as(readiness.body()).isEqualTo(200);
    assertThat(liveness.statusCode()).as(liveness.body()).isEqualTo(200);
    JsonNode components = mapper.readTree(health.body()).path("components");
    assertThat(components.has("db")).as(health.body()).isTrue();
  }

  @Test
  void givenManagementPort_whenRequestingInfo_thenBuildVersionPresent() throws Exception {
    // Given: the build-info properties the Spring Boot Gradle plugin writes

    // When
    HttpResponse<String> info = management("/actuator/info");

    // Then: build coordinates only; the environment, Java, OS and process contributors stay off
    assertThat(info.statusCode()).as(info.body()).isEqualTo(200);
    JsonNode body = mapper.readTree(info.body());
    assertThat(body.path("build").path("version").asString()).isEqualTo("0.1.0-SNAPSHOT");
    assertThat(body.path("build").path("artifact").asString()).isNotBlank();
    assertThat(body.has("env")).isFalse();
    assertThat(body.has("java")).isFalse();
    assertThat(body.has("os")).isFalse();
    assertThat(body.has("process")).isFalse();
  }

  @Test
  void givenManagementRequests_whenScrapingPrometheus_thenNoHttpServerRequestsSampleForThem()
      throws Exception {
    // Given: probes and scrapes on the management listener only
    for (String path :
        List.of("/actuator/health", "/actuator/health/readiness", "/actuator/prometheus")) {
      assertThat(management(path).statusCode()).as("GET %s", path).isEqualTo(200);
    }

    // When
    String body = management("/actuator/prometheus").body();

    // Then: the management child context records no http.server.requests, so scrapes and probes
    // cannot dilute the API's 5xx ratio (HookRelayApi5xxRatio also excludes /actuator URIs)
    assertThat(body.lines().filter(line -> line.startsWith("http_server_requests_seconds")))
        .noneMatch(line -> line.contains("uri=\"/actuator"));
  }

  // ==================== EXPOSURE BOUNDARY TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/actuator",
        "/actuator/health",
        "/actuator/health/readiness",
        "/actuator/prometheus",
        "/actuator/info",
        "/actuator/metrics"
      })
  void givenPublicPort_whenRequestingAnyActuatorPath_thenNeverServed(String path) throws Exception {
    // Given: the public listener, with and without a valid key

    // When
    HttpResponse<String> anonymous = publicRequest(path, null);
    HttpResponse<String> authenticated = publicRequest(path, apiKey);

    // Then: default-deny answers 401 without a key (ruling X-07); with a key the path is unknown
    OpenApiContract.expectUnmatched(anonymous, "GET", path, 401);
    OpenApiContract.expectUnmatched(authenticated, "GET", path, 404);
    assertThat(authenticated.body())
        .doesNotContain("hookrelay_")
        .doesNotContain("\"status\":\"UP\"");
  }

  @ParameterizedTest
  @CsvSource({
    "/v1/endpoints, false",
    "/v1/endpoints, true",
    "/v1/events, true",
    "/actuator, false",
    "/actuator/env, false",
    "/actuator/beans, false",
    "/actuator/metrics, false",
    "/actuator/configprops, false",
    "/actuator/heapdump, false"
  })
  void givenManagementPort_whenRequestingApiOrUnexposedEndpoints_thenNotFound(
      String path, boolean withKey) throws Exception {
    // Given: the management listener, which runs no API controller and no admission filter

    // When
    HttpResponse<String> response = management(path, withKey ? apiKey : null);

    // Then
    assertThat(response.statusCode()).as("GET %s (key: %s)", path, withKey).isEqualTo(404);
  }

  // ==================== CARDINALITY TESTS ====================

  @Test
  void givenRegistry_whenAllHookrelayMetersInspected_thenTagKeysWhitelistedAndValuesNotIdentifiers()
      throws Exception {
    // Given: traffic on the public listener (an accepted event and an unauthenticated request)
    OpenApiContract.expect(ingestEvent(), 202);
    OpenApiContract.expect(publicRequest("/v1/endpoints", null), 401);
    String catalogue = Files.readString(CATALOGUE);

    // When
    List<Meter> meters =
        registry.getMeters().stream()
            .filter(meter -> meter.getId().getName().startsWith("hookrelay."))
            .toList();

    // Then: every hookrelay meter is catalogued, with whitelisted keys and bounded values
    assertThat(meters).hasSizeGreaterThan(20);
    for (Meter meter : meters) {
      String name = meter.getId().getName();
      assertThat(catalogue).as("docs/observability.md lists %s", name).contains("`" + name + "`");
      for (Tag tag : meter.getId().getTags()) {
        assertThat(ALLOWED_TAG_KEYS).as("tag key of %s", name).contains(tag.getKey());
        assertThat(tag.getValue())
            .as("%s{%s}", name, tag.getKey())
            .matches(TOKEN)
            .doesNotContainPattern(UUID_PREFIX);
      }
    }
  }

  // ==================== HELPERS ====================

  /**
   * A sample line of {@code metric} whose labels include {@code label}, ending with {@code value}.
   */
  private static Pattern sample(String metric, String label, String value) {
    return Pattern.compile(
        "(?m)^"
            + Pattern.quote(metric)
            + "\\{[^}]*"
            + Pattern.quote(label)
            + "[^}]*\\} "
            + (value.isEmpty() ? "" : Pattern.quote(value) + "(?:\\s|$)"));
  }

  /** The cumulative count of created events in the application's registry. */
  private double createdEvents() {
    Counter counter =
        registry.find("hookrelay.events.ingested").tag("outcome", "created").counter();
    return counter == null ? 0.0 : counter.count();
  }

  private HttpResponse<String> ingestEvent() throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(HTTP_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("X-Api-Key", apiKey)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "{\"eventType\":\"metrics.checked\",\"data\":{\"probe\":true}}"))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> publicRequest(String path, String key)
      throws IOException, InterruptedException {
    return get("http://127.0.0.1:" + port + path, key);
  }

  private HttpResponse<String> management(String path) throws IOException, InterruptedException {
    return management(path, null);
  }

  private HttpResponse<String> management(String path, String key)
      throws IOException, InterruptedException {
    return get("http://127.0.0.1:" + managementPort + path, key);
  }

  private HttpResponse<String> get(String url, String key)
      throws IOException, InterruptedException {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(HTTP_TIMEOUT);
    if (key != null) {
      builder.header("X-Api-Key", key);
    }
    return client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }
}
