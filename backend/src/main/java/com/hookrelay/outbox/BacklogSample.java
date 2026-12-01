package com.hookrelay.outbox;

/**
 * One sample of the outbox backlog. The counts saturate: {@link OutboxStore#BACKLOG_COUNT_CAP} + 1
 * means "more than the cap".
 *
 * @param pending rows in status {@code PENDING}, due or waiting for their retry time
 * @param inFlight rows in status {@code IN_FLIGHT} (claimed, lease not yet released)
 * @param oldestPendingAgeSeconds seconds since the earliest {@code available_at} of a PENDING row
 *     (how long the oldest due row has waited), 0 when no PENDING row is due
 */
public record BacklogSample(long pending, long inFlight, double oldestPendingAgeSeconds) {}
