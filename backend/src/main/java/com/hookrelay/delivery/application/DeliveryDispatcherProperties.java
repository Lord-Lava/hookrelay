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
 * rate-per-endpoint-per-second} were removed in remediation step R3.2. The unused {@code
 * retry-base-seconds}, {@code retry-max-seconds} and {@code cycle-deadline} were removed in R4.1:
 * the retry policy is {@code hookrelay.delivery.retry} ({@link RetryPolicyProperties}).
 *
 * @param enabled operator switch for outbound delivery (default {@code false})
 * @param pollingInterval longest pause between two claims (default 250 ms): the dispatcher claims
 *     at least this often while nothing else wakes it, which is how due work that no finished
 *     attempt announces is found
 * @param maxConcurrentClaims size of the delivery worker pool and the most attempts this instance
 *     runs at once (default 16, at most 1000)
 * @param leaseDuration lease of a claimed delivery (default 60 s). Startup fails unless it is at
 *     least the attempt budget ({@code transport connect-timeout + handshake-timeout +
 *     total-timeout + 5 s}, 21 s by default) plus the preparation margin (the larger of 5 s and 4 x
 *     {@code spring.datasource.hikari.connection-timeout}, 8 s by default), 29 s with the defaults
 *     ({@code DeliveryTimingInvariants}). An attempt starts only while at least the attempt budget
 *     of its lease remains; otherwise the claim is handed back with {@code LEASE_BUDGET_EXHAUSTED},
 *     due again 5 s later, without an attempt
 * @param recoveryInterval delay between two lease-recovery ticks and between two horizon-expiry
 *     ticks (default 5 s)
 * @param maxConcurrentPerProject attempts one project may have in flight on this instance, and the
 *     most deliveries of one project a single claim returns (default 4); approximate and per
 *     instance
 * @param ratePerProjectPerSecond attempt starts per project per second on this instance (default
 *     20); approximate and per instance
 * @param instanceId lease owner written to claimed rows, {@code [A-Za-z0-9._:-]{1,80}}; when blank
 *     it defaults to {@code <hostname>-<pid>}, sanitized to that alphabet and length
 * @param housekeepingBatchSize rows one lease-recovery, horizon-expiry or endpoint-reconciliation
 *     statement processes (default 500, at most 1000); a tick runs batches until one is short
 * @param maxBatchesPerTick most batches one housekeeping job runs per tick (default 20, at most
 *     100), so a tick handles at most {@code housekeepingBatchSize x maxBatchesPerTick} rows per
 *     job and the rest waits for the next tick
 * @param minClaimInterval shortest pause between two claims (default 25 ms, or {@code
 *     pollingInterval} when that is shorter, so a polling interval below 25 ms that was valid
 *     before this setting existed still starts), positive and at most {@code pollingInterval}; an
 *     explicit value above {@code pollingInterval} fails startup: a worker that finishes an attempt
 *     ends the pause early, but not before this much time has passed since the previous claim, so
 *     the completions of that time coalesce into one claim of every free worker and an instance
 *     claims at most about once per {@code minClaimInterval} plus the claim's own duration. Equal
 *     to {@code pollingInterval} it turns the completion trigger off (remediation step R5.4b,
 *     finding F2)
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
    String instanceId,
    int housekeepingBatchSize,
    int maxBatchesPerTick,
    Duration minClaimInterval) {

  /** The alphabet and length {@code DeliveryStore.claim} accepts for a lease owner. */
  static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");

  private static final int MAX_INSTANCE_ID_LENGTH = 80;

  private static final int MAX_BATCHES_PER_TICK = 100;

  private static final Duration DEFAULT_MIN_CLAIM_INTERVAL = Duration.ofMillis(25);

  public DeliveryDispatcherProperties {
    enabled = enabled == null ? false : enabled;
    pollingInterval = pollingInterval == null ? Duration.ofMillis(250) : pollingInterval;
    maxConcurrentClaims = maxConcurrentClaims <= 0 ? 16 : maxConcurrentClaims;
    leaseDuration = leaseDuration == null ? Duration.ofSeconds(60) : leaseDuration;
    recoveryInterval = recoveryInterval == null ? Duration.ofSeconds(5) : recoveryInterval;
    maxConcurrentPerProject = maxConcurrentPerProject <= 0 ? 4 : maxConcurrentPerProject;
    ratePerProjectPerSecond = ratePerProjectPerSecond <= 0 ? 20 : ratePerProjectPerSecond;
    instanceId = instanceId == null || instanceId.isBlank() ? defaultInstanceId() : instanceId;
    housekeepingBatchSize = housekeepingBatchSize <= 0 ? 500 : housekeepingBatchSize;
    maxBatchesPerTick = maxBatchesPerTick <= 0 ? 20 : maxBatchesPerTick;
    minClaimInterval =
        minClaimInterval == null ? defaultMinClaimInterval(pollingInterval) : minClaimInterval;

    if (pollingInterval.isNegative()
        || pollingInterval.isZero()
        || leaseDuration.isNegative()
        || leaseDuration.isZero()
        || recoveryInterval.isNegative()
        || recoveryInterval.isZero()) {
      throw new IllegalArgumentException("Invalid dispatcher timing configuration");
    }
    if (minClaimInterval.isNegative()
        || minClaimInterval.isZero()
        || minClaimInterval.compareTo(pollingInterval) > 0) {
      throw new IllegalArgumentException(
          "hookrelay.delivery.dispatcher.min-claim-interval must be positive and at most"
              + " polling-interval");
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
   * The default of an omitted {@code min-claim-interval}: 25 ms, or {@code pollingInterval} when
   * that is shorter.
   */
  private static Duration defaultMinClaimInterval(Duration pollingInterval) {
    return pollingInterval.compareTo(DEFAULT_MIN_CLAIM_INTERVAL) < 0
        ? pollingInterval
        : DEFAULT_MIN_CLAIM_INTERVAL;
  }

  /**
   * {@code <hostname>-<pid>}: the host name from {@code HOSTNAME} (set in containers) or the local
   * host lookup, with every character outside {@code [A-Za-z0-9._:-]} replaced by {@code -} and
   * shortened so that the result fits 80 characters. The fan-out consumer names itself with it in
   * {@code fanout_rejections.consumer_instance}.
   */
  public static String defaultInstanceId() {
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
