package com.hookrelay.outbox;

/**
 * One sample of the outbox backlog. The counts saturate: {@link OutboxStore#BACKLOG_COUNT_CAP} + 1
 * means "more than the cap".
 *
 * @param pending rows in status {@code PENDING}, due or waiting for their retry time
 * @param inFlight rows in status {@code IN_FLIGHT} (claimed, lease not yet released)
 * @param oldestUnpublishedAgeSeconds seconds since the oldest unpublished row ({@code PENDING} or
 *     {@code IN_FLIGHT}) was created, 0 when every row is published. Measured from {@code
 *     created_at}, which never moves: a failed publish pushes {@code available_at} forward by its
 *     backoff, so an age from {@code available_at} reset during a broker outage (remediation step
 *     R5.4b, finding F4)
 * @param delayed rows in status {@code PENDING} that are not due yet ({@code available_at} in the
 *     future): rows waiting out a publish backoff, part of {@code pending} (R9.2-GD2-DRAIN)
 */
public record BacklogSample(
    long pending, long inFlight, double oldestUnpublishedAgeSeconds, long delayed) {}
