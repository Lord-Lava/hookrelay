package com.hookrelay.delivery.application;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Delivery dispatcher settings ({@code hookrelay.delivery.dispatcher.*}); a null or non-positive
 * value takes the default shown.
 *
 * @param enabled operator switch for outbound delivery (default {@code false})
 * @param pollingInterval delay between two polls for due deliveries (default 250 ms)
 * @param maxConcurrentClaims size of the delivery worker pool and the most attempts this instance
 *     runs at once (default 16, at most 1000)
 * @param leaseDuration lease of a claimed delivery (default 60 s); an attempt must end well within
 *     it ({@code DeliveryTimingInvariants})
 * @param recoveryInterval delay between two lease-recovery and two horizon-expiry passes (default 5
 *     s)
 * @param maxConcurrentPerProject in-memory concurrency cap per project (default 4)
 * @param maxConcurrentPerEndpoint in-memory concurrency cap per endpoint (default 1)
 * @param ratePerProjectPerSecond attempt starts per project per second (default 20)
 * @param ratePerEndpointPerSecond attempt starts per endpoint per second (default 5)
 * @param retryBaseSeconds unused; removed by remediation step R4.1 (default 10)
 * @param retryMaxSeconds unused; removed by remediation step R4.1 (default 3600)
 * @param cycleDeadline unused; removed by remediation step R4.1 (default 24 h)
 * @param instanceId lease owner written to claimed rows, {@code [A-Za-z0-9._:-]{1,80}}; when blank
 *     it defaults to {@code <hostname>-<pid>}, sanitized to that alphabet and length
 */
@ConfigurationProperties("hookrelay.delivery.dispatcher")
public record DeliveryDispatcherProperties(
    Boolean enabled,
    Duration pollingInterval,
    int maxConcurrentClaims,
    Duration leaseDuration,
    Duration recoveryInterval,
    int maxConcurrentPerProject,
    int maxConcurrentPerEndpoint,
    int ratePerProjectPerSecond,
    int ratePerEndpointPerSecond,
    int retryBaseSeconds,
    int retryMaxSeconds,
    Duration cycleDeadline,
    String instanceId) {

  /** The alphabet and length {@code DeliveryStore.claim} accepts for a lease owner. */
  static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");

  private static final int MAX_INSTANCE_ID_LENGTH = 80;

  public DeliveryDispatcherProperties {
    enabled = enabled == null ? false : enabled;
    pollingInterval = pollingInterval == null ? Duration.ofMillis(250) : pollingInterval;
    maxConcurrentClaims = maxConcurrentClaims <= 0 ? 16 : maxConcurrentClaims;
    leaseDuration = leaseDuration == null ? Duration.ofSeconds(60) : leaseDuration;
    recoveryInterval = recoveryInterval == null ? Duration.ofSeconds(5) : recoveryInterval;
    maxConcurrentPerProject = maxConcurrentPerProject <= 0 ? 4 : maxConcurrentPerProject;
    maxConcurrentPerEndpoint = maxConcurrentPerEndpoint <= 0 ? 1 : maxConcurrentPerEndpoint;
    ratePerProjectPerSecond = ratePerProjectPerSecond <= 0 ? 20 : ratePerProjectPerSecond;
    ratePerEndpointPerSecond = ratePerEndpointPerSecond <= 0 ? 5 : ratePerEndpointPerSecond;
    retryBaseSeconds = retryBaseSeconds <= 0 ? 10 : retryBaseSeconds;
    retryMaxSeconds = retryMaxSeconds <= 0 ? 3600 : retryMaxSeconds;
    cycleDeadline = cycleDeadline == null ? Duration.ofHours(24) : cycleDeadline;
    instanceId = instanceId == null || instanceId.isBlank() ? defaultInstanceId() : instanceId;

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
        || maxConcurrentPerProject > 100
        || maxConcurrentPerEndpoint < 1
        || maxConcurrentPerEndpoint > 100) {
      throw new IllegalArgumentException("Invalid concurrency limits");
    }
    if (ratePerProjectPerSecond < 1
        || ratePerProjectPerSecond > 100000
        || ratePerEndpointPerSecond < 1
        || ratePerEndpointPerSecond > 100000) {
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
