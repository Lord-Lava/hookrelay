package com.hookrelay.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.endpoint.application.EndpointSubscriptionService;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TlsReceiver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Executed proof of the outbound delivery pipeline (audit H-11; proves the H-01 and C-01 fixes
 * through the real wiring).
 *
 * <p>The application runs with outbox scheduling, fan-out and the delivery dispatcher enabled on
 * the shared Testcontainers PostgreSQL and RabbitMQ ({@link
 * AbstractDispatcherEnabledIntegrationTest}). Every scenario ingests an event with a real {@code
 * POST /v1/events}; the scheduled {@code OutboxPublisher}, the RabbitMQ {@code FanoutConsumer}, the
 * {@code DeliveryDispatcher}, the {@code DeliveryWorker} and the {@code SsrfSafeWebhookTransport}
 * then run unmodified until the loopback {@link TlsReceiver} has answered over real TLS. Nothing in
 * the pipeline is mocked. The only test seams are those of the base class: test DNS ({@code
 * receiver.test} resolves to 127.0.0.1), the loopback receiver address policy and the {@code
 * webhook-test} trust bundle.
 *
 * <p>Signatures are checked by an independent JDK implementation of {@code
 * docs/receiving-webhooks.md} sections 4 and 5 ({@link #signatureMatches}). The production signer
 * is deliberately not used, so a defect in it cannot verify itself.
 *
 * <p>Each scenario seeds its own project and uses its own receiver path with a path script, so the
 * scenarios cannot answer each other's requests. All waiting is bounded polling ({@link Poll}).
 *
 * <p>The retry scenario controls when its retry becomes due: this class's retry schedule has one
 * step of {@value #RETRY_STEP_MINUTES} minutes, so a failed attempt stays {@code RETRY_SCHEDULED}
 * while the test reads it, and the test then moves {@code next_attempt_at} to the database's now.
 * The dispatcher claims the retry on its own; only the wait is shortened.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Tag(Tags.E2E)
class EndToEndDeliveryIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final long RETRY_STEP_MINUTES = 30;
  private static final Duration RETRY_STEP = Duration.ofMinutes(RETRY_STEP_MINUTES);
  private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(200);
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);
  private static final long TIMESTAMP_TOLERANCE_SECONDS = 300;
  private static final String KEY_PREFIX = "e2etest";
  private static final String SIGNING_SECRET_PREFIX = "whsec_";
  private static final int SIGNING_KEY_BYTES = 32;
  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final String SIGNATURE_FORMAT = "^v1,[A-Za-z0-9+/]{43}=$";
  private static final String STANDARD_SECRET_MATERIAL = "^[A-Za-z0-9+/]{43}=$";

  /** 25 significant digits, beyond a double's precision (remediation step R5.5, audit M-19). */
  private static final String PRECISE_RATE = "1234567890.123456789012345";

  private static final String ORDER_DATA =
      "{\"amount\":\"10.00\",\"currency\":\"EUR\",\"rate\":" + PRECISE_RATE + "}";
  private static final InetAddress IPV4_LOOPBACK = InetAddress.ofLiteral("127.0.0.1");
  private static final Path SCRAPE_DIRECTORY = Path.of("build", "reports", "e2e-scrape");
  private static final Pattern SCRAPE_DELIVERED =
      sample("hookrelay_delivery_terminal_total", "reason=\"none\"", "status=\"DELIVERED\"");

  @DynamicPropertySource
  static void retryStepFlavour(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.delivery.retry.schedule", () -> RETRY_STEP_MINUTES + "m");
  }

  @LocalServerPort private int port;
  @LocalManagementPort private int managementPort;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EndpointService endpointService;
  @Autowired private EndpointSubscriptionService subscriptionService;

  private HttpClient client;
  private UUID projectId;
  private String apiKey;

  @BeforeEach
  void seedProjectAndApiKey() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    receiver.clearRecordings();
    UUID organizationId = UUID.randomUUID();
    projectId = UUID.randomUUID();
    apiKey = "hr_live_" + KEY_PREFIX + "_" + UUID.randomUUID().toString().replace("-", "");
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?,'e2e-delivery')", organizationId);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        projectId,
        organizationId,
        projectId.toString());
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'e2e',?,?)",
        UUID.randomUUID(),
        projectId,
        KEY_PREFIX,
        ApiKeyAuthService.sha256(apiKey));
  }

  @AfterEach
  void releaseApiKeyPrefix() {
    client.close();
    // key_prefix is unique across projects; the next scenario seeds a new key with this prefix.
    jdbc.update("DELETE FROM api_keys WHERE project_id=? AND key_prefix=?", projectId, KEY_PREFIX);
  }

  // ==================== SUCCESSFUL DELIVERY TESTS ====================

  @Test
  void
      givenSubscribedTlsReceiver_whenEventIngestedOverHttp_thenDeliveredAndSignatureVerifiedIndependently()
          throws IOException, InterruptedException, GeneralSecurityException {
    // Given
    String path = "/hook";
    receiver.script(path).defaultResponse(ScriptedResponse.status(200));
    RegisteredEndpoint endpoint = registerReceiverEndpoint(path, "order.created");

    // When
    AcceptedEvent accepted = ingest("order.created");

    // Then: the pipeline reaches DELIVERED from the HTTP ingestion alone
    UUID deliveryId = awaitStatus(accepted.eventId(), endpoint.id(), "DELIVERED");

    // Then: persistence
    assertThat(deliveryCount(accepted.eventId())).isEqualTo(1);
    Map<String, Object> delivery = delivery(deliveryId);
    assertThat(delivery)
        .containsEntry("status", "DELIVERED")
        .containsEntry("destination_url", receiverDeliveryUrl(path))
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", null)
        .containsEntry("next_attempt_at", null)
        .containsEntry("lease_owner", null)
        .containsEntry("lease_token", null)
        .containsEntry("lease_expires_at", null);
    assertThat(delivery.get("terminal_at")).isNotNull();
    assertThat(attempts(deliveryId))
        .singleElement()
        .satisfies(attempt -> assertAttempt(attempt, 1, "SUCCEEDED", 200, null));
    assertThat(cycles(deliveryId))
        .singleElement()
        .satisfies(cycle -> assertTerminalCycleZero(cycle, "DELIVERED"));
    assertThat(outboxStatuses(accepted.eventId())).containsExactly("PUBLISHED");
    FanoutRow fanout = fanout(accepted.eventId());
    assertThat(fanout.recipientCount()).isEqualTo(1);

    // Then: the captured request honours the delivery contract
    RecordedRequest request = singleRequestTo(path);
    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.requestTarget()).isEqualTo(path);
    assertThat(request.httpVersion()).isEqualTo("HTTP/1.1");
    assertThat(request.firstHeader("Host")).contains(TlsReceiver.HOSTNAME);
    assertThat(request.sniNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(request.tlsProtocol()).isIn("TLSv1.3", "TLSv1.2");
    assertThat(request.remoteAddress().getAddress()).isEqualTo(IPV4_LOOPBACK);
    assertThat(request.firstHeader("Content-Type"))
        .hasValueSatisfying(value -> assertThat(mediaType(value)).isEqualTo("application/json"));
    assertThat(request.firstHeader("webhook-id")).contains(deliveryId.toString());
    assertThat(request.firstHeader("webhook-timestamp"))
        .hasValueSatisfying(EndToEndDeliveryIntegrationTest::assertFreshTimestamp);
    assertThat(request.firstHeader("webhook-signature"))
        .hasValueSatisfying(value -> assertThat(value).matches(SIGNATURE_FORMAT));
    assertThat(request.body()).isEqualTo(fanout.body());
    assertEnvelope(request.body(), accepted, "order.created");
    assertThat(new String(request.body(), StandardCharsets.UTF_8))
        .as("the delivered body keeps every digit of the posted number")
        .contains("\"rate\":" + PRECISE_RATE);

    // Then: the signature verifies with the endpoint's one-time secret, computed independently
    assertThat(signatureMatches(endpoint.signingSecret(), request))
        .as("independent HMAC-SHA256 over the captured raw body matches a v1 signature item")
        .isTrue();
  }

  @Test
  void givenTwoDeliveriesToDifferentEndpoints_whenProcessed_thenEachBodyIsSignedWithItsOwnSecret()
      throws IOException, InterruptedException, GeneralSecurityException {
    // Given
    String firstPath = "/orders-first";
    String secondPath = "/orders-second";
    receiver.script(firstPath).defaultResponse(ScriptedResponse.status(200));
    receiver.script(secondPath).defaultResponse(ScriptedResponse.status(200));
    RegisteredEndpoint first = registerReceiverEndpoint(firstPath, "order.created");
    RegisteredEndpoint second = registerReceiverEndpoint(secondPath, "order.created");

    // When
    AcceptedEvent accepted = ingest("order.created");

    // Then
    UUID firstDeliveryId = awaitStatus(accepted.eventId(), first.id(), "DELIVERED");
    UUID secondDeliveryId = awaitStatus(accepted.eventId(), second.id(), "DELIVERED");
    assertThat(fanout(accepted.eventId()).recipientCount()).isEqualTo(2);
    RecordedRequest toFirst = singleRequestTo(firstPath);
    RecordedRequest toSecond = singleRequestTo(secondPath);
    assertThat(toFirst.firstHeader("webhook-id")).contains(firstDeliveryId.toString());
    assertThat(toSecond.firstHeader("webhook-id")).contains(secondDeliveryId.toString());
    assertThat(toFirst.body()).isEqualTo(toSecond.body());
    assertThat(first.signingSecret().equals(second.signingSecret()))
        .as("each endpoint has its own signing secret")
        .isFalse();
    assertThat(signatureMatches(first.signingSecret(), toFirst))
        .as("first delivery verifies with the first endpoint's secret")
        .isTrue();
    assertThat(signatureMatches(second.signingSecret(), toSecond))
        .as("second delivery verifies with the second endpoint's secret")
        .isTrue();
    assertThat(signatureMatches(second.signingSecret(), toFirst))
        .as("first delivery must not verify with the second endpoint's secret")
        .isFalse();
    assertThat(signatureMatches(first.signingSecret(), toSecond))
        .as("second delivery must not verify with the first endpoint's secret")
        .isFalse();
  }

  // ==================== FAILURE CLASSIFICATION TESTS ====================

  @Test
  void
      givenReceiverReturning410_whenEventIngested_thenDeadLetteredWithHttp4xxAfterExactlyOneAttempt()
          throws IOException, InterruptedException, GeneralSecurityException {
    // Given
    String path = "/gone";
    receiver.script(path).defaultResponse(ScriptedResponse.status(410));
    RegisteredEndpoint endpoint = registerReceiverEndpoint(path, "order.cancelled");

    // When
    AcceptedEvent accepted = ingest("order.cancelled");

    // Then
    UUID deliveryId = awaitStatus(accepted.eventId(), endpoint.id(), "DEAD_LETTERED");
    Map<String, Object> delivery = delivery(deliveryId);
    assertThat(delivery)
        .containsEntry("attempt_count", 1)
        .containsEntry("last_error_code", "HTTP_4XX")
        .containsEntry("next_attempt_at", null)
        .containsEntry("lease_owner", null);
    assertThat(delivery.get("terminal_at")).isNotNull();
    assertThat(attempts(deliveryId))
        .singleElement()
        .satisfies(attempt -> assertAttempt(attempt, 1, "PERMANENT_FAILURE", 410, "HTTP_4XX"));
    assertThat(cycles(deliveryId))
        .singleElement()
        .satisfies(cycle -> assertTerminalCycleZero(cycle, "DEAD_LETTERED"));
    // DEAD_LETTERED is terminal and never claimable, so no retry can follow this request.
    RecordedRequest request = singleRequestTo(path);
    assertThat(request.firstHeader("webhook-id")).contains(deliveryId.toString());
    assertThat(signatureMatches(endpoint.signingSecret(), request))
        .as("the rejected request was still correctly signed")
        .isTrue();
  }

  @Test
  void givenReceiverReturning503Once_whenEventIngested_thenRetryScheduledWithHttp5xxThenDelivered()
      throws IOException, InterruptedException, GeneralSecurityException {
    // Given
    String path = "/flaky";
    receiver
        .script(path)
        .enqueue(ScriptedResponse.status(503))
        .defaultResponse(ScriptedResponse.status(200));
    RegisteredEndpoint endpoint = registerReceiverEndpoint(path, "order.updated");

    // When
    AcceptedEvent accepted = ingest("order.updated");

    // Then: the first attempt is retryable and the retry is persisted, not slept on. The delivery
    // and its attempts are read in one statement, so they describe one committed state.
    UUID deliveryId = awaitStatus(accepted.eventId(), endpoint.id(), "RETRY_SCHEDULED");
    List<Map<String, Object>> firstFailure = deliveryWithAttempts(deliveryId);
    assertThat(firstFailure)
        .singleElement()
        .satisfies(row -> {
          assertThat(row)
              .containsEntry("status", "RETRY_SCHEDULED")
              .containsEntry("attempt_count", 1)
              .containsEntry("last_error_code", "HTTP_5XX")
              .containsEntry("lease_owner", null);
          assertAttempt(row, 1, "RETRYABLE_FAILURE", 503, "HTTP_5XX");
          // Equal jitter around the one step, measured from the attempt's completion (+/- 5 s)
          Instant completedAt = instant(row.get("completed_at"));
          assertThat(instant(row.get("next_attempt_at")))
              .isBetween(
                  completedAt.plus(RETRY_STEP.dividedBy(2)).minusSeconds(5),
                  completedAt.plus(RETRY_STEP.multipliedBy(3).dividedBy(2)).plusSeconds(5));
        });
    assertThat(requestsTo(path)).as("no retry was sent before it was due").hasSize(1);

    // When: the scheduled retry is made due now
    int madeDue =
        jdbc.update(
            """
            UPDATE deliveries SET next_attempt_at = clock_timestamp()
            WHERE project_id=? AND id=? AND status='RETRY_SCHEDULED'
            """,
            projectId,
            deliveryId);
    assertThat(madeDue).isEqualTo(1);

    // Then: the dispatcher claims the retry and it delivers
    awaitStatus(accepted.eventId(), endpoint.id(), "DELIVERED");
    assertThat(delivery(deliveryId))
        .containsEntry("attempt_count", 2)
        .containsEntry("last_error_code", null);
    List<Map<String, Object>> attempts = attempts(deliveryId);
    assertThat(attempts).hasSize(2);
    assertAttempt(attempts.get(0), 1, "RETRYABLE_FAILURE", 503, "HTTP_5XX");
    assertAttempt(attempts.get(1), 2, "SUCCEEDED", 200, null);
    assertThat(cycles(deliveryId))
        .singleElement()
        .satisfies(cycle -> assertTerminalCycleZero(cycle, "DELIVERED"));
    List<RecordedRequest> requests = requestsTo(path);
    assertThat(requests).hasSize(2);
    for (RecordedRequest request : requests) {
      assertThat(request.firstHeader("webhook-id")).contains(deliveryId.toString());
      assertThat(request.body()).isEqualTo(fanout(accepted.eventId()).body());
      assertThat(signatureMatches(endpoint.signingSecret(), request))
          .as("every attempt is signed with the endpoint's secret")
          .isTrue();
    }
  }

  // ==================== METRICS TESTS ====================

  /**
   * The scrape of the private management listener after one real delivery (remediation step R6.1,
   * acceptance criterion H.6): the worker pool's executor meters, the webhook HTTP client's pool
   * gauges and the delivery engine's attempt, duration and terminal meters. The exposition is
   * written to {@code build/reports/e2e-scrape/prometheus.txt} as review evidence.
   */
  @Test
  void givenDeliveredEvent_whenScrapingManagementPort_thenWorkerAndTransportPoolMetersExposed()
      throws IOException, InterruptedException {
    // Given: one event delivered through the real pipeline
    String path = "/metered";
    receiver.script(path).defaultResponse(ScriptedResponse.status(200));
    RegisteredEndpoint endpoint = registerReceiverEndpoint(path, "order.metered");
    AcceptedEvent accepted = ingest("order.metered");
    awaitStatus(accepted.eventId(), endpoint.id(), "DELIVERED");

    // When: the worker records its meters after the finish commits, so poll the scrape briefly
    Poll.until(
        DELIVERY_TIMEOUT,
        "a DELIVERED terminal sample in the management scrape",
        () -> SCRAPE_DELIVERED.matcher(scrape().body()).find());
    HttpResponse<String> scrape = scrape();

    // Then
    Files.createDirectories(SCRAPE_DIRECTORY);
    Files.writeString(SCRAPE_DIRECTORY.resolve("prometheus.txt"), scrape.body());
    assertThat(scrape.statusCode()).isEqualTo(200);
    assertThat(scrape.body())
        .containsPattern(sample("executor_active_threads", "name=\"delivery-worker\""))
        .containsPattern(sample("executor_pool_max_threads", "name=\"delivery-worker\""))
        .containsPattern(sample("executor_completed_tasks_total", "name=\"delivery-worker\""))
        .containsPattern(sample("executor_queued_tasks", "name=\"delivery-worker\""))
        .containsPattern(
            sample("httpcomponents_httpclient_pool_total_max", "httpclient=\"webhook\""))
        .containsPattern(
            sample("httpcomponents_httpclient_pool_total_connections", "state=\"available\""))
        .containsPattern(
            sample("httpcomponents_httpclient_pool_total_connections", "state=\"leased\""))
        .containsPattern(
            sample(
                "hookrelay_delivery_attempts_total",
                "error_code=\"none\"",
                "outcome=\"SUCCEEDED\"",
                "status_class=\"2xx\""))
        .containsPattern(
            sample("hookrelay_delivery_attempt_duration_seconds_bucket", "le=\"0.25\""))
        .containsPattern(sample("hookrelay_delivery_claim_to_start_seconds_bucket", "le=\"0.01\""))
        .containsPattern(SCRAPE_DELIVERED)
        .doesNotContain(endpoint.id().toString())
        .doesNotContain(accepted.eventId().toString())
        .doesNotContain(TlsReceiver.HOSTNAME);
  }

  // ==================== PIPELINE HELPERS ====================

  /**
   * Registers {@code path} through the production endpoint service and subscribes it to {@code
   * eventType}.
   */
  private RegisteredEndpoint registerReceiverEndpoint(String path, String eventType) {
    EndpointService.CreatedEndpointResult created =
        endpointService.createEndpoint(projectId, receiverUrl(path), "e2e");
    UUID endpointId = created.endpoint().id();
    assertThat(created.endpoint().url()).isEqualTo(receiverUrl(path));
    // Test-only workaround (ruling X-01): EndpointUrls.canonical drops the port, so the stored
    // URL targets 443, but the receiver listens on an ephemeral loopback port. The test-context
    // LoopbackReceiverAddressPolicy admits that port only while the receiver runs; production
    // stays 443-only. Fan-out copies endpoints.url into deliveries.destination_url.
    int updated =
        jdbc.update(
            "UPDATE endpoints SET url=? WHERE project_id=? AND id=?",
            receiverDeliveryUrl(path),
            projectId,
            endpointId);
    assertThat(updated).isEqualTo(1);
    subscriptionService.createOrUpdateSubscription(projectId, endpointId, eventType);
    return new RegisteredEndpoint(endpointId, created.signingSecret());
  }

  /** {@code POST /v1/events} over real HTTP; asserts {@code 202 Accepted}. */
  private AcceptedEvent ingest(String eventType) throws IOException, InterruptedException {
    String body = "{\"eventType\":\"%s\",\"data\":%s}".formatted(eventType, ORDER_DATA);
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(HTTP_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("X-Api-Key", apiKey)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    OpenApiContract.expect(response, 202);
    JsonNode json = mapper.readTree(response.body());
    assertThat(json.get("status").asString()).isEqualTo("ACCEPTED");
    return new AcceptedEvent(
        UUID.fromString(json.get("eventId").asString()),
        Instant.parse(json.get("createdAt").asString()));
  }

  /** {@code GET /actuator/prometheus} on the private management listener. */
  private HttpResponse<String> scrape() {
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus"))
            .timeout(HTTP_TIMEOUT)
            .GET()
            .build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while scraping", interrupted);
    }
  }

  /** A sample line of {@code metric} whose labels include every one of {@code labels}. */
  private static Pattern sample(String metric, String... labels) {
    StringBuilder pattern = new StringBuilder("(?m)^").append(Pattern.quote(metric)).append("\\{");
    for (String label : labels) {
      pattern.append("(?=[^}]*").append(Pattern.quote(label)).append(")");
    }
    return Pattern.compile(pattern.append("[^}]*\\} ").toString());
  }

  /** Polls until the delivery of the event to the endpoint has {@code status}; returns its id. */
  private UUID awaitStatus(UUID eventId, UUID endpointId, String status) {
    Poll.untilEquals(
        DELIVERY_TIMEOUT,
        POLL_INTERVAL,
        "delivery of event " + eventId + " to endpoint " + endpointId + " reaching " + status,
        status,
        () ->
            jdbc
                .queryForList(
                    "SELECT status FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
                    String.class,
                    projectId,
                    eventId,
                    endpointId)
                .stream()
                .findFirst()
                .orElse(null));
    return jdbc.queryForObject(
        "SELECT id FROM deliveries WHERE project_id=? AND event_id=? AND endpoint_id=?",
        UUID.class,
        projectId,
        eventId,
        endpointId);
  }

  private int deliveryCount(UUID eventId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM deliveries WHERE project_id=? AND event_id=?",
        Integer.class,
        projectId,
        eventId);
  }

  private Map<String, Object> delivery(UUID deliveryId) {
    return jdbc.queryForMap(
        """
        SELECT status, destination_url, attempt_count, last_error_code, next_attempt_at,
          terminal_at, lease_owner, lease_token, lease_expires_at
        FROM deliveries WHERE project_id=? AND id=?
        """,
        projectId,
        deliveryId);
  }

  private List<Map<String, Object>> attempts(UUID deliveryId) {
    return jdbc.queryForList(
        """
        SELECT attempt_number, outcome, http_status, duration_ms, error_code, completed_at
        FROM delivery_attempts WHERE project_id=? AND delivery_id=? ORDER BY attempt_number
        """,
        projectId,
        deliveryId);
  }

  /**
   * The delivery joined with each of its attempts (one row per attempt, in attempt order), read in
   * one statement and therefore from one snapshot.
   */
  private List<Map<String, Object>> deliveryWithAttempts(UUID deliveryId) {
    return jdbc.queryForList(
        """
        SELECT d.status, d.attempt_count, d.last_error_code, d.next_attempt_at, d.lease_owner,
          a.attempt_number, a.outcome, a.http_status, a.duration_ms, a.error_code, a.completed_at
        FROM deliveries d
        LEFT JOIN delivery_attempts a ON a.project_id = d.project_id AND a.delivery_id = d.id
        WHERE d.project_id=? AND d.id=?
        ORDER BY a.attempt_number
        """,
        projectId,
        deliveryId);
  }

  private List<Map<String, Object>> cycles(UUID deliveryId) {
    return jdbc.queryForList(
        """
        SELECT cycle_number, terminal_status, terminal_at
        FROM delivery_cycles WHERE project_id=? AND delivery_id=? ORDER BY cycle_number
        """,
        projectId,
        deliveryId);
  }

  private List<String> outboxStatuses(UUID eventId) {
    return jdbc.queryForList(
        """
        SELECT status FROM outbox_messages
        WHERE project_id=? AND aggregate_id=? AND message_type='EVENT_INGESTED'
        """,
        String.class,
        projectId,
        eventId);
  }

  private FanoutRow fanout(UUID eventId) {
    return jdbc.queryForObject(
        "SELECT recipient_count, body FROM event_fanouts WHERE project_id=? AND event_id=?",
        (rs, row) -> new FanoutRow(rs.getInt("recipient_count"), rs.getBytes("body")),
        projectId,
        eventId);
  }

  private static List<RecordedRequest> requestsTo(String path) {
    return receiver.requests().stream()
        .filter(request -> request.requestTarget().equals(path))
        .toList();
  }

  private static RecordedRequest singleRequestTo(String path) {
    List<RecordedRequest> requests = requestsTo(path);
    assertThat(requests).as("requests for %s among %s", path, receiver.requests()).hasSize(1);
    return requests.getFirst();
  }

  // ==================== ASSERTION HELPERS ====================

  private static void assertAttempt(
      Map<String, Object> attempt,
      int attemptNumber,
      String outcome,
      int httpStatus,
      String errorCode) {
    assertThat(attempt)
        .containsEntry("attempt_number", attemptNumber)
        .containsEntry("outcome", outcome)
        .containsEntry("http_status", httpStatus)
        .containsEntry("error_code", errorCode);
    assertThat((Long) attempt.get("duration_ms")).isNotNull().isGreaterThanOrEqualTo(0L);
    assertThat(attempt.get("completed_at")).isNotNull();
  }

  private static void assertTerminalCycleZero(Map<String, Object> cycle, String terminalStatus) {
    assertThat(cycle)
        .containsEntry("cycle_number", 0)
        .containsEntry("terminal_status", terminalStatus);
    assertThat(cycle.get("terminal_at")).isNotNull();
  }

  private static void assertFreshTimestamp(String header) {
    long signedAt = Long.parseLong(header);
    assertThat(Math.abs(Instant.now().getEpochSecond() - signedAt))
        .isLessThanOrEqualTo(TIMESTAMP_TOLERANCE_SECONDS);
  }

  /** The frozen body is the documented envelope {eventId, eventType, createdAt, data}. */
  private void assertEnvelope(byte[] body, AcceptedEvent accepted, String eventType) {
    JsonNode envelope = mapper.readTree(body);
    assertThat(envelope.propertyNames())
        .containsExactlyInAnyOrder("eventId", "eventType", "createdAt", "data");
    assertThat(envelope.get("eventId").asString()).isEqualTo(accepted.eventId().toString());
    assertThat(envelope.get("eventType").asString()).isEqualTo(eventType);
    assertThat(Instant.parse(envelope.get("createdAt").asString())).isEqualTo(accepted.createdAt());
    assertThat(envelope.get("data")).isEqualTo(mapper.readTree(ORDER_DATA));
  }

  private static String mediaType(String contentType) {
    int parameters = contentType.indexOf(';');
    String type = parameters < 0 ? contentType : contentType.substring(0, parameters);
    return type.strip().toLowerCase(Locale.ROOT);
  }

  private static Instant instant(Object timestamp) {
    return ((Timestamp) timestamp).toInstant();
  }

  // ==================== INDEPENDENT SIGNATURE VERIFICATION ====================

  /**
   * Receiver-side verification from {@code docs/receiving-webhooks.md} section 5, written with the
   * JDK only: {@code HMAC-SHA256(key, webhook-id + "." + webhook-timestamp + "." + rawBody)},
   * standard base64, compared in constant time with every {@code v1} item of the header.
   */
  private static boolean signatureMatches(String signingSecret, RecordedRequest request)
      throws GeneralSecurityException {
    String id = request.firstHeader("webhook-id").orElseThrow();
    String timestamp = request.firstHeader("webhook-timestamp").orElseThrow();
    String signatureHeader = request.firstHeader("webhook-signature").orElseThrow();
    Mac mac = Mac.getInstance(HMAC_ALGORITHM);
    mac.init(new SecretKeySpec(signingKey(signingSecret), HMAC_ALGORITHM));
    mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected =
        ("v1," + Base64.getEncoder().encodeToString(mac.doFinal(request.body())))
            .getBytes(StandardCharsets.US_ASCII);
    for (String item : signatureHeader.split(" ")) {
      if (MessageDigest.isEqual(expected, item.getBytes(StandardCharsets.US_ASCII))) {
        return true;
      }
    }
    return false;
  }

  /**
   * Section 4: strip {@code whsec_} and decode the rest with the standard base64 alphabet only, as
   * Standard Webhooks libraries do. The endpoints here are created through the service, so their
   * secrets are newly generated and must be in the standard, padded format; the legacy URL-safe
   * format is covered by {@code HmacSha256WebhookSignerTest}.
   */
  private static byte[] signingKey(String signingSecret) {
    assertThat(signingSecret.startsWith(SIGNING_SECRET_PREFIX))
        .as("signing secret carries the whsec_ prefix")
        .isTrue();
    String material = signingSecret.substring(SIGNING_SECRET_PREFIX.length());
    assertThat(material.matches(STANDARD_SECRET_MATERIAL))
        .as("signing secret material is standard base64 with padding")
        .isTrue();
    byte[] key = Base64.getDecoder().decode(material);
    assertThat(key.length).as("decoded signing key length").isEqualTo(SIGNING_KEY_BYTES);
    return key;
  }

  private record AcceptedEvent(UUID eventId, Instant createdAt) {}

  private record FanoutRow(int recipientCount, byte[] body) {}

  /** An endpoint and its one-time signing secret; {@link #toString()} never prints the secret. */
  private record RegisteredEndpoint(UUID id, String signingSecret) {
    @Override
    public String toString() {
      return "RegisteredEndpoint[id=" + id + ", signingSecret=redacted]";
    }
  }
}
