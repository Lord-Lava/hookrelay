package com.hookrelay.retention;

import com.hookrelay.delivery.repository.DeliveryStore;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Retention job settings ({@code hookrelay.retention.*}; ADR-021 addendum, ADR-013 amendment). A
 * null value takes the default shown; an invalid value or an unknown key under the prefix fails
 * startup, also when the job is disabled. Every age was approved by the maintainer as proposed on
 * 2026-12-02; a backup (R8.5) must exist before the job runs anywhere with customer data. The ages
 * are applied in whole seconds, rounded up, so a fractional age never deletes a row early.
 *
 * @param enabled whether the job runs (default {@code false}); read by the job bean's condition,
 *     bound here so the key is validated with the others
 * @param interval pause between the end of one run and the start of the next (default 10 min)
 * @param initialDelay delay of the first run after startup (default 2 min), at least zero
 * @param batchSize most rows one selection statement handles (default 500), 1 to {@value
 *     #MAX_BATCH_SIZE}; the event rule takes at most {@value RetentionStore#MAX_EVENTS_PER_BATCH}
 *     events of it per transaction
 * @param maxBatchesPerRun most batches each rule runs per run (default 100), 1 to {@value
 *     #MAX_BATCHES_PER_RUN}; a rule stops earlier when a batch was not full
 * @param eventRetention age after which an event and its deliveries, cycles, attempts, fan-out and
 *     outbox row are deleted (default 30 days); never shorter than {@link
 *     DeliveryStore#EVENT_RETENTION}, the cap of every cycle deadline, so no event with a deadline
 *     still ahead is deleted
 * @param outboxPublishedAge age after publication from which a PUBLISHED outbox row whose event has
 *     a fan-out is deleted (default 24 h, decision D-10), at least {@value
 *     #MIN_OUTBOX_PUBLISHED_AGE_HOURS} h
 * @param deletedRowAge age after soft deletion from which a subscription, or an endpoint that no
 *     delivery or audit row references, is deleted (default 30 days); at least {@value
 *     #MIN_DELETED_ROW_AGE_DAYS} days, the window in which the deleted-endpoint sweep reads {@code
 *     endpoints.deleted_at} (ADR-019)
 * @param auditAge age from which {@code endpoint_audit_events} and {@code
 *     delivery_replay_audit_events} rows are deleted (default 90 days), positive; an event whose
 *     deliveries have a younger replay-audit row is kept (ruling X-14)
 * @param fanoutRejectionAge age from which {@code fanout_rejections} rows, the durable records of
 *     rejected fan-out notifications, are deleted (default 30 days, the event retention), positive
 *     (remediation step R5.5)
 * @param organizationAuditAge age from which {@code organization_audit_events} rows are deleted
 *     (default 400 days, approved 2026-12-05), at least {@value #MIN_ORGANIZATION_AUDIT_AGE_DAYS}
 *     days (step A.3 of {@code docs/AUTH_PLAN.md}, ADR-031)
 * @param emailMessageAge age after reaching a terminal state from which an {@code email_messages}
 *     row is deleted (default 30 days, approved 2026-12-12; rule R11 of {@code docs/EMAIL_PLAN.md}
 *     Section 14.1), at least {@value #MIN_EMAIL_MESSAGE_AGE_DAYS} days; the content was wiped at
 *     the terminal transition, so only delivery metadata ages out
 */
@ConfigurationProperties(prefix = "hookrelay.retention", ignoreUnknownFields = false)
public record RetentionProperties(
    Boolean enabled,
    Duration interval,
    Duration initialDelay,
    Integer batchSize,
    Integer maxBatchesPerRun,
    Duration eventRetention,
    Duration outboxPublishedAge,
    Duration deletedRowAge,
    Duration auditAge,
    Duration fanoutRejectionAge,
    Duration organizationAuditAge,
    Duration emailMessageAge) {

  /** Largest {@code batch-size}. */
  public static final int MAX_BATCH_SIZE = 1000;

  /** Largest {@code max-batches-per-run}. */
  public static final int MAX_BATCHES_PER_RUN = 1000;

  /** Shortest {@code outbox-published-age}, in hours. */
  public static final int MIN_OUTBOX_PUBLISHED_AGE_HOURS = 1;

  /** Shortest {@code deleted-row-age}, in days. */
  public static final int MIN_DELETED_ROW_AGE_DAYS = 7;

  /** Shortest {@code organization-audit-age}, in days. */
  public static final int MIN_ORGANIZATION_AUDIT_AGE_DAYS = 90;

  /** Shortest {@code email-message-age}, in days. */
  public static final int MIN_EMAIL_MESSAGE_AGE_DAYS = 7;

  public RetentionProperties {
    enabled = enabled != null && enabled;
    interval = interval == null ? Duration.ofMinutes(10) : interval;
    initialDelay = initialDelay == null ? Duration.ofMinutes(2) : initialDelay;
    batchSize = batchSize == null ? 500 : batchSize;
    maxBatchesPerRun = maxBatchesPerRun == null ? 100 : maxBatchesPerRun;
    eventRetention = eventRetention == null ? Duration.ofDays(30) : eventRetention;
    outboxPublishedAge = outboxPublishedAge == null ? Duration.ofHours(24) : outboxPublishedAge;
    deletedRowAge = deletedRowAge == null ? Duration.ofDays(30) : deletedRowAge;
    auditAge = auditAge == null ? Duration.ofDays(90) : auditAge;
    fanoutRejectionAge = fanoutRejectionAge == null ? Duration.ofDays(30) : fanoutRejectionAge;
    organizationAuditAge =
        organizationAuditAge == null ? Duration.ofDays(400) : organizationAuditAge;
    emailMessageAge = emailMessageAge == null ? Duration.ofDays(30) : emailMessageAge;

    if (!isPositive(interval) || initialDelay.isNegative()) {
      throw new IllegalArgumentException(
          "hookrelay.retention.interval must be positive and initial-delay not negative");
    }
    if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
      throw new IllegalArgumentException(
          "hookrelay.retention.batch-size must be from 1 to " + MAX_BATCH_SIZE);
    }
    if (maxBatchesPerRun < 1 || maxBatchesPerRun > MAX_BATCHES_PER_RUN) {
      throw new IllegalArgumentException(
          "hookrelay.retention.max-batches-per-run must be from 1 to " + MAX_BATCHES_PER_RUN);
    }
    if (eventRetention.compareTo(DeliveryStore.EVENT_RETENTION) < 0) {
      throw new IllegalArgumentException(
          "hookrelay.retention.event-retention must be at least "
              + DeliveryStore.EVENT_RETENTION.toDays()
              + " days, the cap of every delivery cycle deadline");
    }
    if (outboxPublishedAge.compareTo(Duration.ofHours(MIN_OUTBOX_PUBLISHED_AGE_HOURS)) < 0) {
      throw new IllegalArgumentException(
          "hookrelay.retention.outbox-published-age must be at least "
              + MIN_OUTBOX_PUBLISHED_AGE_HOURS
              + " hour");
    }
    if (deletedRowAge.compareTo(Duration.ofDays(MIN_DELETED_ROW_AGE_DAYS)) < 0) {
      throw new IllegalArgumentException(
          "hookrelay.retention.deleted-row-age must be at least "
              + MIN_DELETED_ROW_AGE_DAYS
              + " days, the window of the deleted-endpoint sweep");
    }
    if (!isPositive(auditAge)) {
      throw new IllegalArgumentException("hookrelay.retention.audit-age must be positive");
    }
    if (!isPositive(fanoutRejectionAge)) {
      throw new IllegalArgumentException(
          "hookrelay.retention.fanout-rejection-age must be positive");
    }
    if (organizationAuditAge.compareTo(Duration.ofDays(MIN_ORGANIZATION_AUDIT_AGE_DAYS)) < 0) {
      throw new IllegalArgumentException(
          "hookrelay.retention.organization-audit-age must be at least "
              + MIN_ORGANIZATION_AUDIT_AGE_DAYS
              + " days");
    }
    if (emailMessageAge.compareTo(Duration.ofDays(MIN_EMAIL_MESSAGE_AGE_DAYS)) < 0) {
      throw new IllegalArgumentException(
          "hookrelay.retention.email-message-age must be at least "
              + MIN_EMAIL_MESSAGE_AGE_DAYS
              + " days");
    }
  }

  /** The defaults of every setting (the job disabled). */
  public static RetentionProperties defaults() {
    return new RetentionProperties(
        null, null, null, null, null, null, null, null, null, null, null, null);
  }

  private static boolean isPositive(Duration duration) {
    return !duration.isNegative() && !duration.isZero();
  }
}
