package com.hookrelay.delivery.application;

import com.hookrelay.delivery.repository.DeliveryStore;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Delivery dispatcher settings ({@code hookrelay.delivery.dispatcher.*}); a null or non-positive
 * value takes the default shown. An unknown key under the prefix fails startup, so a removed
 * setting cannot be left in place silently.
 *
 * <p>Per-endpoint concurrency is not configurable: the claim allows exactly one attempt in flight
 * per endpoint fleet-wide (ADR-017). {@code max-concurrent-per-endpoint} and {@code
 * rate-per-endpoint-per-second} were removed in remediation step R3.2.
 *
 * @param enabled operator switch for outbound delivery (default {@code false})
 * @param pollingInterval delay between two polls for due deliveries (default 250 ms)
 * @param maxConcurrentClaims size of the delivery worker pool and the most attempts this instance
 *     runs at once (default 16, at most 1000)
 * @param leaseDuration lease of a claimed delivery (default 60 s); an attempt must end well within
 *     it ({@code DeliveryTimingInvariants})
 * @param recoveryInterval delay between two lease-recovery ticks and between two horizon-expiry
 *     ticks (default 5 s)
 * @param maxConcurrentPerProject attempts one project may have in flight on this instance, and the
 *     most deliveries of one project a single claim returns (default 4); approximate and per
 *     instance
 * @param ratePerProjectPerSecond attempt starts per project per second on this instance (default
 *     20); approximate and per instance
 * @param retryBaseSeconds unused; removed by remediation step R4.1 (default 10)
 * @param retryMaxSeconds unused; removed by remediation step R4.1 (default 3600)
 * @param cycleDeadline unused; removed by remediation step R4.1 (default 24 h)
 * @param instanceId lease owner written to claimed rows, {@code [A-Za-z0-9._:-]{1,80}}; when blank
 *     it defaults to {@code <hostname>-<pid>}, sanitized to that alphabet and length
 * @param housekeepingBatchSize rows one lease-recovery or horizon-expiry statement processes
 *     (default 500, at most 1000); a tick runs batches until one is short
 * @param maxBatchesPerTick most batches one lease-recovery or horizon-expiry tick runs (default 20,
 *     at most 100), so a tick handles at most {@code housekeepingBatchSize x maxBatchesPerTick}
 *     rows and the rest waits for the next tick
 */
@ConfigurationProperties(prefix = "hookrelay.delivery.dispatcher", ignoreUnknownFields = false)
public record DeliveryDispatcherProperties(
    Boolean enabled,
    Duration pollingInterval,
    int maxConcurrentClaims,
    Duration leaseDuration,
    Duration recoveryInterval,
    int maxConcurrentPerProject,
    int ratePerProjectPerSecond,
    int retryBaseSeconds,
    int retryMaxSeconds,
    Duration cycleDeadline,
    String instanceId,
    int housekeepingBatchSize,
    int maxBatchesPerTick) {

  /** The alphabet and length {@code DeliveryStore.claim} accepts for a lease owner. */
  static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");

  private static final int MAX_INSTANCE_ID_LENGTH = 80;

  private static final int MAX_BATCHES_PER_TICK = 100;

  public DeliveryDispatcherProperties {
    enabled = enabled == null ? false : enabled;
    pollingInterval = pollingInterval == null ? Duration.ofMillis(250) : pollingInterval;
    maxConcurrentClaims = maxConcurrentClaims <= 0 ? 16 : maxConcurrentClaims;
    leaseDuration = leaseDuration == null ? Duration.ofSeconds(60) : leaseDuration;
    recoveryInterval = recoveryInterval == null ? Duration.ofSeconds(5) : recoveryInterval;
    maxConcurrentPerProject = maxConcurrentPerProject <= 0 ? 4 : maxConcurrentPerProject;
    ratePerProjectPerSecond = ratePerProjectPerSecond <= 0 ? 20 : ratePerProjectPerSecond;
    retryBaseSeconds = retryBaseSeconds <= 0 ? 10 : retryBaseSeconds;
    retryMaxSeconds = retryMaxSeconds <= 0 ? 3600 : retryMaxSeconds;
    cycleDeadline = cycleDeadline == null ? Duration.ofHours(24) : cycleDeadline;
    instanceId = instanceId == null || instanceId.isBlank() ? defaultInstanceId() : instanceId;
    housekeepingBatchSize = housekeepingBatchSize <= 0 ? 500 : housekeepingBatchSize;
    maxBatchesPerTick = maxBatchesPerTick <= 0 ? 20 : maxBatchesPerTick;

    if (pollingInterval.isNegative()
        || pollingInterval.isZero()
        || leaseDuration.isNegative()
        || leaseDuration.isZero()
        || recoveryInterval.isNegative()
        || recoveryInterval.isZero()) {
      throw new IllegalArgumentException("Invalid dispatcher timing configuration");
    }
    if (maxConcurrentClaims < 1
        || maxConcurrentClaims > 1000
        || maxConcurrentPerProject < 1
        || maxConcurrentPerProject > 100) {
      throw new IllegalArgumentException("Invalid concurrency limits");
    }
    if (ratePerProjectPerSecond < 1 || ratePerProjectPerSecond > 100000) {
      throw new IllegalArgumentException("Invalid rate limits");
    }
    if (retryBaseSeconds < 1
        || retryBaseSeconds > 3600
        || retryMaxSeconds < retryBaseSeconds
        || retryMaxSeconds > 86400) {
      throw new IllegalArgumentException("Invalid retry configuration");
    }
    if (cycleDeadline.isNegative() || cycleDeadline.isZero()) {
      throw new IllegalArgumentException("Cycle deadline must be positive");
    }
    if (housekeepingBatchSize > DeliveryStore.MAX_HOUSEKEEPING_BATCH
        || maxBatchesPerTick > MAX_BATCHES_PER_TICK) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.dispatcher.housekeeping-batch-size must be at most "
              + DeliveryStore.MAX_HOUSEKEEPING_BATCH
              + " and max-batches-per-tick at most "
              + MAX_BATCHES_PER_TICK);
    }
    if (!INSTANCE_ID.matcher(instanceId).matches()) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.dispatcher.instance-id must match [A-Za-z0-9._:-]{1,80}");
    }
  }

  /**
   * {@code <hostname>-<pid>}: the host name from {@code HOSTNAME} (set in containers) or the local
   * host lookup, with every character outside {@code [A-Za-z0-9._:-]} replaced by {@code -} and
   * shortened so that the result fits 80 characters.
   */
  static String defaultInstanceId() {
    String pidSuffix = "-" + ProcessHandle.current().pid();
    String host = sanitize(hostName());
    int room = MAX_INSTANCE_ID_LENGTH - pidSuffix.length();
    return (host.length() > room ? host.substring(0, room) : host) + pidSuffix;
  }

  private static String hostName() {
    String fromEnvironment = System.getenv("HOSTNAME");
    if (fromEnvironment != null && !fromEnvironment.isBlank()) {
      return fromEnvironment;
    }
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "unknown-host";
    }
  }

  private static String sanitize(String host) {
    String sanitized = host.replaceAll("[^A-Za-z0-9._:-]", "-");
    return sanitized.isEmpty() ? "unknown-host" : sanitized;
  }
}
