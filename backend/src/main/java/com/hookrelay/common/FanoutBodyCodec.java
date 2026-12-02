package com.hookrelay.common;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The frozen fan-out body, version {@value #VERSION} (ADR-013): {@code eventId}, {@code eventType},
 * {@code createdAt} and {@code data}, where {@code data} is PostgreSQL's rendering of the stored
 * {@code jsonb} payload ({@code payload::text}) read back and written by the application's mapper.
 * It is the exact byte sequence that fan-out persists, signs and delivers.
 *
 * <p>Ingestion and fan-out both call {@link #encode} (remediation step R5.5, ruling X-16):
 * ingestion on the {@code payload::text} its INSERT returns, so it can refuse an event whose body
 * would exceed {@link #MAX_BODY_BYTES} before anything is committed; fan-out on the {@code
 * payload::text} it reads under the event lock. PostgreSQL stores numbers as {@code numeric} and
 * renders them in plain notation, so {@code 1e300} in a request becomes 301 digits here; the
 * request's own size says nothing about the body's.
 *
 * <p>The class lives in {@code common} because the {@code event} and {@code delivery} features both
 * use it; it depends only on Jackson and the JDK, never on a feature package. It is stateless.
 */
public final class FanoutBodyCodec {

  /** The {@code event_fanouts.body_version} of the bodies this class produces. */
  public static final String VERSION = "v1";

  /** Smallest body {@code event_fanouts} accepts (V9 {@code CHECK}). */
  public static final int MIN_BODY_BYTES = 2;

  /** Largest body {@code event_fanouts} accepts (V9 {@code CHECK}); 264 KiB. */
  public static final int MAX_BODY_BYTES = 270_336;

  private FanoutBodyCodec() {}

  /**
   * Encodes the version {@value #VERSION} body.
   *
   * @param mapper the application's mapper; its number parsing decides how {@code data} is written
   * @param eventId the event's ID
   * @param eventType the stored event type
   * @param createdAt the stored creation time, written with {@link Instant#toString()}
   * @param storedPayloadText PostgreSQL's {@code payload::text} of the event
   * @return the UTF-8 JSON body; not checked against {@link #MAX_BODY_BYTES}
   * @throws JacksonException if {@code storedPayloadText} cannot be read, for example a number
   *     whose plain notation exceeds the mapper's maximum number length
   */
  public static byte[] encode(
      ObjectMapper mapper,
      UUID eventId,
      String eventType,
      Instant createdAt,
      String storedPayloadText) {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(eventType, "eventType");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(storedPayloadText, "storedPayloadText");
    ObjectNode body = mapper.createObjectNode();
    body.put("eventId", eventId.toString());
    body.put("eventType", eventType);
    body.put("createdAt", createdAt.toString());
    body.set("data", mapper.readTree(storedPayloadText));
    return mapper.writeValueAsBytes(body);
  }

  /** Whether {@code body} fits the {@code event_fanouts.body} bounds. */
  public static boolean withinLimits(byte[] body) {
    return body.length >= MIN_BODY_BYTES && body.length <= MAX_BODY_BYTES;
  }
}
