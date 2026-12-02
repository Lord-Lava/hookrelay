package com.hookrelay.delivery.domain;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The durable record of one notification the fan-out consumer rejected to the broker DLQ (table
 * {@code fanout_rejections}, remediation step R5.5, audit M-18). It is written before the reject,
 * so no rejected notification is left without a trace. Operator data only: no API exposes it, and a
 * future tenant view must filter by {@code projectId}.
 *
 * <p>It never holds a payload, a broker body, SQL or an exception message: {@code detail} is an
 * exception class name, and {@code messageId} is kept only when it is a short token of a safe
 * alphabet (the publisher sets the outbox ID).
 *
 * @param projectId the project the notification named; null when the body could not be read ({@code
 *     MALFORMED}, {@code TOO_LARGE}, {@code UNSUPPORTED_SCHEMA_VERSION}). For {@code
 *     UNKNOWN_IDENTITY} it is the claimed, unverified value: no matching outbox row was found
 * @param outboxId the outbox ID the notification named, null when the body could not be read
 * @param eventId the event ID the notification named, null when the body could not be read
 * @param messageId the AMQP message ID, or null when absent or not a safe token
 * @param reason why the notification was rejected
 * @param detail the class name of the failure for {@code INVARIANT_FAILURE} and {@code
 *     CONTENTION_EXHAUSTED}, otherwise null; at most {@value #MAX_DETAIL_LENGTH} characters
 * @param bodyBytes size of the broker body in bytes
 * @param redelivered whether the broker marked the delivery as redelivered
 * @param consumerInstance the instance that rejected it, at most {@value #MAX_TOKEN_LENGTH}
 *     characters
 */
public record FanoutRejection(
    UUID projectId,
    UUID outboxId,
    UUID eventId,
    String messageId,
    Reason reason,
    String detail,
    int bodyBytes,
    boolean redelivered,
    String consumerInstance) {

  /** Longest {@code message_id} and {@code consumer_instance} ({@code VARCHAR(80)}). */
  public static final int MAX_TOKEN_LENGTH = 80;

  /** Longest {@code detail} ({@code VARCHAR(200)}). */
  public static final int MAX_DETAIL_LENGTH = 200;

  private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9._:-]{1,80}");
  private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z0-9_.$]{1,200}");

  /**
   * Why a notification was rejected; the closed set of the {@code fanout_rejections.reason} {@code
   * CHECK} (V22) and of the {@code reason} tag of {@code hookrelay.fanout.rejections}.
   */
  public enum Reason {
    MALFORMED,
    TOO_LARGE,
    UNKNOWN_IDENTITY,
    METADATA_MISMATCH,
    HISTORICAL_EVENT,
    UNSUPPORTED_SCHEMA_VERSION,
    /** A failure that is neither contention nor infrastructure; retrying cannot change it. */
    INVARIANT_FAILURE,
    /** Contention outlasted {@code hookrelay.fanout.contention-max-redeliveries} requeues. */
    CONTENTION_EXHAUSTED
  }

  public FanoutRejection {
    Objects.requireNonNull(reason, "reason");
    if (messageId != null && !SAFE_TOKEN.matcher(messageId).matches()) {
      messageId = null;
    }
    if (detail != null && !CLASS_NAME.matcher(detail).matches()) {
      throw new IllegalArgumentException("A rejection detail is an exception class name");
    }
    if (bodyBytes < 0) {
      throw new IllegalArgumentException("Body size must not be negative");
    }
    if (consumerInstance == null || !SAFE_TOKEN.matcher(consumerInstance).matches()) {
      throw new IllegalArgumentException("Consumer instance must be a short safe token");
    }
  }

  /**
   * The {@code detail} of {@code failure}: its class name, with any character outside {@code
   * [A-Za-z0-9_.$]} replaced by {@code _}, cut to {@value #MAX_DETAIL_LENGTH} characters.
   */
  public static String detailOf(Throwable failure) {
    String name = failure.getClass().getName().replaceAll("[^A-Za-z0-9_.$]", "_");
    return name.length() > MAX_DETAIL_LENGTH ? name.substring(0, MAX_DETAIL_LENGTH) : name;
  }
}
