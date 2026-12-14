package com.hookrelay.retention;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.retention.RetentionFixtures.Outbox;
import com.hookrelay.retention.RetentionFixtures.SeededEvent;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The published ingestion idempotency window over HTTP (remediation step R5.2): an {@code
 * Idempotency-Key} is honoured while its event is retained (30 days by default); once the retention
 * job deleted the event, the same key and body are accepted as a new event. Runs the real admission
 * filters, controller and the {@link RetentionJob} bean of a context with {@code
 * hookrelay.retention.enabled=true}, against PostgreSQL; the job is invoked directly (its first
 * scheduled run is an hour away).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RetentionHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String BODY =
      "{\"eventType\":\"retention.window\",\"data\":{\"order\":\"ord_123\"}}";

  @DynamicPropertySource
  static void retention(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.retention.enabled", () -> "true");
    registry.add("hookrelay.retention.initial-delay", () -> "1h");
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private RetentionJob job;
  @Autowired private PlatformTransactionManager transactionManager;

  private HttpClient client;

  @BeforeEach
  void openClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  }

  @AfterEach
  void cleanUp() {
    client.close();
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== IDEMPOTENCY WINDOW TESTS ====================

  @Test
  void givenPurgedEvent_whenSameIdempotencyKeyReused_thenAcceptedAsNewEvent() throws Exception {
    // Given: an event accepted with a key, and the key honoured on a repeat
    Tenant tenant = seedTenant();
    String key = "order-ord_123-created";
    HttpResponse<String> first = postEvent(tenant, key);
    HttpResponse<String> repeat = postEvent(tenant, key);
    UUID original = eventId(first);
    OpenApiContract.expect(first, 202);
    assertThat(first.headers().firstValue("Idempotent-Replayed")).hasValue("false");
    OpenApiContract.expect(repeat, 202);
    assertThat(repeat.headers().firstValue("Idempotent-Replayed")).hasValue("true");
    assertThat(eventId(repeat)).isEqualTo(original);

    // Given: the event is 31 days old, published and fanned out, so retention may delete it
    ageAndFanOut(tenant.project(), original);

    // When
    RetentionRun run = job.runOnce();
    HttpResponse<String> reused = postEvent(tenant, key);

    // Then: the purge freed the key; the same request is a new event with a new outbox row
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isEqualTo(1);
    OpenApiContract.expect(reused, 202);
    assertThat(reused.headers().firstValue("Idempotent-Replayed")).hasValue("false");
    UUID renewed = eventId(reused);
    assertThat(renewed).isNotEqualTo(original);
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM events WHERE project_id = ? AND idempotency_key = ?",
                UUID.class,
                tenant.project(),
                key))
        .containsExactly(renewed);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ? AND aggregate_id = ?",
                Integer.class,
                tenant.project(),
                renewed))
        .isEqualTo(1);
  }

  // ==================== HISTORY LIFETIME TESTS ====================

  @Test
  void givenPurgedEventWithDeliveryHistory_whenHistoryRead_thenEveryReadAnswers404()
      throws Exception {
    // Given: a 31-day-old event, published and fanned out, with a delivered delivery (cycle 0 and
    // one attempt), whose event, deliveries, delivery, attempts and cycles can be read
    Tenant tenant = seedTenant();
    RetentionFixtures fixtures =
        new RetentionFixtures(jdbc, new TransactionTemplate(transactionManager));
    UUID endpoint = fixtures.endpoint(tenant.project(), "history-ciphertext", null);
    SeededEvent seeded =
        fixtures.event(
            tenant.project(),
            endpoint,
            Duration.ofDays(31),
            Outbox.PUBLISHED,
            true,
            List.of("DELIVERED"));
    UUID delivery = seeded.deliveries().getFirst();
    List<String> history =
        List.of(
            "/v1/events/" + seeded.event(),
            "/v1/events/" + seeded.event() + "/deliveries",
            "/v1/deliveries/" + delivery,
            "/v1/deliveries/" + delivery + "/attempts",
            "/v1/deliveries/" + delivery + "/cycles");
    for (String path : history) {
      assertThat(get(tenant, path).statusCode()).as(path).isEqualTo(200);
    }

    // When
    RetentionRun run = job.runOnce();

    // Then: the purge deleted the event, and every read of its history answers 404
    assertThat(run.deletedFrom(RetentionTable.EVENTS)).isEqualTo(1);
    for (String path : history) {
      HttpResponse<String> response = get(tenant, path);
      assertThat(response.statusCode()).as(path).isEqualTo(404);
      OpenApiContract.expect(response, 404);
    }
  }

  // ==================== HELPERS ====================

  private record Tenant(UUID project, String rawKey) {}

  private Tenant seedTenant() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_retentionhttpsecretvalue1";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'retention-http')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "retention-http-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'retention',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return new Tenant(project, rawKey);
  }

  /**
   * Moves the event 31 days into the past, marks its outbox row published (the publisher is off in
   * this context) and records an empty fan-out, the state fan-out leaves behind.
   */
  private void ageAndFanOut(UUID project, UUID event) {
    jdbc.update(
        "UPDATE events SET created_at = now() - interval '31 days' WHERE project_id = ? AND id = ?",
        project,
        event);
    jdbc.update(
        """
        UPDATE outbox_messages SET status = 'PUBLISHED',
          published_at = now() - interval '31 days' + interval '1 second'
        WHERE project_id = ? AND aggregate_id = ?
        """,
        project,
        event);
    jdbc.update(
        """
        INSERT INTO event_fanouts(project_id,event_id,snapshot_at,recipient_count,body_version,body)
        VALUES (?, ?, now() - interval '31 days', 0, 'v1', ?)
        """,
        project,
        event,
        "{}".getBytes());
  }

  private HttpResponse<String> postEvent(Tenant tenant, String idempotencyKey) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/events"))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", tenant.rawKey())
            .header("Idempotency-Key", idempotencyKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(BODY))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> get(Tenant tenant, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(20))
            .header("X-Api-Key", tenant.rawKey())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private UUID eventId(HttpResponse<String> response) {
    JsonNode body = mapper.readTree(response.body());
    return UUID.fromString(body.get("eventId").asString());
  }
}
