package com.hookrelay.notification.application;

import com.hookrelay.common.Brand;
import com.hookrelay.common.DisplayText;
import com.hookrelay.common.InstanceIds;
import com.hookrelay.notification.domain.EmailAddresses;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Transactional email settings ({@code hookrelay.notification.email.*}, {@code docs/EMAIL_PLAN.md}
 * Section 11, decisions D-E18 and D-E34). Bound in every context, also when email is disabled, so
 * an invalid value always fails start-up; an unknown key under the prefix fails start-up too. Every
 * limit has its default, unit and range here and in the plan; messages name properties, never
 * values. Production adds {@code ProductionConfigurationGuard}'s rules {@code CFG-EMAIL-EXPLICIT},
 * {@code CFG-EMAIL-PROVIDER} and {@code CFG-EMAIL-RESEND}.
 *
 * @param enabled whether messages are sent (default {@code false}); while false an enqueued message
 *     is recorded as cancelled ({@code EMAIL_DISABLED}) and no loop runs
 * @param provider which {@code EmailSender} sends: {@code resend} (default; the only one production
 *     allows) or {@code capture} (local development and tests)
 * @param fromAddress the sender address on the sending domain; required when enabled
 * @param fromName the sender's display name (default {@value #DEFAULT_NAME})
 * @param replyTo the reply-to address, or empty (a monitored support mailbox is recommended)
 * @param productName the brand in every template (default {@value #DEFAULT_NAME}), 1 to 40
 *     displayable characters: a rebrand is this one setting plus {@code fromName}
 * @param environmentTag the provider tag and non-production footer naming the deployment (default
 *     {@value #DEFAULT_ENVIRONMENT_TAG}), 1 to 32 of {@code [A-Za-z0-9_-]}
 * @param worker the dispatch loop
 * @param retry retries and the absolute deadline
 * @param holds the instance-wide holds after a provider-auth failure or quota exhaustion
 * @param budget this environment's sending budget
 * @param invitations invitation reminders
 * @param limits abuse limits
 * @param capture the capture sender's directory
 * @param resend the Resend adapter
 */
@ConfigurationProperties(prefix = "hookrelay.notification.email", ignoreUnknownFields = false)
public record NotificationEmailProperties(
    boolean enabled,
    Provider provider,
    String fromAddress,
    String fromName,
    String replyTo,
    String productName,
    String environmentTag,
    Worker worker,
    Retry retry,
    Holds holds,
    Budget budget,
    Invitations invitations,
    Limits limits,
    Capture capture,
    ResendProperties resend) {

  /**
   * The product and sender name until configured otherwise: the product name of the brand registry
   * ({@code application.yml}'s defaults are checked against the registry by
   * scripts/check-brand.py).
   */
  public static final String DEFAULT_NAME = Brand.PRODUCT_NAME;

  /** The environment tag outside a deployment. */
  public static final String DEFAULT_ENVIRONMENT_TAG = "local";

  static final String PREFIX = "hookrelay.notification.email.";

  private static final Pattern ENVIRONMENT_TAG = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  /** The longest tick the stall alert tolerates, with margin: 110 s of its 120 s. */
  static final Duration LONGEST_TICK = Duration.ofSeconds(110);

  public NotificationEmailProperties {
    provider = provider == null ? Provider.RESEND : provider;
    fromAddress = blankToNull(fromAddress);
    if (fromAddress != null) {
      EmailAddresses.requireValid(fromAddress, PREFIX + "from-address");
    }
    replyTo = blankToNull(replyTo);
    if (replyTo != null) {
      EmailAddresses.requireValid(replyTo, PREFIX + "reply-to");
    }
    fromName = displayName(fromName, "from-name", 64);
    if (fromName.chars().anyMatch(character -> "\"<>\\,;".indexOf(character) >= 0)) {
      throw new IllegalArgumentException(
          PREFIX
              + "from-name must not contain quotes, angle brackets, backslashes, commas or"
              + " semicolons");
    }
    productName = displayName(productName, "product-name", 40);
    environmentTag = blankToNull(environmentTag);
    environmentTag = environmentTag == null ? DEFAULT_ENVIRONMENT_TAG : environmentTag;
    if (!ENVIRONMENT_TAG.matcher(environmentTag).matches()) {
      throw new IllegalArgumentException(
          PREFIX + "environment-tag must be 1 to 32 of [A-Za-z0-9_-]");
    }
    worker = worker == null ? Worker.defaults() : worker;
    retry = retry == null ? Retry.defaults() : retry;
    holds = holds == null ? Holds.defaults() : holds;
    budget = budget == null ? Budget.defaults() : budget;
    invitations = invitations == null ? Invitations.defaults() : invitations;
    limits = limits == null ? Limits.defaults() : limits;
    capture = capture == null ? Capture.defaults() : capture;
    resend = resend == null ? ResendProperties.defaults() : resend;
    if (enabled && fromAddress == null) {
      throw new IllegalArgumentException(PREFIX + "from-address must be set when email is enabled");
    }
    if (enabled && provider == Provider.CAPTURE && capture.directory() == null) {
      throw new IllegalArgumentException(
          PREFIX + "capture.directory must be set when the capture provider is enabled");
    }
    if (enabled && provider == Provider.RESEND && !resend.configured()) {
      throw new IllegalArgumentException(
          PREFIX + "resend.api-key must be set when email is enabled with the resend provider");
    }
    Duration batchTime =
        resend.totalTimeout().plus(worker.minSendInterval()).multipliedBy(worker.batchSize());
    if (worker.lease().compareTo(batchTime.plusSeconds(10)) < 0) {
      throw new IllegalArgumentException(
          PREFIX
              + "worker.lease must be at least worker.batch-size x (resend.total-timeout +"
              + " worker.min-send-interval) + 10s");
    }
    if (worker.tickBudget().plus(batchTime).compareTo(LONGEST_TICK) > 0) {
      throw new IllegalArgumentException(
          PREFIX
              + "worker.tick-budget + worker.batch-size x (resend.total-timeout +"
              + " worker.min-send-interval) must be at most 110s (the stall alert's bound)");
    }
    int attemptsWithinMaxAge = retry.attemptsWithinMaxAge();
    if (retry.maxAttempts() <= attemptsWithinMaxAge) {
      throw new IllegalArgumentException(
          PREFIX
              + "retry.max-attempts must exceed the counted failures the nominal backoff fits into"
              + " retry.max-age ("
              + attemptsWithinMaxAge
              + "), so that max-age governs");
    }
  }

  /** Which sender sends. */
  public enum Provider {
    /** Resend's HTTPS API; the only production provider. */
    RESEND,
    /** Local files; local development and tests only. */
    CAPTURE
  }

  /**
   * The dispatch loop ({@code worker.*}).
   *
   * @param instanceId the lease owner, {@code [A-Za-z0-9._:-]{1,80}}; empty means {@code
   *     <hostname>-<pid>}
   * @param pollInterval pause between ticks (default 5 s, 1 s to 1 min)
   * @param batchSize rows per claim (default 3, 1 to 20)
   * @param maxBatchesPerTick claims per tick (default 4, 1 to 20)
   * @param tickBudget no new claim after this much of a tick (default 60 s, 1 s to 100 s)
   * @param lease lease of a claimed row (default 120 s, 30 s to 10 min)
   * @param minSendInterval least time between two sends of this instance (default 1 s, 0 to 10 s;
   *     at most one request a second per instance, so three environments of one shared team use 3
   *     of its 10 requests a second, D-E61)
   * @param schedulingEnabled whether the scheduler runs the loop (default true); tests that tick
   *     the loop themselves turn it off. The configuration hygiene check refuses {@code
   *     scheduling-enabled: false} in deployment files
   */
  public record Worker(
      String instanceId,
      Duration pollInterval,
      Integer batchSize,
      Integer maxBatchesPerTick,
      Duration tickBudget,
      Duration lease,
      Duration minSendInterval,
      Boolean schedulingEnabled) {

    private static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,80}");

    public Worker {
      instanceId = blankToNull(instanceId);
      instanceId = instanceId == null ? InstanceIds.defaultInstanceId() : instanceId;
      if (!INSTANCE_ID.matcher(instanceId).matches()) {
        throw new IllegalArgumentException(
            PREFIX + "worker.instance-id must be 1 to 80 of [A-Za-z0-9._:-]");
      }
      pollInterval =
          within(
              pollInterval,
              Duration.ofSeconds(5),
              Duration.ofSeconds(1),
              Duration.ofMinutes(1),
              "worker.poll-interval");
      batchSize = within(batchSize, 3, 1, 20, "worker.batch-size");
      maxBatchesPerTick = within(maxBatchesPerTick, 4, 1, 20, "worker.max-batches-per-tick");
      tickBudget =
          within(
              tickBudget,
              Duration.ofSeconds(60),
              Duration.ofSeconds(1),
              Duration.ofSeconds(100),
              "worker.tick-budget");
      lease =
          within(
              lease,
              Duration.ofSeconds(120),
              Duration.ofSeconds(30),
              Duration.ofMinutes(10),
              "worker.lease");
      minSendInterval =
          within(
              minSendInterval,
              Duration.ofSeconds(1),
              Duration.ZERO,
              Duration.ofSeconds(10),
              "worker.min-send-interval");
      schedulingEnabled = schedulingEnabled == null || schedulingEnabled;
    }

    static Worker defaults() {
      return new Worker(null, null, null, null, null, null, null, null);
    }
  }

  /**
   * Retries and the absolute deadline ({@code retry.*}, decisions D-E08, D-E09 and D-E37).
   *
   * @param maxAge from a message's first due time to its fixed deadline (default 23 h, 1 h to 23 h;
   *     at most 23 h keeps every retry inside the provider's 24-hour idempotency window)
   * @param maxAttempts a safety stop on counted failures ({@code retry_step}: errors, timeouts,
   *     unexpected failures and crashed attempts; uncounted outcomes such as rate limits are
   *     bounded by {@code maxAge} only, D-E66), default 40, 1 to 100; must exceed {@link
   *     #attemptsWithinMaxAge()}, so that the deadline governs
   * @param base the first backoff step (default 30 s, 1 s to 10 min)
   * @param cap the longest backoff step (default 1 h, {@code base} to 6 h)
   * @param maxRetryAfter the longest provider {@code retry-after} honoured (default 1 h, 0 to 6 h)
   */
  public record Retry(
      Duration maxAge, Integer maxAttempts, Duration base, Duration cap, Duration maxRetryAfter) {

    public Retry {
      maxAge =
          within(
              maxAge,
              Duration.ofHours(23),
              Duration.ofHours(1),
              Duration.ofHours(23),
              "retry.max-age");
      maxAttempts = within(maxAttempts, 40, 1, 100, "retry.max-attempts");
      base =
          within(
              base,
              Duration.ofSeconds(30),
              Duration.ofSeconds(1),
              Duration.ofMinutes(10),
              "retry.base");
      cap = within(cap, Duration.ofHours(1), base, Duration.ofHours(6), "retry.cap");
      maxRetryAfter =
          within(
              maxRetryAfter,
              Duration.ofHours(1),
              Duration.ZERO,
              Duration.ofHours(6),
              "retry.max-retry-after");
    }

    static Retry defaults() {
      return new Retry(null, null, null, null, null);
    }

    /**
     * The nominal backoff step after counted failure {@code failures} (1-based), before jitter:
     * {@code min(cap, base x 2^(failures - 1))}.
     */
    public Duration step(int failures) {
      if (failures < 1) {
        throw new IllegalArgumentException("failures must be at least 1");
      }
      Duration step = base;
      for (int doubling = 1; doubling < failures && step.compareTo(cap) < 0; doubling++) {
        step = step.multipliedBy(2);
      }
      return step.compareTo(cap) > 0 ? cap : step;
    }

    /**
     * The counted failures that fit into {@code maxAge} when every attempt ends in one and every
     * delay is its nominal step: the first attempt plus every retry that starts before {@code
     * maxAge} has passed (29 with the defaults).
     */
    public int attemptsWithinMaxAge() {
      Duration elapsed = Duration.ZERO;
      int attempts = 1;
      while (true) {
        elapsed = elapsed.plus(step(attempts));
        if (elapsed.compareTo(maxAge) >= 0) {
          return attempts;
        }
        attempts++;
      }
    }
  }

  /**
   * Instance-wide holds ({@code holds.*}, Section 7.5, decision D-E48).
   *
   * @param authPause the first pause after a provider-auth failure (default 5 min, 1 min to 1 h);
   *     each repeat doubles it
   * @param authPauseMax the longest auth pause (default 30 min, {@code authPause} to 6 h)
   * @param quotaRecheck the re-check interval of a monthly quota hold (default 1 h, 1 min to 6 h)
   */
  public record Holds(Duration authPause, Duration authPauseMax, Duration quotaRecheck) {

    public Holds {
      authPause =
          within(
              authPause,
              Duration.ofMinutes(5),
              Duration.ofMinutes(1),
              Duration.ofHours(1),
              "holds.auth-pause");
      authPauseMax =
          within(
              authPauseMax,
              Duration.ofMinutes(30),
              authPause,
              Duration.ofHours(6),
              "holds.auth-pause-max");
      quotaRecheck =
          within(
              quotaRecheck,
              Duration.ofHours(1),
              Duration.ofMinutes(1),
              Duration.ofHours(6),
              "holds.quota-recheck");
    }

    static Holds defaults() {
      return new Holds(null, null, null);
    }
  }

  /**
   * This environment's share of the provider account's quota ({@code budget.*}, Section 7.5,
   * decisions D-E35 and D-E45): emails per UTC calendar day and per rolling 31-day window; 0 turns
   * a window off.
   *
   * @param dailyLimit emails per UTC day (default 20, a third of the backends' 60 on the shared
   *     team, D-E60; 0 to 1,000,000)
   * @param monthlyLimit emails per rolling 31 days (default 500, a third of the backends' 1,500,
   *     D-E60; 0 to 100,000,000)
   */
  public record Budget(Integer dailyLimit, Integer monthlyLimit) {

    public Budget {
      dailyLimit = within(dailyLimit, 20, 0, 1_000_000, "budget.daily-limit");
      monthlyLimit = within(monthlyLimit, 500, 0, 100_000_000, "budget.monthly-limit");
      if (dailyLimit > 0 && monthlyLimit > 0 && dailyLimit > monthlyLimit) {
        throw new IllegalArgumentException(
            PREFIX + "budget.daily-limit must not exceed budget.monthly-limit");
      }
    }

    static Budget defaults() {
      return new Budget(null, null);
    }
  }

  /**
   * Invitation reminders ({@code invitations.*}, decision D-E12).
   *
   * @param reminderAfter when after creation the reminder is due (default 72 h; 0 disables
   *     reminders, otherwise 1 h to 29 d)
   * @param reminderMinRemaining a reminder is scheduled only when at least this much validity would
   *     remain at its due time (default 24 h, 1 h to 7 d)
   */
  public record Invitations(Duration reminderAfter, Duration reminderMinRemaining) {

    public Invitations {
      reminderAfter = reminderAfter == null ? Duration.ofHours(72) : reminderAfter;
      if (!reminderAfter.isZero()) {
        reminderAfter =
            within(
                reminderAfter,
                Duration.ofHours(72),
                Duration.ofHours(1),
                Duration.ofDays(29),
                "invitations.reminder-after");
      }
      reminderMinRemaining =
          within(
              reminderMinRemaining,
              Duration.ofHours(24),
              Duration.ofHours(1),
              Duration.ofDays(7),
              "invitations.reminder-min-remaining");
    }

    static Invitations defaults() {
      return new Invitations(null, null);
    }

    /** Whether reminders are scheduled at all. */
    public boolean remindersEnabled() {
      return !reminderAfter.isZero();
    }
  }

  /**
   * Abuse limits ({@code limits.*}, Section 15, decisions D-E14, D-E23 and D-E39).
   *
   * @param recipientsPerEvent most recipients of one security event (default 25, 1 to 100)
   * @param invitationEmailsPerOrganizationAddress invitation-kind emails (invitations and
   *     reminders) to one address from one organization per {@code recipientWindow} (default 3, 1
   *     to 100)
   * @param invitationEmailsPerAddress the same across all organizations (default 10, at least the
   *     per-organization value, at most 1000)
   * @param recipientWindow the trailing window of both address caps (default 24 h, 1 h to 7 d)
   * @param securityEmailsPerOrganization security-kind emails other than signing-secret rotations
   *     enqueued per organization per {@code securityWindow} (default 100, 1 to 10,000)
   * @param securityWindow the trailing window of the security cap (default 1 h, 1 min to 24 h)
   * @param rotationEmailsPerOrganization signing-secret rotation emails one recipient may get from
   *     one organization per {@code securityWindow}, however large the group (decision D-E69 as
   *     amended, 2026-12-13; default 20, 1 to 10,000)
   */
  public record Limits(
      Integer recipientsPerEvent,
      Integer invitationEmailsPerOrganizationAddress,
      Integer invitationEmailsPerAddress,
      Duration recipientWindow,
      Integer securityEmailsPerOrganization,
      Duration securityWindow,
      Integer rotationEmailsPerOrganization) {

    public Limits {
      recipientsPerEvent = within(recipientsPerEvent, 25, 1, 100, "limits.recipients-per-event");
      invitationEmailsPerOrganizationAddress =
          within(
              invitationEmailsPerOrganizationAddress,
              3,
              1,
              100,
              "limits.invitation-emails-per-organization-address");
      invitationEmailsPerAddress =
          within(
              invitationEmailsPerAddress,
              10,
              invitationEmailsPerOrganizationAddress,
              1000,
              "limits.invitation-emails-per-address");
      recipientWindow =
          within(
              recipientWindow,
              Duration.ofHours(24),
              Duration.ofHours(1),
              Duration.ofDays(7),
              "limits.recipient-window");
      securityEmailsPerOrganization =
          within(
              securityEmailsPerOrganization,
              100,
              1,
              10_000,
              "limits.security-emails-per-organization");
      securityWindow =
          within(
              securityWindow,
              Duration.ofHours(1),
              Duration.ofMinutes(1),
              Duration.ofHours(24),
              "limits.security-window");
      rotationEmailsPerOrganization =
          within(
              rotationEmailsPerOrganization,
              20,
              1,
              10_000,
              "limits.rotation-emails-per-organization");
    }

    static Limits defaults() {
      return new Limits(null, null, null, null, null, null, null);
    }
  }

  /**
   * The capture sender ({@code capture.*}; local development and tests only).
   *
   * @param directory where messages are written; production refuses the setting
   * @param maxFiles the most messages kept (default 200, 1 to 10,000)
   */
  public record Capture(String directory, Integer maxFiles) {

    public Capture {
      directory = blankToNull(directory);
      if (directory != null && !absolutePath(directory)) {
        throw new IllegalArgumentException(PREFIX + "capture.directory must be an absolute path");
      }
      maxFiles = within(maxFiles, 200, 1, 10_000, "capture.max-files");
    }

    private static boolean absolutePath(String value) {
      try {
        return Path.of(value).isAbsolute();
      } catch (InvalidPathException invalid) {
        return false;
      }
    }

    static Capture defaults() {
      return new Capture(null, null);
    }
  }

  // ==================== HELPERS ====================

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static String displayName(String value, String name, int maxLength) {
    String chosen = blankToNull(value);
    chosen = chosen == null ? DEFAULT_NAME : chosen;
    if (chosen.codePointCount(0, chosen.length()) > maxLength || !DisplayText.displayable(chosen)) {
      throw new IllegalArgumentException(
          PREFIX + name + " must be 1 to " + maxLength + " displayable characters");
    }
    return chosen;
  }

  private static Duration within(
      Duration value, Duration fallback, Duration minimum, Duration maximum, String name) {
    Duration chosen = value == null ? fallback : value;
    if (chosen.compareTo(minimum) < 0 || chosen.compareTo(maximum) > 0) {
      throw new IllegalArgumentException(
          PREFIX + name + " must be from " + minimum + " to " + maximum);
    }
    return chosen;
  }

  private static Integer within(
      Integer value, int fallback, int minimum, int maximum, String name) {
    int chosen = value == null ? fallback : value;
    if (chosen < minimum || chosen > maximum) {
      throw new IllegalArgumentException(
          PREFIX + name + " must be from " + minimum + " to " + maximum);
    }
    return chosen;
  }
}
