package com.hookrelay.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outbox publisher settings ({@code hookrelay.outbox.*}, ADR-021). A null value takes the default
 * shown; an invalid value or an unknown key under the prefix fails startup.
 *
 * @param enabled whether the publisher bean exists (default {@code true}); read by the bean's
 *     condition, bound here so the key is validated with the others
 * @param schedulingEnabled whether the scheduled loop polls (default {@code true}); tests that call
 *     {@link OutboxPublisher#publishPendingMessages()} directly turn it off
 * @param pollInterval pause between two scheduled rounds (default 1 s); a plain number is
 *     milliseconds; positive and at most about 292 years (a {@code long} nanosecond count)
 * @param batchSize rows one claim leases and one batch publishes (default 25), 1 to {@value
 *     OutboxStore#MAX_BATCH}
 * @param maxBatchesPerPoll most batches one poll publishes while every batch comes back full
 *     (default 20), 1 to 100; one poll therefore handles at most {@code batchSize x
 *     maxBatchesPerPoll} rows
 * @param maxImmediatePolls most polls a scheduled round starts at once after a saturated poll,
 *     instead of resting {@code pollInterval} (default 4), 0 to {@value #MAX_IMMEDIATE_POLLS}; a
 *     poll is saturated when it published {@code maxBatchesPerPoll} full batches without a single
 *     failure, and a saturated poll that took {@code pollInterval} or longer ends the round anyway.
 *     One round therefore publishes at most {@code batchSize x maxBatchesPerPoll x (1 +
 *     maxImmediatePolls)} rows (2,500 with the defaults) before the pause; 0 restores the fixed
 *     cadence of one poll per {@code pollInterval} (remediation step R5.4b, finding F1)
 * @param leaseSeconds lease of a claimed row (default 30), at most 3600; must exceed {@code
 *     confirmTimeoutSeconds + 5} so a batch always ends within its lease
 * @param confirmTimeoutSeconds the one deadline a batch waits for all its publisher confirms
 *     (default 5), 1 to 300
 * @param maxPublishBackoffSeconds cap of the exponential retry delay of a row the broker answered
 *     with a failure, or whose own send threw (default 60), 1 to 3600; a row that never reached the
 *     broker (no channel, or an earlier send of its batch failed) is due again at once
 * @param metricsSampleInterval least time between two backlog samples (default 10 s); a sample runs
 *     at the end of a poll, on the publisher's thread; positive and at most about 292 years
 */
@ConfigurationProperties(prefix = "hookrelay.outbox", ignoreUnknownFields = false)
public record OutboxProperties(
    Boolean enabled,
    Boolean schedulingEnabled,
    Duration pollInterval,
    Integer batchSize,
    Integer maxBatchesPerPoll,
    Integer maxImmediatePolls,
    Integer leaseSeconds,
    Integer confirmTimeoutSeconds,
    Integer maxPublishBackoffSeconds,
    Duration metricsSampleInterval) {

  /** Margin between the confirm deadline and the lease for claiming, sending and marking. */
  public static final int LEASE_MARGIN_SECONDS = 5;

  private static final int MAX_BATCHES_PER_POLL = 100;

  /** Whole days that always fit a {@code long} nanosecond count (about 292 years). */
  static final long MAX_INTERVAL_DAYS = Duration.ofNanos(Long.MAX_VALUE).toDays();

  /** Upper bound of {@code max-immediate-polls}. */
  public static final int MAX_IMMEDIATE_POLLS = 100;

  public OutboxProperties {
    enabled = enabled == null || enabled;
    schedulingEnabled = schedulingEnabled == null || schedulingEnabled;
    pollInterval = pollInterval == null ? Duration.ofSeconds(1) : pollInterval;
    batchSize = batchSize == null ? 25 : batchSize;
    maxBatchesPerPoll = maxBatchesPerPoll == null ? 20 : maxBatchesPerPoll;
    maxImmediatePolls = maxImmediatePolls == null ? 4 : maxImmediatePolls;
    leaseSeconds = leaseSeconds == null ? 30 : leaseSeconds;
    confirmTimeoutSeconds = confirmTimeoutSeconds == null ? 5 : confirmTimeoutSeconds;
    maxPublishBackoffSeconds = maxPublishBackoffSeconds == null ? 60 : maxPublishBackoffSeconds;
    metricsSampleInterval =
        metricsSampleInterval == null ? Duration.ofSeconds(10) : metricsSampleInterval;

    if (!isPositive(pollInterval) || !isPositive(metricsSampleInterval)) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.poll-interval and metrics-sample-interval must be positive");
    }
    requireNanosecondRange(pollInterval, "poll-interval");
    requireNanosecondRange(metricsSampleInterval, "metrics-sample-interval");
    if (batchSize < 1 || batchSize > OutboxStore.MAX_BATCH) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.batch-size must be from 1 to " + OutboxStore.MAX_BATCH);
    }
    if (maxBatchesPerPoll < 1 || maxBatchesPerPoll > MAX_BATCHES_PER_POLL) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.max-batches-per-poll must be from 1 to " + MAX_BATCHES_PER_POLL);
    }
    if (maxImmediatePolls < 0 || maxImmediatePolls > MAX_IMMEDIATE_POLLS) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.max-immediate-polls must be from 0 to " + MAX_IMMEDIATE_POLLS);
    }
    if (confirmTimeoutSeconds < 1 || confirmTimeoutSeconds > 300) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.confirm-timeout-seconds must be from 1 to 300");
    }
    if (leaseSeconds > 3600 || confirmTimeoutSeconds + LEASE_MARGIN_SECONDS >= leaseSeconds) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.lease-seconds must be at most 3600 and greater than"
              + " confirm-timeout-seconds + "
              + LEASE_MARGIN_SECONDS
              + ", so that a batch always ends within its lease");
    }
    if (maxPublishBackoffSeconds < 1 || maxPublishBackoffSeconds > 3600) {
      throw new IllegalArgumentException(
          "hookrelay.outbox.max-publish-backoff-seconds must be from 1 to 3600");
    }
  }

  /** The defaults of every setting. */
  public static OutboxProperties defaults() {
    return new OutboxProperties(null, null, null, null, null, null, null, null, null, null);
  }

  /**
   * The publisher measures both intervals in {@code long} nanoseconds, which hold about 292 years;
   * a longer value (for example {@code 365000d}) would make every round, or every poll after a
   * sample, throw instead of failing startup.
   */
  private static void requireNanosecondRange(Duration interval, String key) {
    try {
      interval.toNanos();
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException(
          "hookrelay.outbox." + key + " must be at most " + MAX_INTERVAL_DAYS + " days", overflow);
    }
  }

  private static boolean isPositive(Duration duration) {
    return !duration.isNegative() && !duration.isZero();
  }
}
