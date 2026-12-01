package com.hookrelay.event.application;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.event.api.CreateEventRequest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class EventIngestionService {
  private static final String INSERT_EVENT_SQL =
      """
      INSERT INTO events (id, project_id, event_type, payload, idempotency_key, request_fingerprint, created_at)
      VALUES (?, ?, ?, ?::jsonb, ?, ?, now())
      ON CONFLICT (project_id, idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
      RETURNING id, created_at, payload::text AS stored_payload
      """;

  /** Detail of the 413 for data whose frozen fan-out body would exceed its cap. */
  static final String EXPANDED_BODY_DETAIL =
      "Event data would exceed the "
          + FanoutBodyCodec.MAX_BODY_BYTES
          + "-byte delivery body limit after canonical numeric expansion.";

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;
  private final int maxPayloadBytes;
  private final int maxNumberDigits;
  private final String numberDetail;

  public EventIngestionService(
      JdbcTemplate jdbcTemplate,
      ObjectMapper objectMapper,
      @Value("${hookrelay.events.max-payload-bytes:262144}") int maxPayloadBytes) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
    this.maxPayloadBytes = maxPayloadBytes;
    // The limit the mapper applies when fan-out reads PostgreSQL's plain rendering back
    maxNumberDigits =
        objectMapper.tokenStreamFactory().streamReadConstraints().getMaxNumberLength();
    numberDetail =
        "Event data contains a number with more than "
            + maxNumberDigits
            + " digits in plain notation.";
  }

  @Transactional
  public AcceptedEvent accept(UUID projectId, CreateEventRequest request, String idempotencyKey) {
    validateIdempotencyKey(idempotencyKey);

    JsonNode canonicalData = canonicalize(request.data());
    requireStorableValues(canonicalData);
    String payloadJson = writeJson(canonicalData);
    if (payloadJson.getBytes(StandardCharsets.UTF_8).length > maxPayloadBytes) {
      throw new PayloadTooLargeException(
          "Serialized event data exceeds the configured maximum of " + maxPayloadBytes + " bytes.");
    }

    String fingerprint = ApiKeyAuthService.sha256(request.eventType() + "\n" + payloadJson);
    UUID eventId = UUID.randomUUID();
    List<InsertedEvent> inserted =
        jdbcTemplate.query(
            INSERT_EVENT_SQL,
            (rs, rowNum) ->
                new InsertedEvent(
                    rs.getObject("id", UUID.class),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getString("stored_payload")),
            eventId,
            projectId,
            request.eventType(),
            payloadJson,
            idempotencyKey,
            fingerprint);

    if (inserted.isEmpty()) {
      EventRow existing = findExisting(projectId, idempotencyKey);
      if (!constantTimeEquals(existing.fingerprint(), fingerprint)) {
        throw new IdempotencyConflictException();
      }
      return new AcceptedEvent(existing.id(), existing.createdAt(), true);
    }

    InsertedEvent created = inserted.getFirst();
    requireDeliverableBody(created, request.eventType());
    UUID outboxId = UUID.randomUUID();
    jdbcTemplate.update(
        """
        INSERT INTO outbox_messages (id, project_id, aggregate_id, message_type, payload)
        VALUES (?, ?, ?, 'EVENT_INGESTED', ?::jsonb)
        """,
        outboxId,
        projectId,
        created.id(),
        writeJson(
            new EventIngestedEnvelope(
                EventIngestedEnvelope.SCHEMA_VERSION, created.id(), projectId, outboxId)));

    return new AcceptedEvent(created.id(), created.createdAt(), false);
  }

  private EventRow findExisting(UUID projectId, String idempotencyKey) {
    try {
      return jdbcTemplate.queryForObject(
          """
          SELECT id, created_at, request_fingerprint
          FROM events
          WHERE project_id = ? AND idempotency_key = ?
          """,
          (rs, rowNum) ->
              new EventRow(
                  rs.getObject("id", UUID.class),
                  rs.getTimestamp("created_at").toInstant(),
                  rs.getString("request_fingerprint").trim()),
          projectId,
          idempotencyKey);
    } catch (EmptyResultDataAccessException exception) {
      throw new IllegalStateException(
          "Idempotency conflict was reported but the original event was not found", exception);
    }
  }

  /**
   * Refuses a new event whose frozen fan-out body would exceed {@link
   * FanoutBodyCodec#MAX_BODY_BYTES}. The body is encoded exactly as fan-out will encode it, from
   * PostgreSQL's rendering of the row just inserted, so the check is byte-exact; the exception
   * rolls the insert back. An idempotent replay never reaches this check: its event was accepted
   * earlier.
   */
  private void requireDeliverableBody(InsertedEvent created, String eventType) {
    byte[] body;
    try {
      body =
          FanoutBodyCodec.encode(
              objectMapper, created.id(), eventType, created.createdAt(), created.storedPayload());
    } catch (StreamConstraintsException exception) {
      // The request passed the same read constraints, so only a number PostgreSQL expanded to
      // plain notation can fail them here; requireStorableValues normally refuses it earlier.
      throw new InvalidRequestException(numberDetail);
    }
    if (body.length > FanoutBodyCodec.MAX_BODY_BYTES) {
      throw new PayloadTooLargeException(EXPANDED_BODY_DETAIL);
    }
  }

  private void validateIdempotencyKey(String key) {
    if (key == null) {
      return;
    }
    if (key.isBlank() || key.length() > 128 || !key.matches("[A-Za-z0-9._:-]+")) {
      throw new InvalidRequestException(
          "Idempotency-Key must be 1-128 characters using letters, numbers, dot, underscore, colon or hyphen");
    }
  }

  private JsonNode canonicalize(JsonNode node) {
    if (node.isObject()) {
      ObjectNode objectNode = (ObjectNode) node;
      ObjectNode sorted = objectMapper.createObjectNode();
      objectNode.properties().stream()
          .map(Map.Entry::getKey)
          .sorted(Comparator.naturalOrder())
          .forEach(name -> sorted.set(name, canonicalize(objectNode.get(name))));
      return sorted;
    }
    if (node.isArray()) {
      var array = objectMapper.createArrayNode();
      node.forEach(value -> array.add(canonicalize(value)));
      return array;
    }
    return node.deepCopy();
  }

  private String writeJson(Object value) {
    try {
      return objectMapper.writeValueAsString(value);
    } catch (JacksonException exception) {
      throw new IllegalStateException("Could not serialize event data", exception);
    }
  }

  private boolean constantTimeEquals(String left, String right) {
    return MessageDigest.isEqual(
        left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
  }

  /**
   * Values PostgreSQL cannot store, or fan-out could not read back, are client errors rather than
   * database failures, at any depth:
   *
   * <ul>
   *   <li>{@code jsonb} cannot store {@code \u0000}, so a NUL byte in a string value or in an
   *       object property name is refused;
   *   <li>{@code jsonb} stores a number as {@code numeric} and renders it in plain notation, so
   *       {@code 1e1000} becomes 1,001 digits: a number whose plain notation has more digits than
   *       the mapper reads ({@code StreamReadConstraints}, 1,000 by default) could not be fanned
   *       out, and one beyond {@code numeric}'s range (131,072 integer or 16,383 fraction digits)
   *       could not even be stored.
   * </ul>
   */
  private void requireStorableValues(JsonNode node) {
    if (node.isString()) {
      requireNoNullByte(node.asString());
    } else if (node.isBigDecimal()) {
      if (plainDigits(node.decimalValue()) > maxNumberDigits) {
        throw new InvalidRequestException(numberDetail);
      }
    } else if (node.isObject()) {
      for (Map.Entry<String, JsonNode> property : node.properties()) {
        requireNoNullByte(property.getKey());
        requireStorableValues(property.getValue());
      }
    } else if (node.isArray()) {
      node.forEach(this::requireStorableValues);
    }
  }

  /**
   * Digits of {@code value} in plain notation, as PostgreSQL renders it, without sign, decimal
   * point or a lone leading zero; computed from precision and scale, never by building the string
   * (a literal such as {@code 1e999999999} is short but has a billion digits).
   */
  static long plainDigits(BigDecimal value) {
    long precision = value.precision();
    long scale = value.scale();
    return Math.max(precision - scale, 0) + Math.max(scale, 0);
  }

  private static void requireNoNullByte(String text) {
    if (text.indexOf('\u0000') >= 0) {
      throw new InvalidRequestException("Request data must not contain NUL bytes");
    }
  }

  private record EventRow(UUID id, Instant createdAt, String fingerprint) {}

  /** A row the INSERT created, with PostgreSQL's rendering of its stored payload. */
  private record InsertedEvent(UUID id, Instant createdAt, String storedPayload) {}

  public record AcceptedEvent(UUID eventId, Instant createdAt, boolean replayed) {}

  /**
   * The AMQP envelope stored in {@code outbox_messages.payload} and published as the message body:
   * version 2, identity only (ADR-021, remediation step R5.1b). The fan-out consumer matches the
   * outbox row by {@code (projectId, outboxId, eventId)} and reads type, time and data from {@code
   * events}, so the event data is stored once. {@code outboxId} equals the AMQP message ID the
   * publisher sets. A consumer built before remediation step R5.1a rejects this body as malformed,
   * so R5.1a must run on every instance before this producer is deployed (ADR-021).
   */
  private record EventIngestedEnvelope(
      int schemaVersion, UUID eventId, UUID projectId, UUID outboxId) {
    static final int SCHEMA_VERSION = 2;
  }
}
