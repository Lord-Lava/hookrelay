package com.hookrelay.common.metrics;

import java.util.Set;

/**
 * The metrics catalogue (remediation step R6.1, ADR-022; documented in {@code
 * docs/observability.md}): every {@code hookrelay.*} meter name, the tag keys those meters may
 * carry, and the normalisers that keep tag values bounded by construction.
 *
 * <p>Tag policy. A {@code hookrelay.*} meter carries only the keys in {@link #TAG_KEYS}, and each
 * value comes from a closed set: an enum constant, a fixed code, or the output of {@link
 * #statusClass(int)} or {@link #errorCode(String)}. Tenant, project, endpoint, event and delivery
 * identifiers, URLs, hosts and exception messages are never tag values (AGENTS.md 7.5 and 14).
 * {@code MetricsConfiguration} adds per-meter backstops that deny any meter beyond the bound of its
 * key.
 *
 * <p>Error codes. {@link #ERROR_CODES} is the single bounded vocabulary of the {@code error_code}
 * and {@code reason} tags that carry delivery error codes (ruling X-04): the codes the transport,
 * the worker and the store write. A step that introduces a code adds it here and to {@code
 * docs/observability.md} in the same change; {@code HookRelayMetersTest} pins the set against the
 * code constants. An unknown code is reported as {@value #OTHER}, a missing one as {@value #NONE}.
 */
public final class HookRelayMeters {

  // ==================== INGESTION AND ADMISSION ====================

  /** Counter, {@code outcome} = created, duplicate, conflict. */
  public static final String EVENTS_INGESTED = "hookrelay.events.ingested";

  /** Counter, {@code outcome} = authenticated, unauthenticated, rate_limited, unavailable. */
  public static final String AUTH_REQUESTS = "hookrelay.auth.requests";

  /** Counter, no tags: failed best-effort writes of {@code api_keys.last_used_at} (R5.3). */
  public static final String AUTH_LAST_USED_WRITE_FAILURES =
      "hookrelay.auth.last_used_write_failures";

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.2) ====================

  /**
   * Counter, {@code outcome} = authenticated, unauthenticated, email_unverified, forbidden and
   * not_found (step A.3; A.8 adds rate_limited).
   */
  public static final String CONSOLE_REQUESTS = "hookrelay.console.requests";

  /** Counter, no tags: JWKS retrievals from the identity provider that failed. */
  public static final String CONSOLE_JWKS_FETCH_FAILURES = "hookrelay.console.jwks_fetch_failures";

  /**
   * Counter, no tags: unknown-{@code kid} console requests refused because the JWKS refetch did not
   * answer within {@code jwks-unknown-kid-wait} (finding R9.1-D3).
   */
  public static final String CONSOLE_JWKS_UNKNOWN_KID_WAIT_EXPIRIES =
      "hookrelay.console.jwks_unknown_kid_wait_expiries";

  /**
   * Counter, {@code outcome} = success, not_found, failure: Keycloak Admin REST API requests of
   * account deletion (step A.7).
   */
  public static final String CONSOLE_KEYCLOAK_ADMIN_REQUESTS =
      "hookrelay.console.keycloak_admin_requests";

  /**
   * Counter, no tags: an account deletion still pending after seven days whose retry failed again,
   * at most once per day per user (step A.7; alert in A.9).
   */
  public static final String CONSOLE_OFFBOARDING_STUCK = "hookrelay.console.offboarding_stuck";

  // ==================== OUTBOX ====================

  /** Gauge, {@code status} = PENDING, IN_FLIGHT; saturating counts (R5.1a). */
  public static final String OUTBOX_BACKLOG = "hookrelay.outbox.backlog";

  /**
   * Gauge, no tags: PENDING rows not due yet, waiting out a publish backoff; saturating counts
   * (R9.2-GD2-DRAIN).
   */
  public static final String OUTBOX_BACKLOG_DELAYED = "hookrelay.outbox.backlog.delayed";

  /** Gauge, seconds since the oldest unpublished row was created (R5.4b, maintainer-approved). */
  public static final String OUTBOX_OLDEST_UNPUBLISHED_AGE =
      "hookrelay.outbox.oldest_unpublished_age_seconds";

  /** Counter, no tags: rows confirmed by the broker and marked published. */
  public static final String OUTBOX_PUBLISHED = "hookrelay.outbox.published";

  /** Counter, {@code reason} = a {@code PublishFailure} code. */
  public static final String OUTBOX_PUBLISH_FAILURES = "hookrelay.outbox.publish_failures";

  /** Timer, no tags: send, confirm wait and mark of one batch. */
  public static final String OUTBOX_BATCH = "hookrelay.outbox.batch";

  // ==================== FAN-OUT ====================

  /** Counter, {@code outcome} = a fan-out outcome (created, duplicate, rejected, ...). */
  public static final String FANOUT_MESSAGES = "hookrelay.fanout.messages";

  /** Counter, {@code reason} = a {@code FanoutRejection.Reason} (R5.5). */
  public static final String FANOUT_REJECTIONS = "hookrelay.fanout.rejections";

  /** Gauge 0/1: the fan-out listener container is paused after an infrastructure failure. */
  public static final String FANOUT_PAUSED = "hookrelay.fanout.paused";

  /** Distribution summary, no tags: recipients of each committed fan-out. */
  public static final String FANOUT_RECIPIENTS = "hookrelay.fanout.recipients";

  // ==================== SCHEDULED LOOPS ====================

  /** Timer, {@code loop}: one tick of a scheduled loop. */
  public static final String SCHEDULER_LOOP_DURATION = "hookrelay.scheduler.loop.duration";

  /** Counter, {@code loop}: ticks that hit a failure (logged and absorbed, or propagated). */
  public static final String SCHEDULER_LOOP_FAILURES = "hookrelay.scheduler.loop.failures";

  /**
   * Gauge (epoch seconds, base unit seconds), {@code loop}: end of the last tick without failure.
   */
  public static final String SCHEDULER_LOOP_LAST_SUCCESS = "hookrelay.scheduler.loop.last_success";

  // ==================== DISPATCH AND DELIVERY ====================

  /** Counter, no tags: deliveries claimed by this instance. */
  public static final String DISPATCHER_CLAIMED = "hookrelay.dispatcher.claimed";

  /** Counter, {@code reason} = WORKER_SATURATED: claims the worker pool refused. */
  public static final String DISPATCHER_REJECTIONS = "hookrelay.dispatcher.rejections";

  /** Counter, {@code outcome}, {@code status_class}, {@code error_code}: attempts made. */
  public static final String DELIVERY_ATTEMPTS = "hookrelay.delivery.attempts";

  /**
   * Timer (SLO buckets), no tags: from the claim's commit to the commit of the attempt's start, the
   * dispatch part of an endpoint's lane cycle (R9.2-GD2-ISOLATION).
   */
  public static final String DELIVERY_CLAIM_TO_START = "hookrelay.delivery.claim_to_start";

  /** Timer (histogram), {@code outcome}: an attempt's time to response headers or failure. */
  public static final String DELIVERY_ATTEMPT_DURATION = "hookrelay.delivery.attempt.duration";

  /** Counter, {@code status} = DELIVERED, DEAD_LETTERED, CANCELLED; {@code reason}. */
  public static final String DELIVERY_TERMINAL = "hookrelay.delivery.terminal";

  /** Counter, {@code error_code}: attempts whose delivery was rescheduled for a retry. */
  public static final String DELIVERY_RETRIES = "hookrelay.delivery.retries";

  /** Counter, {@code operation}: worker transitions the store refused (stale lease or fence). */
  public static final String DELIVERY_FENCED = "hookrelay.delivery.fenced";

  /** Counter, no tags: expired leases recovered by the lease-recovery loop. */
  public static final String DELIVERY_LEASES_RECOVERED = "hookrelay.delivery.leases.recovered";

  /**
   * Counter, {@code reason} = SIGNING_UNAVAILABLE, FANOUT_BODY_MISSING, PREFLIGHT_FAILED (R1.5).
   */
  public static final String DELIVERY_PREFLIGHT_FAILURES = "hookrelay.delivery.preflight_failures";

  /** Counter, no tags: claims handed back because too little of the lease was left (PR #26). */
  public static final String DELIVERY_LEASE_BUDGET_EXHAUSTED =
      "hookrelay.delivery.lease_budget_exhausted";

  // ==================== DELIVERY QUEUE (SAMPLED) ====================

  /** Gauge: PENDING and RETRY_SCHEDULED deliveries (saturating). */
  public static final String DELIVERY_QUEUED = "hookrelay.delivery.queued";

  /** Gauge: queued deliveries whose next attempt is due (saturating). */
  public static final String DELIVERY_DUE = "hookrelay.delivery.due";

  /** Gauge: IN_PROGRESS deliveries (saturating). */
  public static final String DELIVERY_IN_PROGRESS = "hookrelay.delivery.in_progress";

  /** Gauge: DEAD_LETTERED deliveries (saturating). */
  public static final String DELIVERY_DEAD_LETTERED = "hookrelay.delivery.dead_lettered";

  /** Gauge: seconds the oldest due delivery has waited past its due time (0 when none is due). */
  public static final String DELIVERY_DUE_OLDEST_AGE = "hookrelay.delivery.due.oldest.age.seconds";

  /** Gauge: seconds since the oldest dead letter became terminal (0 when there is none). */
  public static final String DELIVERY_DEAD_LETTERED_OLDEST_AGE =
      "hookrelay.delivery.dead_lettered.oldest.age.seconds";

  /** Counter, no tags: queue samples that failed. */
  public static final String METRICS_SAMPLER_FAILURES = "hookrelay.metrics.sampler.failures";

  /** Gauge (epoch seconds, base unit seconds): the database time of the last successful sample. */
  public static final String METRICS_SAMPLER_LAST_SUCCESS =
      "hookrelay.metrics.sampler.last_success";

  // ==================== BROKER AND RETENTION ====================

  /** Gauge 0/1: the application's RabbitMQ connection is open. */
  public static final String BROKER_CONNECTED = "hookrelay.broker.connected";

  /** Counter, {@code table}: rows the retention job deleted (R5.2). */
  public static final String RETENTION_DELETED = "hookrelay.retention.deleted";

  /** Counter, {@code reason}: rows past their age that the retention job kept (R5.2). */
  public static final String RETENTION_BLOCKED = "hookrelay.retention.blocked";

  /** Timer, no tags: one retention run (R5.2). */
  public static final String RETENTION_RUN = "hookrelay.retention.run";

  // ==================== TRANSACTIONAL EMAIL (docs/EMAIL_PLAN.md Section 13.1) ====================

  /**
   * Counter, {@code kind} = an {@code EmailKind} in lower case, {@code outcome} = enqueued, sent,
   * retried, failed, cancelled, suppressed, enqueue_failed, {@code reason} = a cancel, failure or
   * suppression reason in lower case, or none.
   */
  public static final String EMAIL_MESSAGES = "hookrelay.email.messages";

  /**
   * Counter, {@code outcome} = accepted, rate_limited, quota_exceeded, auth_failure, rejected,
   * idempotency_conflict, concurrent_request, server_error, connection_error, timeout.
   */
  public static final String EMAIL_PROVIDER_REQUESTS = "hookrelay.email.provider.requests";

  /** Timer, no tags: one provider request. */
  public static final String EMAIL_PROVIDER_DURATION = "hookrelay.email.provider.duration";

  /** Gauge, {@code status} = pending (due), retry_scheduled, sending; saturating. */
  public static final String EMAIL_QUEUE_DEPTH = "hookrelay.email.queue.depth";

  /** Gauge, no tags: seconds since the oldest due waiting message became due. */
  public static final String EMAIL_QUEUE_OLDEST_DUE_AGE =
      "hookrelay.email.queue.oldest_due_age_seconds";

  /** Gauge 0/1, {@code reason} = auth, quota: this instance's hold of that type is active. */
  public static final String EMAIL_HOLD = "hookrelay.email.hold";

  /** Gauge, no tags: budget left in the current UTC day (absent while the window is off). */
  public static final String EMAIL_BUDGET_DAILY_REMAINING =
      "hookrelay.email.budget.daily_remaining";

  /** Gauge, no tags: budget left in the rolling 31-day window (absent while the window is off). */
  public static final String EMAIL_BUDGET_MONTHLY_REMAINING =
      "hookrelay.email.budget.monthly_remaining";

  /** Counter, no tags: an outcome dropped because the message's lease was lost. */
  public static final String EMAIL_FENCED = "hookrelay.email.fenced";

  /** Every {@code hookrelay.*} meter name of the catalogue. */
  public static final Set<String> METER_NAMES =
      Set.of(
          EVENTS_INGESTED,
          AUTH_REQUESTS,
          AUTH_LAST_USED_WRITE_FAILURES,
          CONSOLE_REQUESTS,
          CONSOLE_JWKS_FETCH_FAILURES,
          CONSOLE_JWKS_UNKNOWN_KID_WAIT_EXPIRIES,
          CONSOLE_KEYCLOAK_ADMIN_REQUESTS,
          CONSOLE_OFFBOARDING_STUCK,
          OUTBOX_BACKLOG,
          OUTBOX_BACKLOG_DELAYED,
          OUTBOX_OLDEST_UNPUBLISHED_AGE,
          OUTBOX_PUBLISHED,
          OUTBOX_PUBLISH_FAILURES,
          OUTBOX_BATCH,
          FANOUT_MESSAGES,
          FANOUT_REJECTIONS,
          FANOUT_PAUSED,
          FANOUT_RECIPIENTS,
          SCHEDULER_LOOP_DURATION,
          SCHEDULER_LOOP_FAILURES,
          SCHEDULER_LOOP_LAST_SUCCESS,
          DISPATCHER_CLAIMED,
          DISPATCHER_REJECTIONS,
          DELIVERY_ATTEMPTS,
          DELIVERY_CLAIM_TO_START,
          DELIVERY_ATTEMPT_DURATION,
          DELIVERY_TERMINAL,
          DELIVERY_RETRIES,
          DELIVERY_FENCED,
          DELIVERY_LEASES_RECOVERED,
          DELIVERY_PREFLIGHT_FAILURES,
          DELIVERY_LEASE_BUDGET_EXHAUSTED,
          DELIVERY_QUEUED,
          DELIVERY_DUE,
          DELIVERY_IN_PROGRESS,
          DELIVERY_DEAD_LETTERED,
          DELIVERY_DUE_OLDEST_AGE,
          DELIVERY_DEAD_LETTERED_OLDEST_AGE,
          METRICS_SAMPLER_FAILURES,
          METRICS_SAMPLER_LAST_SUCCESS,
          BROKER_CONNECTED,
          RETENTION_DELETED,
          RETENTION_BLOCKED,
          RETENTION_RUN,
          EMAIL_MESSAGES,
          EMAIL_PROVIDER_REQUESTS,
          EMAIL_PROVIDER_DURATION,
          EMAIL_QUEUE_DEPTH,
          EMAIL_QUEUE_OLDEST_DUE_AGE,
          EMAIL_HOLD,
          EMAIL_BUDGET_DAILY_REMAINING,
          EMAIL_BUDGET_MONTHLY_REMAINING,
          EMAIL_FENCED);

  // ==================== TAG KEYS ====================

  public static final String OUTCOME = "outcome";
  public static final String STATUS_CLASS = "status_class";
  public static final String ERROR_CODE = "error_code";
  public static final String REASON = "reason";
  public static final String LOOP = "loop";
  public static final String STATUS = "status";
  public static final String OPERATION = "operation";
  public static final String TABLE = "table";

  /** The email kind of {@value #EMAIL_MESSAGES} (11 values, {@code docs/EMAIL_PLAN.md} 13.1). */
  public static final String KIND = "kind";

  /** The common tag every meter carries ({@code management.metrics.tags.application}). */
  public static final String APPLICATION = "application";

  /** The only tag keys a {@code hookrelay.*} meter may carry. */
  public static final Set<String> TAG_KEYS =
      Set.of(
          OUTCOME,
          STATUS_CLASS,
          ERROR_CODE,
          REASON,
          LOOP,
          STATUS,
          OPERATION,
          TABLE,
          KIND,
          APPLICATION);

  // ==================== TAG VALUES ====================

  /** A tag value for "not applicable": no error code, no HTTP status, no reason. */
  public static final String NONE = "none";

  /** A tag value for a code outside the bounded vocabulary. */
  public static final String OTHER = "other";

  /** {@code loop} of {@code OutboxPublisher.scheduledPublish}. */
  public static final String LOOP_OUTBOX = "outbox";

  /** {@code loop} of {@code DeliveryDispatcher.dispatchRound} (the claim, not its wait). */
  public static final String LOOP_DISPATCH = "dispatch";

  /** {@code loop} of {@code DeliveryDispatcher.recoverExpiredLeases} (with reconciliation). */
  public static final String LOOP_LEASE_RECOVERY = "lease_recovery";

  /** {@code loop} of {@code DeliveryDispatcher.expireHorizon}. */
  public static final String LOOP_HORIZON_EXPIRY = "horizon_expiry";

  /** {@code loop} of {@code EmailDispatchJob.scheduledTick} ({@code docs/EMAIL_PLAN.md} 7.2). */
  public static final String LOOP_EMAIL = "email";

  /** {@code operation} of a fenced {@code DeliveryStore.startAttempt}. */
  public static final String OPERATION_START_ATTEMPT = "start_attempt";

  /** {@code operation} of a fenced {@code DeliveryStore.finishAttempt}. */
  public static final String OPERATION_FINISH_ATTEMPT = "finish_attempt";

  /** {@code operation} of a fenced {@code DeliveryStore.releasePreflightFailure}. */
  public static final String OPERATION_RELEASE_PREFLIGHT = "release_preflight";

  /** The {@code name} tag of the delivery worker pool's {@code executor.*} meters. */
  public static final String DELIVERY_WORKER_EXECUTOR = "delivery-worker";

  /** The {@code httpclient} tag of the webhook transport's connection-pool meters. */
  public static final String WEBHOOK_HTTP_CLIENT = "webhook";

  /**
   * The bounded vocabulary of delivery error codes (ruling X-04): transport categories, HTTP status
   * codes, preflight codes and the delivery engine's own reason codes.
   */
  public static final Set<String> ERROR_CODES =
      Set.of(
          // Transport categories (R1.2, R2.2) and response handling
          "TRANSPORT_FAILURE",
          "TLS_FAILURE",
          "SSRF_REJECTED",
          "TIMEOUT",
          "DNS_FAILURE",
          "DNS_TIMEOUT",
          "DNS_INTERRUPTED",
          "DNS_CAPACITY_UNAVAILABLE",
          "RESPONSE_READ_FAILED",
          "TOTAL_DEADLINE_EXCEEDED",
          // HTTP responses (R1.2)
          "HTTP_3XX",
          "HTTP_4XX",
          "HTTP_408",
          "HTTP_429",
          "HTTP_5XX",
          // Preflight (R1.5)
          "SIGNING_UNAVAILABLE",
          "FANOUT_BODY_MISSING",
          "PREFLIGHT_FAILED",
          // Delivery engine reasons (R3.1, R3.3, R4.1, PR #26)
          "RETRY_EXHAUSTED",
          "RETRY_HORIZON_EXPIRED",
          "LEASE_EXPIRED",
          "LEASE_BUDGET_EXHAUSTED",
          "ENDPOINT_DISABLED_HORIZON_EXPIRED",
          "ENDPOINT_DELETED",
          "WORKER_SATURATED",
          // Fan-out (pre-existing on main at 6c31087)
          "INVARIANT_FAILURE",
          "FANOUT_CONTAINER_FAILURE");

  private HookRelayMeters() {}

  /**
   * The bounded class of an HTTP status: {@code 1xx} to {@code 5xx}, or {@value #NONE} when no
   * response arrived ({@code 0}) or the value is not an HTTP status.
   */
  public static String statusClass(int httpStatus) {
    if (httpStatus < 100 || httpStatus > 599) {
      return NONE;
    }
    return (httpStatus / 100) + "xx";
  }

  /**
   * The bounded tag value of a delivery error code: the code itself when it is in {@link
   * #ERROR_CODES}, {@value #NONE} for {@code null}, {@value #OTHER} for anything else.
   */
  public static String errorCode(String code) {
    if (code == null) {
      return NONE;
    }
    return ERROR_CODES.contains(code) ? code : OTHER;
  }
}
