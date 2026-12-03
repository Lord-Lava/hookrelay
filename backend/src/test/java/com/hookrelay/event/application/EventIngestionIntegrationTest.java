package com.hookrelay.event.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.delivery.application.EventFanoutService;
import com.hookrelay.delivery.application.EventNotification;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.event.api.CreateEventRequest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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
  @Autowired private EventFanoutService fanoutService;
  @Autowired private FanoutStore fanoutStore;
  @Autowired private MeterRegistry meterRegistry;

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
    jdbcTemplate.update("DELETE FROM event_fanouts");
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

  private CreateEventRequest buildRequest(String eventType, Object data) {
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

  // ==================== FROZEN-BODY SIZE AT INGESTION (R5.5) ====================

  @Test
  void givenExpandingNumericLiterals_whenAccept_thenRejectedAtIngestionAndNothingPersisted() {
    // Given: 1,000 copies of 1e300, about 8 KB canonical; PostgreSQL renders each with 301 digits
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"values\":[" + copies("1e300") + "]}"));

    // When / Then
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, "idem-expanding"))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(
            "Event data would exceed the 270336-byte delivery body limit after canonical numeric"
                + " expansion.");
    assertNothingPersisted();
  }

  @Test
  void givenNumbersJustUnderBodyCap_whenAccept_thenAcceptedWithBodyWithinCap() {
    // Given: 269 copies of 1e999: at least 269,000 body bytes, and 269,000 digits plus the
    // envelope in fact, under the 270,336-byte cap
    CreateEventRequest request = numbers(269);

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, "idem-under-cap");

    // Then: the lower bound did not refuse an acceptable body
    byte[] body = fanOut(accepted.eventId());
    assertThat(body.length).isGreaterThan(269_000).isLessThanOrEqualTo(270_336);
  }

  @Test
  void givenBoundUnderCapButBodyOver_whenAccept_thenExactCheckAfterInsertRefusesAndRollsBack() {
    // Given: 270 copies of 1e999: the lower bound (270,000) is within the cap, the real body with
    // its envelope and separators is not
    CreateEventRequest request = numbers(270);

    // When / Then: the exact rendered-size check after the INSERT is still the authority
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, "idem-over-cap"))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(EventIngestionService.EXPANDED_BODY_DETAIL);
    assertNothingPersisted();
  }

  @Test
  void givenNumbersAloneBeyondBodyCap_whenAccept_thenRefusedAndNothingPersisted() {
    // Given: 30,000 copies of 1e999, about 210 KB of JSON (under the 256 KiB data limit) that
    // PostgreSQL would render as about 30 MB of digits
    CreateEventRequest request = numbers(30_000);

    // When / Then: the same 413, before PostgreSQL renders anything
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, null))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(EventIngestionService.EXPANDED_BODY_DETAIL);
    assertNothingPersisted();
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(
      strings = {
        "1e999",
        "-1e999",
        "1.5e3",
        "1.50",
        "-12.50",
        "0.0015",
        "1e-6",
        "1e-7",
        "1.0E-7",
        "1.23e-10",
        "-1e-9",
        "1e-1000",
        "1.5e-999",
        "0e5",
        "0.000",
        "-0.0",
        "123.456e-2"
      })
  void givenLiteral_whenStoredAndFannedOut_thenMinimumBodyBytesNeverAboveTheWrittenNumber(
      String literal) {
    // Given: PostgreSQL's own rendering, read back and written into the frozen body
    UUID event = eventIngestionService.accept(projectId, amount(literal), null).eventId();
    String body = new String(fanOut(event), StandardCharsets.UTF_8);
    String prefix = "\"data\":{\"amount\":";
    String written = body.substring(body.indexOf(prefix) + prefix.length(), body.length() - 2);

    // When
    long bound = EventIngestionService.minimumBodyBytes(new BigDecimal(literal));

    // Then: a lower bound, and exact for these literals
    assertThat(bound).isEqualTo(written.length());
  }

  @Test
  void
      givenPayloadNearIngestionCapWithoutNumericExpansion_whenAccept_thenAcceptedAndFanoutBodyWithinCap() {
    // Given: a 262,000-byte string value, close to the 262,144-byte data limit
    CreateEventRequest request =
        buildRequest("payment.succeeded", new PaddedPayload("p".repeat(262_000)));

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, "idem-near-cap");

    // Then: accepted, and the frozen body fan-out builds stays within its cap
    assertThat(accepted.replayed()).isFalse();
    byte[] body = fanOut(accepted.eventId());
    assertThat(body.length).isGreaterThan(262_000).isLessThanOrEqualTo(270_336);
    assertThat(body).isEqualTo(codecOutput(accepted.eventId()));
  }

  @Test
  void givenIdempotentReplay_whenAccept_thenReplayedWithoutBodyCheck() {
    // Given: an event stored before the body check existed, under key K, whose data PostgreSQL
    // expands beyond the body cap; its fingerprint is the one this request produces
    String data = "{\"values\":[" + copies("1e300") + "]}";
    CreateEventRequest request =
        new CreateEventRequest("payment.succeeded", objectMapper.readTree(data));
    String canonical = objectMapper.writeValueAsString(objectMapper.readTree(data));
    UUID stored = UUID.randomUUID();
    jdbcTemplate.update(
        """
        INSERT INTO events (id, project_id, event_type, payload, idempotency_key,
          request_fingerprint, created_at)
        VALUES (?, ?, 'payment.succeeded', ?::jsonb, 'idem-legacy-expanding', ?, now())
        """,
        stored,
        projectId,
        canonical,
        ApiKeyAuthService.sha256("payment.succeeded\n" + canonical));

    // When
    EventIngestionService.AcceptedEvent replayed =
        eventIngestionService.accept(projectId, request, "idem-legacy-expanding");

    // Then: the replay returns the original event; only a newly inserted row is checked
    assertThat(replayed.replayed()).isTrue();
    assertThat(replayed.eventId()).isEqualTo(stored);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_messages WHERE project_id = ?",
                Integer.class,
                projectId))
        .isZero();
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"1e1000", "-1e1000", "1e-1001", "1e131072", "1e-16384", "1e999999999"})
  void givenNumberBeyondDeliverableDigits_whenAccept_thenInvalidRequestAndNothingPersisted(
      String literal) {
    // Given: a short literal whose plain notation, as PostgreSQL renders it, exceeds 1,000 digits
    // (the mapper's maximum number length) or numeric's range
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"amount\":" + literal + "}"));

    // When / Then: a client error, never a database failure
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, null))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage("Event data contains a number with more than 1000 digits in plain notation.");
    assertNothingPersisted();
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(strings = {"1e999", "-1e999", "1e-1000", "1.5e-999"})
  void givenNumberAtDeliverableDigitLimit_whenAccept_thenAcceptedAndFannedOut(String literal) {
    // Given: a literal whose plain notation has exactly 1,000 digits
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"amount\":" + literal + "}"));

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, null);

    // Then: fan-out reads PostgreSQL's 1,000-digit rendering back and freezes the same value
    byte[] body = fanOut(accepted.eventId());
    assertThat(objectMapper.readTree(body).path("data").path("amount").decimalValue())
        .isEqualByComparingTo(new BigDecimal(literal));
  }

  // ==================== RENDERED NUMBER CAP (1 MiB) ====================

  @Test
  void givenTinyNumbersRenderedBeyondOneMebibyte_whenAccept_thenRefusedAndNothingPersisted() {
    // Given: 1,048 copies of 1e-999, a 6-byte body each but 1,001 characters each as PostgreSQL
    // renders them: 1,049,048 characters
    CreateEventRequest request = numbers(1048, "1e-999");

    // When / Then
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, request, null))
        .isInstanceOf(PayloadTooLargeException.class)
        .hasMessage(EventIngestionService.RENDERED_NUMBERS_DETAIL);
    assertNothingPersisted();
  }

  @Test
  void givenTinyNumbersRenderedJustUnderOneMebibyte_whenAccept_thenAcceptedAndFannedOut() {
    // Given: 1,047 copies render to 1,048,047 characters, within 1 MiB; the body is about 7 KB
    CreateEventRequest request = numbers(1047, "1e-999");

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, null);

    // Then: stored, and its frozen body is the short exponent form
    byte[] body = fanOut(accepted.eventId());
    assertThat(body.length).isLessThan(10_000);
    assertThat(new String(body, StandardCharsets.UTF_8)).contains("1E-999,1E-999");
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @ValueSource(
      strings = {
        "1e-999",
        "1e-7",
        "1e999",
        "1.5e300",
        "-1e999",
        "-1e-9",
        "-12.50",
        "0",
        "0e5",
        "0.000",
        "-0.0",
        "0.0015",
        "123.456e-2",
        "1.50",
        "7",
        "-42",
        "123456789012345678901234567890"
      })
  void givenLiteral_whenStored_thenRenderedBytesEqualsPostgresJsonbRendering(String literal) {
    // Given: PostgreSQL's own jsonb text rendering of the stored number
    UUID event = eventIngestionService.accept(projectId, amount(literal), null).eventId();
    String stored = storedPayload(event);
    String rendered = stored.substring("{\"amount\": ".length(), stored.length() - 1);

    // When
    long length =
        EventIngestionService.renderedBytes(objectMapper.readTree(literal).decimalValue());

    // Then
    assertThat(length).isEqualTo(rendered.length());
  }

  // ==================== ARBITRARY-PRECISION NUMBERS (R5.5) ====================

  @Test
  void givenFloatLiteralBeyondDoublePrecision_whenAccept_thenStoredPayloadPreservesDigits() {
    // Given: a literal with 25 significant digits; a double keeps about 17
    String literal = "1234567890.123456789012345";
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"rate\":" + literal + "}"));

    // When
    EventIngestionService.AcceptedEvent accepted =
        eventIngestionService.accept(projectId, request, "idem-precision");

    // Then: PostgreSQL stores every digit, and the frozen body that is signed and delivered too
    assertThat(storedPayload(accepted.eventId())).isEqualTo("{\"rate\": " + literal + "}");
    assertThat(new String(fanOut(accepted.eventId()), StandardCharsets.UTF_8))
        .contains("\"data\":{\"rate\":" + literal + "}");
  }

  @ParameterizedTest(name = "{displayName} [{0}]")
  @CsvSource(
      delimiter = '|',
      value = {
        "1.10      | 1.10      | 1.10",
        "1e2       | 100       | 100",
        "0.1       | 0.1       | 0.1",
        "1E+3      | 1000      | 1000",
        "0.0000001 | 0.0000001 | 1E-7",
        "1.0E-7    | 0.00000010 | 1.0E-7",
        "100       | 100       | 100",
        "-0.0      | 0.0       | 0.0",
        "-12.50    | -12.50    | -12.50"
      })
  void givenFloatLiteralSpellings_whenStoredAndFannedOut_thenKnownStoredAndDeliveredForms(
      String literal, String storedForm, String deliveredForm) {
    // Given
    CreateEventRequest request =
        new CreateEventRequest(
            "payment.succeeded", objectMapper.readTree("{\"amount\":" + literal + "}"));

    // When
    UUID event = eventIngestionService.accept(projectId, request, null).eventId();

    // Then: PostgreSQL renders numeric in plain notation; the delivered body re-reads that text
    assertThat(storedPayload(event)).isEqualTo("{\"amount\": " + storedForm + "}");
    assertThat(new String(fanOut(event), StandardCharsets.UTF_8))
        .endsWith("\"data\":{\"amount\":" + deliveredForm + "}}");
  }

  @ParameterizedTest(name = "{displayName} [{0} then {1}]")
  @CsvSource({"1.10, 1.1", "2.50, 2.5", "1e2, 100", "100.0, 100", "1.0E-7, 1E-7"})
  void givenSameValueDifferentFloatSpelling_whenAcceptWithSameIdempotencyKey_thenConflict(
      String first, String second) {
    // Given: an event accepted with one spelling of a value
    String key = "idem-spelling-" + UUID.randomUUID();
    eventIngestionService.accept(projectId, amount(first), key);

    // When / Then: the fingerprint covers the canonical arbitrary-precision form, so another
    // spelling of the same value is different content
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, amount(second), key))
        .isInstanceOf(IdempotencyConflictException.class);
  }

  @ParameterizedTest(name = "{displayName} [{0} then {1}]")
  @CsvSource({"1e2, 1E+2", "0.0000001, 1e-7", "1.5, 1.5", "42, 42"})
  void givenSpellingsWithOneCanonicalForm_whenAcceptWithSameIdempotencyKey_thenReplayed(
      String first, String second) {
    // Given
    String key = "idem-canonical-" + UUID.randomUUID();
    UUID original = eventIngestionService.accept(projectId, amount(first), key).eventId();

    // When
    EventIngestionService.AcceptedEvent repeat =
        eventIngestionService.accept(projectId, amount(second), key);

    // Then: BigDecimal.toString() of both literals is the same, so is the fingerprint
    assertThat(repeat.replayed()).isTrue();
    assertThat(repeat.eventId()).isEqualTo(original);
  }

  // ==================== INGESTION COUNTER (R6.1, PR #32 bounds) ====================

  @Test
  void givenNewRepeatAndConflictingRequests_whenAccept_thenEachAnswerCountedOnceUnderItsOutcome() {
    // Given
    IngestedCounts before = ingestedCounts();
    CreateEventRequest original =
        buildRequest("payment.succeeded", new PaymentPayload("pay_count", 100));
    CreateEventRequest changed =
        buildRequest("payment.succeeded", new PaymentPayload("pay_count", 200));

    // When: one new event, one idempotent repeat, one repeat with other data
    eventIngestionService.accept(projectId, original, "idem-count");
    eventIngestionService.accept(projectId, original, "idem-count");
    assertThatThrownBy(() -> eventIngestionService.accept(projectId, changed, "idem-count"))
        .isInstanceOf(IdempotencyConflictException.class);

    // Then: one of each, counted once its transaction completed
    assertThat(ingestedCounts().minus(before)).isEqualTo(new IngestedCounts(1, 1, 1));
  }

  /**
   * The 413s of the frozen-body bounds are validation answers, like the configured data limit: the
   * pre-insert bounds (the body lower bound and the 1 MiB rendered cap, PR #32) and the exact check
   * after the INSERT alike count no outcome of {@code hookrelay.events.ingested}.
   */
  @ParameterizedTest(name = "{displayName} [{0} x {1}]")
  @CsvSource({"30000, 1e999", "1048, 1e-999", "270, 1e999"})
  void givenDataBeyondAFrozenBodyBound_whenAccept_thenPayloadTooLargeAndNoOutcomeCounted(
      int copies, String literal) {
    // Given
    IngestedCounts before = ingestedCounts();
    CreateEventRequest request = numbers(copies, literal);

    // When / Then
    assertThatThrownBy(
            () -> eventIngestionService.accept(projectId, request, "idem-bound-" + copies))
        .isInstanceOf(PayloadTooLargeException.class);
    assertThat(ingestedCounts().minus(before)).isEqualTo(new IngestedCounts(0, 0, 0));
    assertNothingPersisted();
  }

  @Test
  void givenStoredEventBeyondPreInsertBound_whenRepeatedWithItsKey_thenCountedOnceAsDuplicate() {
    // Given: an event stored before the bounds existed, whose data is beyond the body bound
    String data = "{\"values\":[" + copies("1e300") + "]}";
    UUID stored = storeEvent("idem-count-legacy", data);
    IngestedCounts before = ingestedCounts();

    // When: the idempotent repeat is answered on the pre-insert path
    EventIngestionService.AcceptedEvent replayed =
        eventIngestionService.accept(
            projectId,
            new CreateEventRequest("payment.succeeded", objectMapper.readTree(data)),
            "idem-count-legacy");

    // Then
    assertThat(replayed.replayed()).isTrue();
    assertThat(replayed.eventId()).isEqualTo(stored);
    assertThat(ingestedCounts().minus(before)).isEqualTo(new IngestedCounts(0, 1, 0));
  }

  @Test
  void givenStoredEvent_whenRequestBeyondPreInsertBoundReusesItsKey_thenCountedOnceAsConflict() {
    // Given: an ordinary event under the key
    eventIngestionService.accept(
        projectId,
        buildRequest("payment.succeeded", new PaymentPayload("pay_key", 1)),
        "idem-count-reused");
    IngestedCounts before = ingestedCounts();

    // When / Then: the oversized request with the same key is a 409 on the pre-insert path
    assertThatThrownBy(
            () -> eventIngestionService.accept(projectId, numbers(30_000), "idem-count-reused"))
        .isInstanceOf(IdempotencyConflictException.class);
    assertThat(ingestedCounts().minus(before)).isEqualTo(new IngestedCounts(0, 0, 1));
  }

  /** Inserts an event directly, with the fingerprint a request with {@code data} produces. */
  private UUID storeEvent(String idempotencyKey, String data) {
    String canonical = objectMapper.writeValueAsString(objectMapper.readTree(data));
    UUID stored = UUID.randomUUID();
    jdbcTemplate.update(
        """
        INSERT INTO events (id, project_id, event_type, payload, idempotency_key,
          request_fingerprint, created_at)
        VALUES (?, ?, 'payment.succeeded', ?::jsonb, ?, ?, now())
        """,
        stored,
        projectId,
        canonical,
        idempotencyKey,
        ApiKeyAuthService.sha256("payment.succeeded\n" + canonical));
    return stored;
  }

  private IngestedCounts ingestedCounts() {
    return new IngestedCounts(ingested("created"), ingested("duplicate"), ingested("conflict"));
  }

  private double ingested(String outcome) {
    return meterRegistry.get("hookrelay.events.ingested").tag("outcome", outcome).counter().count();
  }

  /** The three outcomes of {@code hookrelay.events.ingested}. */
  private record IngestedCounts(double created, double duplicate, double conflict) {
    IngestedCounts minus(IngestedCounts earlier) {
      return new IngestedCounts(
          created - earlier.created, duplicate - earlier.duplicate, conflict - earlier.conflict);
    }
  }

  /** {@code {"n":[1e999,...]}} with {@code copies} numbers. */
  private CreateEventRequest numbers(int copies) {
    return numbers(copies, "1e999");
  }

  /** {@code {"n":[literal,...]}} with {@code copies} numbers. */
  private CreateEventRequest numbers(int copies, String literal) {
    return new CreateEventRequest(
        "payment.succeeded",
        objectMapper.readTree(
            "{\"n\":[" + String.join(",", Collections.nCopies(copies, literal)) + "]}"));
  }

  private CreateEventRequest amount(String literal) {
    return new CreateEventRequest(
        "payment.succeeded", objectMapper.readTree("{\"amount\":" + literal + "}"));
  }

  private static String copies(String literal) {
    return String.join(",", Collections.nCopies(1000, literal));
  }

  private String storedPayload(UUID event) {
    return jdbcTemplate.queryForObject(
        "SELECT payload::text FROM events WHERE project_id = ? AND id = ?",
        String.class,
        projectId,
        event);
  }

  /** Fans the event out through the real service (no endpoint subscribes) and returns its body. */
  private byte[] fanOut(UUID event) {
    UUID outboxId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM outbox_messages WHERE project_id = ? AND aggregate_id = ?",
            UUID.class,
            projectId,
            event);
    fanoutService.process(
        new EventNotification(
            EventNotification.VERSION_THIN, outboxId, projectId, event, null, null));
    byte[] body = fanoutStore.find(projectId, event).orElseThrow().body();
    assertThat(body).as("frozen body equals the codec output").isEqualTo(codecOutput(event));
    return body;
  }

  /** {@link FanoutBodyCodec#encode} over the stored row, as ingestion predicts it. */
  private byte[] codecOutput(UUID event) {
    return jdbcTemplate.queryForObject(
        "SELECT event_type, created_at, payload::text AS payload FROM events"
            + " WHERE project_id = ? AND id = ?",
        (rs, row) ->
            FanoutBodyCodec.encode(
                objectMapper,
                event,
                rs.getString("event_type"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("payload")),
        projectId,
        event);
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
