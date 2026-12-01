package com.hookrelay.event.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class EventIngestionIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String TEST_API_KEY = "hr_live_testkey_integration_test_secret_value";
  private static final String TEST_API_KEY_HASH = ApiKeyAuthService.sha256(TEST_API_KEY);
  private static final String NUL_DETAIL = "Request data must not contain NUL bytes";

  @DynamicPropertySource
  static void configureProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.rabbitmq.publisher-confirm-type", () -> "correlated");
    registry.add("spring.rabbitmq.publisher-returns", () -> "true");
    registry.add("spring.rabbitmq.template.mandatory", () -> "true");
  }

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private RabbitTemplate rabbitTemplate;
  @Autowired private DataSource dataSource;
  @Autowired private EventIngestionService eventIngestionService;
  @Autowired private ObjectMapper objectMapper;

  private UUID projectId;
  private UUID organizationId;

  @BeforeEach
  void seedDatabase() {
    organizationId = UUID.fromString("aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa");
    projectId = UUID.fromString("bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb");
    UUID apiKeyId = UUID.fromString("cccccccc-3333-4333-8333-cccccccccccc");

    jdbcTemplate.update(
        "INSERT INTO organizations (id, name, created_at) VALUES (?, ?, ?)",
        organizationId,
        "Integration Test Org",
        Timestamp.from(Instant.now()));

    jdbcTemplate.update(
        "INSERT INTO projects (id, organization_id, name, environment, created_at) VALUES (?, ?, ?, ?, ?)",
        projectId,
        organizationId,
        "Integration Test Project",
        "development",
        Timestamp.from(Instant.now()));

    jdbcTemplate.update(
        "INSERT INTO api_keys (id, project_id, name, key_prefix, key_hash, created_at) VALUES (?, ?, ?, ?, ?, ?)",
        apiKeyId,
        projectId,
        "Integration test key",
        "testkey",
        TEST_API_KEY_HASH,
        Timestamp.from(Instant.now()));
  }

  @AfterEach
  void cleanupDatabase() {
    jdbcTemplate.update("DELETE FROM delivery_attempts");
    jdbcTemplate.update("DELETE FROM deliveries");
    jdbcTemplate.update("DELETE FROM outbox_messages");
    jdbcTemplate.update("DELETE FROM events");
    jdbcTemplate.update("DELETE FROM endpoint_subscriptions");
    jdbcTemplate.update("DELETE FROM endpoint_audit_events");
    jdbcTemplate.update("DELETE FROM endpoints");
    jdbcTemplate.update("DELETE FROM api_keys");
    jdbcTemplate.update("DELETE FROM projects");
    jdbcTemplate.update("DELETE FROM organizations");

    rabbitTemplate.execute(channel -> {
      channel.queuePurge("hookrelay.events.ingested.v1");
      return null;
    });
  }

  private CreateEventRequest buildRequest(String eventType, Object data) throws Exception {
    String dataJson = objectMapper.writeValueAsString(data);
    JsonNode dataNode = objectMapper.readTree(dataJson);
    return new CreateEventRequest(eventType, dataNode);
  }

  @Nested
  class SuccessfulIngestion {

    @Test
    void acceptsEventAndPersistsEventAndOutbox() throws Exception {
      CreateEventRequest request =
          buildRequest("payment.succeeded", new PaymentPayload("pay_123", 4999));

      EventIngestionService.AcceptedEvent accepted =
          eventIngestionService.accept(projectId, request, "idem-001");

      assertThat(accepted.eventId()).isNotNull();
      assertThat(accepted.createdAt()).isNotNull();
      assertThat(accepted.replayed()).isFalse();

      // Verify event persisted
      Integer count =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM events WHERE project_id = ? AND event_type = ?",
              Integer.class,
              projectId,
              "payment.succeeded");
      assertThat(count).isEqualTo(1);

      // Verify outbox message created
      Integer outboxCount =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM outbox_messages WHERE message_type = 'EVENT_INGESTED'",
              Integer.class);
      assertThat(outboxCount).isGreaterThan(0);
    }

    @Test
    void givenIngestedEvent_whenOutboxRowWritten_thenPayloadIsThinVersionTwoEnvelope()
        throws Exception {
      // Given: an accepted event whose data carries a recognizable 64 KiB marker
      String marker = "outbox-data-marker-" + UUID.randomUUID();
      EventIngestionService.AcceptedEvent accepted =
          eventIngestionService.accept(
              projectId,
              buildRequest("payment.succeeded", new PaddedPayload(marker + "x".repeat(65_536))),
              null);

      // When
      var row =
          jdbcTemplate.queryForMap(
              "SELECT id, payload::text AS payload FROM outbox_messages"
                  + " WHERE project_id = ? AND aggregate_id = ?",
              projectId,
              accepted.eventId());

      // Then: exactly the version 2 identity fields (ADR-021, Release B), outboxId = the row's id
      String payload = (String) row.get("payload");
      JsonNode envelope = objectMapper.readTree(payload);
      assertThat(envelope.propertyNames())
          .containsExactlyInAnyOrder("schemaVersion", "eventId", "projectId", "outboxId");
      assertThat(envelope.path("schemaVersion").isIntegralNumber()).isTrue();
      assertThat(envelope.path("schemaVersion").intValue()).isEqualTo(2);
      assertThat(envelope.path("eventId").asString()).isEqualTo(accepted.eventId().toString());
      assertThat(envelope.path("projectId").asString()).isEqualTo(projectId.toString());
      assertThat(envelope.path("outboxId").asString()).isEqualTo(row.get("id").toString());
      // Then: the event data is stored once, in events.payload, not copied into the outbox row
      assertThat(payload).doesNotContain(marker).hasSizeLessThan(256);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT payload::text FROM events WHERE project_id = ? AND id = ?",
                  String.class,
                  projectId,
                  accepted.eventId()))
          .contains(marker);
    }

    @Test
    void rejectsRevokedApiKey() {
      ApiKeyAuthService auth = new ApiKeyAuthService(jdbcTemplate, new SimpleMeterRegistry(), 60);
      assertThat(auth.authenticate(TEST_API_KEY)).isPresent();
      jdbcTemplate.update("UPDATE api_keys SET revoked_at = now() WHERE project_id = ?", projectId);
      assertThat(auth.authenticate(TEST_API_KEY)).isEmpty();
    }
  }

  @Nested
  class Idempotency {

    @Test
    void replaysSameEventWithSameKey() throws Exception {
      CreateEventRequest request =
          buildRequest("payment.succeeded", new PaymentPayload("pay_123", 4999));

      EventIngestionService.AcceptedEvent first =
          eventIngestionService.accept(projectId, request, "idem-003");
      assertThat(first.replayed()).isFalse();

      EventIngestionService.AcceptedEvent second =
          eventIngestionService.accept(projectId, request, "idem-003");
      assertThat(second.replayed()).isTrue();
      assertThat(second.eventId()).isEqualTo(first.eventId());

      // Only one event row
      Integer count =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM events WHERE project_id = ? AND idempotency_key = ?",
              Integer.class,
              projectId,
              "idem-003");
      assertThat(count).isEqualTo(1);
    }

    @Test
    void conflictsSameKeyDifferentPayload() throws Exception {
      CreateEventRequest firstRequest =
          buildRequest("payment.succeeded", new PaymentPayload("pay_123", 4999));
      eventIngestionService.accept(projectId, firstRequest, "idem-004");

      CreateEventRequest secondRequest =
          buildRequest("payment.succeeded", new PaymentPayload("pay_999", 9999));
      try {
        eventIngestionService.accept(projectId, secondRequest, "idem-004");
        throw new AssertionError("Expected IdempotencyConflictException");
      } catch (IdempotencyConflictException expected) {
        // expected
      }
    }

    @Test
    void conflictsSameKeyDifferentEventType() throws Exception {
      CreateEventRequest firstRequest =
          buildRequest("payment.succeeded", new PaymentPayload("pay_123", 4999));
      eventIngestionService.accept(projectId, firstRequest, "idem-005");

      CreateEventRequest secondRequest =
          buildRequest("refund.processed", new PaymentPayload("pay_123", 4999));
      try {
        eventIngestionService.accept(projectId, secondRequest, "idem-005");
        throw new AssertionError("Expected IdempotencyConflictException");
      } catch (IdempotencyConflictException expected) {
        // expected
      }
    }

    @Test
    void acceptsSameKeyDifferentProject() throws Exception {
      UUID otherProjectId = UUID.fromString("dddddddd-4444-4444-8444-dddddddddddd");
      jdbcTemplate.update(
          "INSERT INTO projects (id, organization_id, name, environment, created_at) VALUES (?, ?, ?, ?, ?)",
          otherProjectId,
          organizationId,
          "Other Project",
          "development",
          Timestamp.from(Instant.now()));

      CreateEventRequest request =
          buildRequest("payment.succeeded", new PaymentPayload("pay_123", 4999));

      eventIngestionService.accept(projectId, request, "idem-006");
      eventIngestionService.accept(otherProjectId, request, "idem-006");

      // Each project has its own event with the same idempotency key
      Integer projectACount =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM events WHERE project_id = ? AND idempotency_key = ?",
              Integer.class,
              projectId,
              "idem-006");
      assertThat(projectACount).isEqualTo(1);

      Integer projectBCount =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM events WHERE project_id = ? AND idempotency_key = ?",
              Integer.class,
              otherProjectId,
              "idem-006");
      assertThat(projectBCount).isEqualTo(1);
    }
  }

  @Test
  void concurrentIdenticalRequestsCreateOneEventAndOutbox() throws Exception {
    var request = buildRequest("payment.succeeded", new PaymentPayload("race", 1));
    var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(8)) {
      var futures = new ArrayList<Future<EventIngestionService.AcceptedEvent>>();
      for (int i = 0; i < 8; i++) {
        futures.add(
            executor.submit(() -> {
              start.await();
              return eventIngestionService.accept(projectId, request, "race");
            }));
      }
      start.countDown();
      var results = new ArrayList<EventIngestionService.AcceptedEvent>();
      for (var future : futures) results.add(future.get(15, TimeUnit.SECONDS));
      assertThat(results.stream().map(EventIngestionService.AcceptedEvent::eventId).distinct())
          .hasSize(1);
      assertThat(results.stream().filter(r -> !r.replayed())).hasSize(1);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT COUNT(*) FROM outbox_messages WHERE project_id = ?",
                  Integer.class,
                  projectId))
          .isEqualTo(1);
    }
  }

  @Test
  void rejectsNulBytesInPayload() throws Exception {
    var request = buildRequest("payment.succeeded", new PaymentPayload("\u0000", 1));
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, "idem-nul"))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage(NUL_DETAIL);
  }

  // ==================== CLIENT ERROR CONTRACT ====================

  @Test
  void givenNulByteInObjectKey_whenAccept_thenInvalidRequestExceptionNot500() throws Exception {
    // Given
    CreateEventRequest request =
        new CreateEventRequest("payment.succeeded", objectMapper.readTree("{\"a\\u0000b\": 1}"));

    // When / Then
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, "idem-nul-key"))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage(NUL_DETAIL);
    assertNothingPersisted();
  }

  @Test
  void givenNulByteInNestedKey_whenAccept_thenInvalidRequestException() throws Exception {
    // Given: the NUL key sits in an object inside an array inside an object
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded",
            objectMapper.readTree("{\"outer\": {\"items\": [1, {\"in\\u0000ner\": true}]}}"));

    // When / Then
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage(NUL_DETAIL);
    assertNothingPersisted();
  }

  @Test
  void givenOversizedData_whenAccept_thenPayloadTooLargeException() throws Exception {
    // Given: data whose canonical serialization is one byte over the default 262144-byte limit
    String padding = "a".repeat(262144 - "{\"pad\":\"\"}".length() + 1);
    CreateEventRequest request = buildRequest("payment.succeeded", new PaddedPayload(padding));

    // When / Then
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, "idem-large"))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage("Serialized event data exceeds the configured maximum of 262144 bytes.");
    assertNothingPersisted();
  }

  @Test
  void givenDataExactlyAtLimit_whenAccept_thenAccepted() throws Exception {
    // Given: data whose canonical serialization is exactly the default 262144-byte limit
    String padding = "a".repeat(262144 - "{\"pad\":\"\"}".length());
    CreateEventRequest request = buildRequest("payment.succeeded", new PaddedPayload(padding));

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, "idem-at-limit");

    // Then
    assertThat(accepted.replayed()).isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, projectId))
        .isEqualTo(1);
  }

  private void assertNothingPersisted() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM events WHERE project_id = ?", Integer.class, projectId))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ?",
                Integer.class,
                projectId))
        .isZero();
  }

  private record PaddedPayload(String pad) {}

  private record PaymentPayload(String paymentId, int amount) {}
}
