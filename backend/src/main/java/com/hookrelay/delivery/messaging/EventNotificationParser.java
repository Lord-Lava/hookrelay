package com.hookrelay.delivery.messaging;

import com.hookrelay.delivery.application.EventNotification;
import com.hookrelay.delivery.application.RejectedNotification;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.springframework.amqp.core.Message;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * Validates the AMQP event envelope (ADR-013, ADR-021). Three shapes are accepted, each with an
 * exact field set:
 *
 * <ul>
 *   <li>legacy, without {@code schemaVersion}: {@code eventId, projectId, eventType, createdAt,
 *       data} (read as version 1);
 *   <li>version 1: {@code schemaVersion: 1} plus the five legacy fields;
 *   <li>version 2 (thin): {@code schemaVersion: 2, eventId, projectId, outboxId}, where {@code
 *       outboxId} must equal the AMQP message ID.
 * </ul>
 *
 * <p>An integer {@code schemaVersion} other than 1 or 2 is rejected as {@code
 * UNSUPPORTED_SCHEMA_VERSION} whatever the rest of the body holds; everything else that does not
 * match a shape is {@code MALFORMED}. The outbox ID always comes from the AMQP message ID.
 */
@Component
public class EventNotificationParser {
  private static final int MAX_BODY_BYTES = 1024 * 1024;
  private static final String SCHEMA_VERSION = "schemaVersion";
  private static final Set<String> FULL_FIELDS =
      Set.of("eventId", "projectId", "eventType", "createdAt", "data");
  private static final Set<String> VERSIONED_FULL_FIELDS =
      Set.of(SCHEMA_VERSION, "eventId", "projectId", "eventType", "createdAt", "data");
  private static final Set<String> THIN_FIELDS =
      Set.of(SCHEMA_VERSION, "eventId", "projectId", "outboxId");

  private final ObjectReader reader;

  public EventNotificationParser(ObjectMapper mapper) {
    reader =
        mapper
            .reader()
            .with(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
  }

  public EventNotification parse(Message message) {
    if (message.getBody().length > MAX_BODY_BYTES)
      throw new RejectedNotification(RejectedNotification.Reason.TOO_LARGE);
    try {
      if (!"application/json".equals(message.getMessageProperties().getContentType()))
        throw new IllegalArgumentException();
      JsonNode root = reader.readTree(message.getBody());
      if (root == null || !root.isObject()) throw new IllegalArgumentException();
      UUID outboxId = uuid(message.getMessageProperties().getMessageId());
      if (!root.has(SCHEMA_VERSION)) return full(root, outboxId, FULL_FIELDS);
      return switch (schemaVersion(root.get(SCHEMA_VERSION))) {
        case EventNotification.VERSION_FULL -> full(root, outboxId, VERSIONED_FULL_FIELDS);
        case EventNotification.VERSION_THIN -> thin(root, outboxId);
        default ->
            throw new RejectedNotification(RejectedNotification.Reason.UNSUPPORTED_SCHEMA_VERSION);
      };
    } catch (RejectedNotification rejected) {
      throw rejected;
    } catch (RuntimeException exception) {
      throw new RejectedNotification(RejectedNotification.Reason.MALFORMED);
    }
  }

  /** The version number, or -1 for an integer outside the int range; non-integers are malformed. */
  private static int schemaVersion(JsonNode value) {
    if (!value.isIntegralNumber()) throw new IllegalArgumentException();
    return value.canConvertToInt() ? value.intValue() : -1;
  }

  private static EventNotification full(JsonNode root, UUID outboxId, Set<String> fields) {
    requireExactly(root, fields);
    if (!root.path("data").isObject()) throw new IllegalArgumentException();
    String type = text(root, "eventType");
    if (type.isBlank() || type.length() > 128) throw new IllegalArgumentException();
    String created = text(root, "createdAt");
    if (created.length() > 40) throw new IllegalArgumentException();
    return new EventNotification(
        EventNotification.VERSION_FULL,
        outboxId,
        uuid(text(root, "projectId")),
        uuid(text(root, "eventId")),
        type,
        Instant.parse(created));
  }

  private static EventNotification thin(JsonNode root, UUID outboxId) {
    requireExactly(root, THIN_FIELDS);
    if (!uuid(text(root, "outboxId")).equals(outboxId)) throw new IllegalArgumentException();
    return new EventNotification(
        EventNotification.VERSION_THIN,
        outboxId,
        uuid(text(root, "projectId")),
        uuid(text(root, "eventId")),
        null,
        null);
  }

  private static void requireExactly(JsonNode root, Set<String> fields) {
    if (root.size() != fields.size()
        || root.properties().stream().anyMatch(e -> !fields.contains(e.getKey())))
      throw new IllegalArgumentException();
  }

  private static String text(JsonNode root, String field) {
    JsonNode value = root.path(field);
    if (!value.isString()) throw new IllegalArgumentException();
    return value.asString();
  }

  private static UUID uuid(String value) {
    if (value == null || value.length() != 36) throw new IllegalArgumentException();
    UUID id = UUID.fromString(value);
    if (!id.toString().equals(value)) throw new IllegalArgumentException();
    return id;
  }
}
