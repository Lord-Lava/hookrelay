package com.hookrelay.event.application;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.IdempotencyKeys;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.event.api.CreateEventRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Accepts an event: validates and canonicalises its data, then inserts the event and its outbox row
 * in one transaction, or answers an idempotent repeat or a conflict (ADR-003, ADR-013).
 *
 * <p>Every answer is counted in {@code hookrelay.events.ingested{outcome}} (ADR-022) once the
 * transaction has completed: {@code created} and {@code duplicate} after the commit, so a rolled
 * back insert is never counted as accepted, and {@code conflict} after the rollback that the 409
 * causes. Validation failures are client errors of the HTTP layer and are not counted here; that
 * includes every 413 (the configured data limit, the pre-insert frozen-body bounds and the exact
 * check after the INSERT). A repeat that a pre-insert bound answers from the stored event is
 * counted once, as {@code duplicate} or {@code conflict}, like any other repeat.
 *
 * <p>Logs (ADR-022): an INFO {@code Event accepted} line after each commit and an INFO {@code
 * Idempotency conflict} line before a 409, with identifiers and sizes as key-value pairs only.
 */
@Slf4j
@Service
public class EventIngestionService {
  private static final String INSERT_EVENT_SQL =
      """
      INSERT INTO events (id, project_id, event_type, payload, idempotency_key, request_fingerprint, created_at)
      VALUES (?, ?, ?, ?::jsonb, ?, ?, now())
      ON CONFLICT (project_id, idempotency_key) WHERE idempotency_key IS NOT NULL DO NOTHING
      RETURNING id, created_at, payload::text AS stored_payload
      """;

  private static final String FIND_BY_IDEMPOTENCY_KEY =
      """
      SELECT id, created_at, request_fingerprint
      FROM events
      WHERE project_id = ? AND idempotency_key = ?
      """;

  private static final RowMapper<EventRow> EVENT_ROW =
      (rs, rowNum) ->
          new EventRow(
              rs.getObject("id", UUID.class),
              rs.getTimestamp("created_at").toInstant(),
              rs.getString("request_fingerprint").trim());

  /**
   * Most bytes PostgreSQL's {@code jsonb} text rendering may give the numbers of one event's data
   * (1 MiB; maintainer decision 2026-12-02, a pre-beta contract change like the 1,000-digit rule
   * under ruling X-16). Ingestion and fan-out read that rendering back, so this bounds their work
   * also for numbers the frozen body writes short ({@code 1e-999} renders as 1,001 characters but
   * is delivered as {@code 1E-999}). Never below {@link FanoutBodyCodec#MAX_BODY_BYTES}.
   */
  static final long MAX_RENDERED_NUMBER_BYTES = 1_048_576;

  /**
   * Detail of the 413 for data whose numbers PostgreSQL would render beyond {@link
   * #MAX_RENDERED_NUMBER_BYTES}.
   */
  static final String RENDERED_NUMBERS_DETAIL =
      "Event data numbers would expand beyond the "
          + MAX_RENDERED_NUMBER_BYTES
          + "-byte limit of their stored plain-notation rendering.";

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
  private final Counter createdEvents;
  private final Counter duplicateEvents;
  private final Counter conflictingEvents;

  public EventIngestionService(
      JdbcTemplate jdbcTemplate,
      ObjectMapper objectMapper,
      MeterRegistry meterRegistry,
      @Value("${hookrelay.events.max-payload-bytes:262144}") int maxPayloadBytes) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
    this.maxPayloadBytes = maxPayloadBytes;
    createdEvents = ingested(meterRegistry, "created");
    duplicateEvents = ingested(meterRegistry, "duplicate");
    conflictingEvents = ingested(meterRegistry, "conflict");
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
    NumberSizes numbers = new NumberSizes();
    requireStorableValues(canonicalData, numbers);
    String payloadJson = writeJson(canonicalData);
    int payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8).length;
    if (payloadBytes > maxPayloadBytes) {
      throw new PayloadTooLargeException(
          "Serialized event data exceeds the configured maximum of " + maxPayloadBytes + " bytes.");
    }

    String fingerprint = ApiKeyAuthService.sha256(request.eventType() + "\n" + payloadJson);
    String tooLarge =
        numbers.minimumBodyBytes > FanoutBodyCodec.MAX_BODY_BYTES
            ? EXPANDED_BODY_DETAIL
            : numbers.renderedBytes > MAX_RENDERED_NUMBER_BYTES ? RENDERED_NUMBERS_DETAIL : null;
    if (tooLarge != null) {
      // The numbers alone would exceed the frozen body's cap, or their stored rendering would
      // exceed its own cap: refuse before the INSERT, so PostgreSQL never renders, and this
      // request never reads back, the expanded payload. An idempotent replay is still answered
      // from the stored event (it was accepted earlier).
      return findExistingIfAny(projectId, idempotencyKey)
          .map(existing -> replayOf(existing, fingerprint, payloadBytes))
          .orElseThrow(() -> new PayloadTooLargeException(tooLarge));
    }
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
      return replayOf(findExisting(projectId, idempotencyKey), fingerprint, payloadBytes);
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

    afterCompletion(true, () -> accepted(createdEvents, created.id(), false, payloadBytes));
    return new AcceptedEvent(created.id(), created.createdAt(), false);
  }

  /** The stored event's answer to a repeat with {@code fingerprint}: a replay, or 409. */
  private AcceptedEvent replayOf(EventRow existing, String fingerprint, int payloadBytes) {
    if (!constantTimeEquals(existing.fingerprint(), fingerprint)) {
      afterCompletion(false, conflictingEvents::increment);
      // The key is client data and is never logged; the event it names is.
      log.atInfo()
          .setMessage("Idempotency conflict")
          .addKeyValue("eventId", existing.id())
          .addKeyValue("payloadBytes", payloadBytes)
          .log();
      throw new IdempotencyConflictException();
    }
    afterCompletion(true, () -> accepted(duplicateEvents, existing.id(), true, payloadBytes));
    return new AcceptedEvent(existing.id(), existing.createdAt(), true);
  }

  /**
   * Counts an accepted event and logs it (ADR-022): one INFO line per accepted request, after the
   * commit, with the event ID, whether it was an idempotent repeat and the size of the stored data.
   * Never the event type, data or idempotency key; the request and project IDs are in the MDC.
   */
  private static void accepted(Counter counter, UUID eventId, boolean duplicate, int payloadBytes) {
    counter.increment();
    log.atInfo()
        .setMessage("Event accepted")
        .addKeyValue("eventId", eventId)
        .addKeyValue("duplicate", duplicate)
        .addKeyValue("payloadBytes", payloadBytes)
        .log();
  }

  private static Counter ingested(MeterRegistry meterRegistry, String outcome) {
    return Counter.builder(HookRelayMeters.EVENTS_INGESTED)
        .description("Event ingestion answers, by outcome")
        .tag(HookRelayMeters.OUTCOME, outcome)
        .register(meterRegistry);
  }

  /**
   * Runs {@code action} (a meter update, a log line) when the surrounding transaction completes,
   * outside it: only after a commit when {@code onlyOnCommit}, otherwise whatever the outcome.
   * Without transaction synchronization (a direct call outside Spring's transaction management) it
   * runs at once.
   */
  private static void afterCompletion(boolean onlyOnCommit, Runnable action) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      action.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (!onlyOnCommit || status == STATUS_COMMITTED) {
              action.run();
            }
          }
        });
  }

  private EventRow findExisting(UUID projectId, String idempotencyKey) {
    try {
      return jdbcTemplate.queryForObject(
          FIND_BY_IDEMPOTENCY_KEY, EVENT_ROW, projectId, idempotencyKey);
    } catch (EmptyResultDataAccessException exception) {
      throw new IllegalStateException(
          "Idempotency conflict was reported but the original event was not found", exception);
    }
  }

  /** The event stored under {@code idempotencyKey}, if the request has a key and one exists. */
  private Optional<EventRow> findExistingIfAny(UUID projectId, String idempotencyKey) {
    if (idempotencyKey == null) {
      return Optional.empty();
    }
    return jdbcTemplate
        .query(FIND_BY_IDEMPOTENCY_KEY, EVENT_ROW, projectId, idempotencyKey)
        .stream()
        .findFirst();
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
    if (key.isBlank()
        || key.length() > IdempotencyKeys.MAX_LENGTH
        || !key.matches(IdempotencyKeys.CHARACTERS)) {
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
   *
   * <p>In the same walk, O(input) and building nothing proportional to the expansion, every number
   * adds to {@code sizes}: {@link #minimumBodyBytes} for the decimal numbers, and {@link
   * #renderedBytes} for every number (integers render as their own digits).
   */
  private void requireStorableValues(JsonNode node, NumberSizes sizes) {
    if (node.isString()) {
      requireNoNullByte(node.asString());
    } else if (node.isBigDecimal()) {
      BigDecimal value = node.decimalValue();
      if (plainDigits(value) > maxNumberDigits) {
        throw new InvalidRequestException(numberDetail);
      }
      sizes.minimumBodyBytes += minimumBodyBytes(value);
      sizes.renderedBytes += renderedBytes(value);
    } else if (node.isNumber()) {
      sizes.renderedBytes += renderedBytes(node.decimalValue());
    } else if (node.isObject()) {
      for (Map.Entry<String, JsonNode> property : node.properties()) {
        requireNoNullByte(property.getKey());
        requireStorableValues(property.getValue(), sizes);
      }
    } else if (node.isArray()) {
      for (JsonNode element : node) {
        requireStorableValues(element, sizes);
      }
    }
  }

  /** The two per-event sums {@link #requireStorableValues} collects. */
  private static final class NumberSizes {
    private long minimumBodyBytes;
    private long renderedBytes;
  }

  /**
   * The length of PostgreSQL's {@code jsonb} text rendering of {@code value}, from precision and
   * scale only: {@code numeric} keeps the display scale {@code max(0, scale)} and prints plain
   * notation, so the length is the sign, the integer digits (at least the one {@code 0}; an
   * exponent's zeros included) and, with a positive display scale, the decimal point and that many
   * fraction digits. Zero has no sign ({@code -0.0} renders as {@code 0.0}).
   */
  static long renderedBytes(BigDecimal value) {
    boolean zero = value.signum() == 0;
    long sign = value.signum() < 0 ? 1 : 0;
    long precision = value.precision();
    long scale = value.scale();
    long displayScale = Math.max(0, scale);
    long integerDigits = zero ? 1 : Math.max(1, precision - scale);
    return sign + integerDigits + (displayScale > 0 ? 1 + displayScale : 0);
  }

  /**
   * A lower bound of the bytes {@code value} takes in the frozen fan-out body, computed from
   * precision and scale only. The body is encoded from PostgreSQL's rendering: {@code numeric}
   * keeps the display scale {@code max(0, scale)} and prints plain notation, which the mapper reads
   * back as the same value and scale and writes with {@code BigDecimal.toString()}. That is plain
   * notation unless the adjusted exponent is below -6, where it is the exponent form. The plain
   * length is the sign, the integer digits (at least the one {@code 0}), and the decimal point with
   * the scale's fraction digits; below -6 the bound is the shorter of the plain and the exponent
   * form, so it stays a lower bound whichever form is written. The sum over all numbers can
   * therefore exceed the cap only when the exact check after the INSERT would refuse the body too.
   */
  static long minimumBodyBytes(BigDecimal value) {
    boolean zero = value.signum() == 0;
    long sign = value.signum() < 0 ? 1 : 0;
    long precision = value.precision();
    long scale = value.scale();
    long displayScale = Math.max(0, scale);
    long plain = renderedBytes(value);
    long adjustedExponent = zero ? -displayScale : precision - 1 - scale;
    if (adjustedExponent >= -6) {
      return plain;
    }
    // Here scale > 0, so the written unscaled value has the literal's precision (1 for zero)
    long mantissaDigits = zero ? 1 : precision;
    long exponential =
        sign
            + mantissaDigits
            + (mantissaDigits > 1 ? 1 : 0)
            + 2 // "E-"
            + decimalDigits(-adjustedExponent);
    return Math.min(plain, exponential);
  }

  private static long decimalDigits(long positive) {
    long digits = 1;
    for (long rest = positive; rest >= 10; rest /= 10) {
      digits++;
    }
    return digits;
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
