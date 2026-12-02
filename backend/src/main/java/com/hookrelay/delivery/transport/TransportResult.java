package com.hookrelay.delivery.transport;

import com.hookrelay.delivery.domain.AttemptOutcome;
import java.time.Instant;

/**
 * Result of one webhook delivery attempt.
 *
 * <p>{@link SsrfSafeWebhookTransport} returns it when an HTTP response arrived. The delivery worker
 * also builds one, with status code {@code 0} and no body, from a classified {@link
 * TransportException}. The response body is bounded: at most {@link
 * WebhookTransportProperties#maxResponseBodyBytes()} bytes are kept as a diagnostic preview, and
 * full bodies are never retained.
 *
 * @param statusCode HTTP status code, or {@code 0} when no response was received
 * @param body bounded response-body preview, or {@code null} when none was read
 * @param sentAt instant the request was handed to the HTTP client (before connect and TLS)
 * @param outcome attempt outcome; for a response it follows the status code
 * @param durationMs for a response, milliseconds from {@code sentAt} until the status line and
 *     headers arrived (time to headers; the bounded body read is not included); for a transport
 *     failure, the time until the failure
 * @param errorCode reason code matching {@code [A-Z0-9_]{1,80}}. For a response: {@code null} for
 *     2xx, otherwise {@code HTTP_408}, {@code HTTP_429}, {@code HTTP_5XX}, {@code HTTP_3XX} or
 *     {@code HTTP_4XX} (every other non-2xx status), and {@code RESPONSE_READ_FAILED} when the body
 *     could not be read. For a transport failure: the {@link TransportException#failureCategory()}
 * @param retryAt retry hint parsed from {@code Retry-After} for retryable responses (delay-seconds
 *     counted from the receipt of the response, RFC 9110 section 10.2.3), or {@code null}
 */
public record TransportResult(
    int statusCode,
    String body,
    Instant sentAt,
    AttemptOutcome outcome,
    Long durationMs,
    String errorCode,
    Instant retryAt) {}
