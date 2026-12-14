package com.hookrelay.notification.infrastructure.resend;

import java.time.Duration;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the parts of a Resend answer that classification uses: the status, {@code retry-after}, and
 * from a body of at most the configured size Resend's message {@code id} or error {@code name}
 * (observed body shape {@code {"message", "name", "statusCode"}}, {@code docs/EMAIL_PLAN.md}
 * Section 17). Values outside their expected shapes are treated as absent.
 */
final class ResendResponseReader {

  /** Longest provider message ID kept ({@code email_messages.provider_message_id}). */
  static final int MAX_MESSAGE_ID_LENGTH = 128;

  /** Longest {@code retry-after} honoured before the dispatch loop's own clamp, in seconds. */
  static final long MAX_RETRY_AFTER_SECONDS = 86_400;

  private static final Pattern MESSAGE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
  private static final Pattern ERROR_NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");
  private static final Pattern DELTA_SECONDS = Pattern.compile("[0-9]{1,9}");

  /** A mapper of its own, so the application's JSON settings cannot change what is read. */
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final int maxBytes;

  ResendResponseReader(int maxBytes) {
    this.maxBytes = maxBytes;
  }

  /**
   * @param body the bytes read, at most {@code maxBytes + 1}; null when the body could not be read
   */
  ResendResponse response(int status, String retryAfterHeader, byte[] body) {
    Duration retryAfter = retryAfter(retryAfterHeader);
    if (body == null || body.length > maxBytes) {
      return new ResendResponse(status, null, null, retryAfter, true);
    }
    JsonNode tree;
    try {
      tree = body.length == 0 ? null : MAPPER.readTree(body);
    } catch (JacksonException malformed) {
      tree = null;
    }
    if (tree == null || !tree.isObject()) {
      return new ResendResponse(status, null, null, retryAfter, true);
    }
    boolean successful = status >= 200 && status <= 299;
    String messageId = successful ? text(tree, "id", MESSAGE_ID) : null;
    String errorName = successful ? null : text(tree, "name", ERROR_NAME);
    boolean unusable = successful ? messageId == null : errorName == null;
    return new ResendResponse(status, messageId, errorName, retryAfter, unusable);
  }

  /** Delta-seconds only (the form Resend documents); an HTTP-date or anything else is absent. */
  static Duration retryAfter(String header) {
    if (header == null) {
      return null;
    }
    String value = header.trim();
    if (!DELTA_SECONDS.matcher(value).matches()) {
      return null;
    }
    long seconds = Long.parseLong(value);
    return Duration.ofSeconds(Math.min(seconds, MAX_RETRY_AFTER_SECONDS));
  }

  private static String text(JsonNode tree, String field, Pattern shape) {
    JsonNode value = tree.get(field);
    if (value == null || !value.isString()) {
      return null;
    }
    String text = value.asString();
    return shape.matcher(text).matches() ? text : null;
  }
}
