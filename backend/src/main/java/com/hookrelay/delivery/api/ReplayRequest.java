package com.hookrelay.delivery.api;

import com.hookrelay.common.InvalidRequestException;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The optional body of {@code POST /v1/deliveries/{deliveryId}/replay}: {@code {"reason": "..."}}
 * (ruling X-14). The effective reason is persisted in {@code delivery_cycles.reason} and enters the
 * request fingerprint, so one {@code Idempotency-Key} with two different reasons is a conflict.
 *
 * @param reason the client's reason, or null when the body or the field is absent
 */
public record ReplayRequest(String reason) {

  /** The reason of a replay whose request carries none. */
  public static final String DEFAULT_REASON = "manual-replay";

  /** Most characters (Unicode code points) of a reason; {@code delivery_cycles.reason} is 160. */
  public static final int MAX_REASON_LENGTH = 160;

  private static final String FIELD = "reason";

  /**
   * Reads the request body strictly: no body means no reason; otherwise the body must be a JSON
   * object whose only member is {@code reason}, a string or null.
   *
   * @param body the parsed body, or null when the request had none
   * @throws InvalidRequestException for any other JSON shape
   */
  static ReplayRequest from(JsonNode body) {
    if (body == null) return new ReplayRequest(null);
    if (!body.isObject()) {
      throw new InvalidRequestException("Request body must be a JSON object");
    }
    for (Map.Entry<String, JsonNode> member : body.properties()) {
      if (!FIELD.equals(member.getKey())) {
        throw new InvalidRequestException("Request body may only contain the field 'reason'");
      }
    }
    JsonNode reason = body.get(FIELD);
    if (reason == null || reason.isNull()) return new ReplayRequest(null);
    if (!reason.isString()) {
      throw new InvalidRequestException("Field 'reason' must be a string");
    }
    return new ReplayRequest(reason.asString());
  }

  /**
   * The reason to persist: {@link #DEFAULT_REASON} when none was sent, otherwise the trimmed
   * reason. The reason as sent must be at most {@value #MAX_REASON_LENGTH} characters, the bound
   * the OpenAPI schema's {@code maxLength} states (JSON Schema counts the value as sent), so a
   * schema-valid request and an accepted one have the same upper bound (CodeRabbit PR #26 B23).
   * After trimming it must be non-blank and free of control characters and unpaired surrogates,
   * rules the schema can only describe, so the server is stricter there.
   *
   * @throws InvalidRequestException when the reason violates a rule
   */
  String effectiveReason() {
    if (reason == null) return DEFAULT_REASON;
    if (reason.codePointCount(0, reason.length()) > MAX_REASON_LENGTH) {
      throw new InvalidRequestException(
          "Field 'reason' must be at most " + MAX_REASON_LENGTH + " characters");
    }
    String trimmed = reason.strip();
    if (trimmed.isEmpty()) {
      throw new InvalidRequestException("Field 'reason' must not be blank");
    }
    if (trimmed.codePoints().anyMatch(ReplayRequest::forbidden)) {
      throw new InvalidRequestException(
          "Field 'reason' must not contain control characters or unpaired surrogates");
    }
    return trimmed;
  }

  private static boolean forbidden(int codePoint) {
    return Character.isISOControl(codePoint)
        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE);
  }
}
