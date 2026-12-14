package com.hookrelay.notification.application;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.common.metrics.LoopMetrics;
import com.hookrelay.notification.application.EmailMeters.Outcome;
import com.hookrelay.notification.application.EmailSendPolicy.Decision;
import com.hookrelay.notification.application.EmailSendPolicy.EmailSendContext;
import com.hookrelay.notification.application.SendOutcome.Accepted;
import com.hookrelay.notification.application.SendOutcome.ConcurrentRequest;
import com.hookrelay.notification.application.SendOutcome.ProviderAuthFailure;
import com.hookrelay.notification.application.SendOutcome.QuotaExhausted;
import com.hookrelay.notification.application.SendOutcome.QuotaWindow;
import com.hookrelay.notification.application.SendOutcome.RateLimited;
import com.hookrelay.notification.application.SendOutcome.Rejected;
import com.hookrelay.notification.application.SendOutcome.Retryable;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailMessageState;
import com.hookrelay.notification.domain.FailureReason;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.notification.repository.EmailMessageRepository.BudgetUse;
import com.hookrelay.notification.repository.EmailMessageRepository.Claim;
import com.hookrelay.notification.repository.EmailMessageRepository.ClaimedEmail;
import com.hookrelay.notification.repository.EmailMessageRepository.Fence;
import com.hookrelay.notification.repository.EmailMessageRepository.QueueSample;
import com.hookrelay.notification.repository.EmailMessageRepository.Transition;
import com.hookrelay.security.EmailContentCipher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The email dispatch loop ({@code docs/EMAIL_PLAN.md} Section 7.2; decisions D-E07 to D-E10 and
 * D-E35 to D-E48), one scheduler thread ({@code loop="email"}).
 *
 * <p>One tick: recover expired leases; expire overdue messages; while an instance-wide hold is
 * active, claim nothing (the tick still succeeds, so the stall alert stays silent); otherwise claim
 * batches under the fleet-wide budget and send each claimed message outside any transaction, then
 * record its outcome in a short statement fenced on the lease. A tick stops after a short claim,
 * after {@code max-batches-per-tick} claims, once {@code tick-budget} has passed, or when a hold
 * starts.
 *
 * <p>Holds (Section 7.5) are per instance and in memory: a provider-authentication failure pauses
 * the loop 5, 10, 20, then 30 minutes (reset by the next accepted message); a daily quota holds it
 * until the next 00:00 UTC, a monthly quota re-checks hourly; a rate-limit answer pauses it until
 * the limited message is due again (shared backpressure, D-E61). The rest of the batch of a message
 * that met a hold is released unchanged (the message of an auth or quota hold too; a rate-limited
 * message is rescheduled, uncounted). No hold, delay or release ever moves a message's deadline
 * (R4): a held message ends {@code FAILED EXPIRED} when the hold outlasts it.
 *
 * <p>Delivery is at least once: a message whose outcome could not be recorded (a crash, a lost
 * database) is sent again after its lease expires, with the same idempotency key and the same
 * bytes, so the provider answers with the first send's ID instead of mailing twice (Section 7.4).
 */
public class EmailDispatchJob {

  private static final Logger LOG = LoggerFactory.getLogger(EmailDispatchJob.class);

  /**
   * The margin above the provider call's total deadline: right before the request a message must
   * have {@code resend.total-timeout} plus this left on its lease, and before the policy check and
   * the pacing {@code worker.min-send-interval} more (review L1).
   */
  static final Duration LEASE_MARGIN = Duration.ofSeconds(5);

  /** The shortest time between two samples of the queue gauges. */
  static final Duration SAMPLE_INTERVAL = Duration.ofSeconds(30);

  /** Codes of rows released unchanged. */
  static final String LEASE_BUDGET = "LEASE_BUDGET";

  static final String INTERRUPTED = "INTERRUPTED";

  /** The code of the rows a failed tick had claimed but not reached. */
  static final String TICK_ABORTED = "TICK_ABORTED";

  private final EmailMessageRepository repository;
  private final EmailSender sender;
  private final EmailContentCipher cipher;
  private final EmailSendPolicy policy;
  private final NotificationEmailProperties properties;
  private final EmailRetryPolicy retryPolicy;
  private final EmailMeters meters;
  private final Clock clock;
  private final Pause pause;
  private final LongSupplier nanoTime;
  private final Holds holds;
  private final LoopMetrics loopMetrics;
  private final Map<ProviderOutcome, Counter> providerRequests =
      new EnumMap<>(ProviderOutcome.class);
  private final Timer providerDuration;
  private final Counter fenced;
  private final AtomicReference<QueueSample> lastSample = new AtomicReference<>();
  private final AtomicReference<BudgetUse> lastBudget = new AtomicReference<>();
  private final Duration leaseBudget;
  private final Duration leaseBudgetBeforePacing;
  private long lastSendNanos;
  private boolean sentBefore;

  /** Whether the message being processed reached its provider request. */
  private boolean requestMade;

  /** The batch index of the message being processed. */
  private int current;

  private long lastSampleNanos;
  private boolean sampledBefore;

  /** Sleeps between two sends of this instance ({@code worker.min-send-interval}). */
  @FunctionalInterface
  public interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  /** The {@code outcome} of {@value HookRelayMeters#EMAIL_PROVIDER_REQUESTS}. */
  enum ProviderOutcome {
    ACCEPTED,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    AUTH_FAILURE,
    REJECTED,
    IDEMPOTENCY_CONFLICT,
    CONCURRENT_REQUEST,
    SERVER_ERROR,
    CONNECTION_ERROR,
    TIMEOUT;

    String tagValue() {
      return name().toLowerCase(Locale.ROOT);
    }

    static ProviderOutcome of(SendOutcome outcome) {
      return switch (outcome) {
        case Accepted accepted -> ACCEPTED;
        case RateLimited limited -> RATE_LIMITED;
        case QuotaExhausted quota -> QUOTA_EXCEEDED;
        case ProviderAuthFailure auth -> AUTH_FAILURE;
        case ConcurrentRequest concurrent -> CONCURRENT_REQUEST;
        case Rejected rejected ->
            EmailErrorCodes.IDEMPOTENCY_CONFLICT.equals(rejected.errorCode())
                ? IDEMPOTENCY_CONFLICT
                : REJECTED;
        case Retryable retryable ->
            switch (retryable.errorCode()) {
              case EmailErrorCodes.CONNECT_TIMEOUT,
                  EmailErrorCodes.TIMEOUT,
                  EmailErrorCodes.TOTAL_DEADLINE_EXCEEDED,
                  EmailErrorCodes.HTTP_408 ->
                  TIMEOUT;
              case EmailErrorCodes.CONNECTION_FAILED,
                  EmailErrorCodes.CONNECTION_LOST,
                  EmailErrorCodes.TLS_FAILURE ->
                  CONNECTION_ERROR;
              default -> SERVER_ERROR;
            };
      };
    }
  }

  /** What one tick did (for tests and the log). */
  public record TickResult(int recovered, int expired, int claimed, int sent, boolean held) {}

  public EmailDispatchJob(
      EmailMessageRepository repository,
      EmailSender sender,
      EmailContentCipher cipher,
      EmailSendPolicy policy,
      NotificationEmailProperties properties,
      EmailMeters meters,
      MeterRegistry registry,
      Clock clock,
      RandomGenerator random,
      Pause pause,
      LongSupplier nanoTime) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.sender = Objects.requireNonNull(sender, "sender");
    this.cipher = Objects.requireNonNull(cipher, "cipher");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.meters = Objects.requireNonNull(meters, "meters");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.pause = Objects.requireNonNull(pause, "pause");
    this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    retryPolicy = new EmailRetryPolicy(properties.retry(), properties.holds(), random);
    holds = new Holds(retryPolicy);
    leaseBudget = properties.resend().totalTimeout().plus(LEASE_MARGIN);
    leaseBudgetBeforePacing = leaseBudget.plus(properties.worker().minSendInterval());
    loopMetrics = new LoopMetrics(registry, HookRelayMeters.LOOP_EMAIL, clock);
    for (ProviderOutcome outcome : ProviderOutcome.values()) {
      providerRequests.put(
          outcome,
          Counter.builder(HookRelayMeters.EMAIL_PROVIDER_REQUESTS)
              .description("Transactional email provider requests, by outcome")
              .tag(HookRelayMeters.OUTCOME, outcome.tagValue())
              .register(registry));
    }
    providerDuration =
        Timer.builder(HookRelayMeters.EMAIL_PROVIDER_DURATION)
            .description("One transactional email provider request")
            .register(registry);
    fenced =
        Counter.builder(HookRelayMeters.EMAIL_FENCED)
            .description("Email outcomes dropped because the message's lease was lost")
            .register(registry);
    registerGauges(registry);
  }

  /** Scheduled entry point: one tick, then {@code worker.poll-interval} of pause. */
  @Scheduled(fixedDelayString = "${hookrelay.notification.email.worker.poll-interval:5s}")
  public void scheduledTick() {
    if (!properties.worker().schedulingEnabled()) {
      return;
    }
    tick();
  }

  /**
   * One tick of the loop (Section 7.2). A database failure propagates and counts as a failed tick;
   * the messages it left {@code SENDING} are recovered when their lease expires.
   *
   * @throws IllegalStateException inside a transaction
   */
  public synchronized TickResult tick() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The email dispatch loop must not run inside a transaction");
    }
    long started = nanoTime.getAsLong();
    boolean succeeded = false;
    try (LogContext _ = LogContext.of(LogContext.LOOP, HookRelayMeters.LOOP_EMAIL)) {
      TickResult result = runTick(started);
      succeeded = true;
      return result;
    } finally {
      loopMetrics.record(started, succeeded);
    }
  }

  private TickResult runTick(long started) {
    int housekeeping = housekeepingBatch();
    List<Transition> recovered =
        repository.recoverExpiredLeases(
            clock.instant(), housekeeping, properties.retry().maxAttempts());
    recovered.forEach(this::countHousekeeping);
    List<Transition> expired = repository.expireOverdue(clock.instant(), housekeeping);
    expired.forEach(this::countHousekeeping);
    repository
        .completePendingErasures(clock.instant(), housekeeping)
        .forEach(this::countHousekeeping);
    if (holds.active(clock.instant())) {
      sampleIfDue();
      return new TickResult(recovered.size(), expired.size(), 0, 0, true);
    }
    int claimed = 0;
    int sent = 0;
    NotificationEmailProperties.Worker worker = properties.worker();
    for (int batch = 0; batch < worker.maxBatchesPerTick(); batch++) {
      if (nanoTime.getAsLong() - started >= worker.tickBudget().toNanos()) {
        break;
      }
      Claim claim =
          repository.claim(
              worker.instanceId(),
              clock.instant(),
              worker.lease(),
              worker.batchSize(),
              properties.budget().dailyLimit(),
              properties.budget().monthlyLimit());
      lastBudget.set(claim.budgetUse());
      List<ClaimedEmail> messages = claim.messages();
      claimed += messages.size();
      BatchResult result = process(messages);
      sent += result.sent();
      if (result.stop() || messages.size() < worker.batchSize()) {
        break;
      }
    }
    sampleIfDue();
    return new TickResult(
        recovered.size(), expired.size(), claimed, sent, holds.active(clock.instant()));
  }

  // ==================== ONE BATCH ====================

  /** One batch; a failure that aborts the tick first hands back the messages not yet reached. */
  private BatchResult process(List<ClaimedEmail> batch) {
    current = 0;
    try {
      return processInOrder(batch);
    } catch (RuntimeException aborted) {
      // The current row goes back too when no request was made for it: a stop before the request
      // (LEASE_BUDGET, INTERRUPTED) whose release failed, or a failure before the request
      // (core re-review N4); after a request its outcome is left to lease recovery
      releaseAfterAbort(batch.subList(requestMade ? current + 1 : current, batch.size()));
      throw aborted;
    }
  }

  private BatchResult processInOrder(List<ClaimedEmail> batch) {
    int sent = 0;
    for (int index = 0; index < batch.size(); index++) {
      current = index;
      ClaimedEmail message = batch.get(index);
      try (LogContext _ =
          LogContext.of(LogContext.EMAIL_MESSAGE_ID, message.id())
              .and(LogContext.REQUEST_ID, message.requestId())) {
        Next next;
        try {
          next = processOne(message);
        } catch (RuntimeException unexpected) {
          // One bad message never stalls the batch (review L5): it is retried as a counted
          // failure, so max-attempts bounds a message that fails like this every time. A failure
          // to record that propagates and fails the tick; lease recovery then takes the rows.
          unexpectedFailure(message, unexpected);
          continue;
        }
        if (next.sent()) {
          sent++;
        }
        if (next.stopCode() != null) {
          int from = next.releaseCurrent() ? index : index + 1;
          releaseUnchanged(batch.subList(from, batch.size()), next.stopCode());
          return new BatchResult(sent, true);
        }
      }
    }
    return new BatchResult(sent, false);
  }

  /** The policy check, the decryption, the provider request and its outcome for one message. */
  private Next processOne(ClaimedEmail message) {
    requestMade = false;
    Instant now = clock.instant();
    if (leaseLeft(message, now).compareTo(leaseBudgetBeforePacing) < 0) {
      return Next.stopAt(LEASE_BUDGET);
    }
    Fence fence = message.fence(properties.worker().instanceId());
    Decision decision = policy.decide(sendContext(message, now));
    if (decision instanceof Decision.Refuse refuse) {
      boolean held = repository.cancelClaimed(fence, refuse.reason(), now);
      recordTerminal(held, message, Outcome.CANCELLED, refuse.reason().name());
      return Next.CONTINUE;
    }
    EmailEnvelope envelope = envelope(message);
    if (envelope == null) {
      boolean held =
          repository.failClaimed(fence, FailureReason.CONTENT_UNAVAILABLE, null, clock.instant());
      recordTerminal(held, message, Outcome.FAILED, FailureReason.CONTENT_UNAVAILABLE.name());
      return Next.CONTINUE;
    }
    if (!paced()) {
      return Next.stopAt(INTERRUPTED);
    }
    if (!clock.instant().isBefore(message.expiresAt())) {
      // The deadline passed since the claim: never request past it (R4); the release fails the
      // row EXPIRED
      releaseUnchanged(List.of(message), FailureReason.EXPIRED.name());
      return Next.CONTINUE;
    }
    if (leaseLeft(message, clock.instant()).compareTo(leaseBudget) < 0) {
      // The policy check, the decryption or the pacing used up the lease: a request now could
      // outlast it and race the recovery's resend
      return Next.stopAt(LEASE_BUDGET);
    }
    long requestStarted = nanoTime.getAsLong();
    requestMade = true;
    SendOutcome outcome = sender.send(new OutgoingEmail(message.id(), envelope));
    long requestEnded = nanoTime.getAsLong();
    lastSendNanos = requestEnded;
    sentBefore = true;
    providerDuration.record(requestEnded - requestStarted, TimeUnit.NANOSECONDS);
    providerRequests.get(ProviderOutcome.of(outcome)).increment();
    long durationMs = TimeUnit.NANOSECONDS.toMillis(requestEnded - requestStarted);
    boolean stop = record(message, fence, outcome, durationMs);
    return new Next(outcome instanceof Accepted, stop ? outcome.errorCode() : null, false);
  }

  private static Duration leaseLeft(ClaimedEmail message, Instant now) {
    return Duration.between(now, message.lockedUntil());
  }

  /**
   * An unexpected exception while one message was processed: logged by class only (a message may
   * quote content) and retried as a counted failure; when it came before the provider request, the
   * claim's attempt is given back ({@code attempts} counts provider requests).
   */
  private void unexpectedFailure(ClaimedEmail message, RuntimeException unexpected) {
    LOG.atError()
        .setMessage("Email processing failed unexpectedly; the message is retried")
        .addKeyValue("kind", message.kind().name())
        .addKeyValue("errorClass", unexpected.getClass().getSimpleName())
        .addKeyValue("requestMade", requestMade)
        .log();
    Instant now = clock.instant();
    retry(
        message,
        message.fence(properties.worker().instanceId()),
        true,
        retryPolicy.afterCountedFailure(message.retryStep() + 1, now),
        EmailErrorCodes.UNEXPECTED_FAILURE,
        now,
        requestMade,
        // An exception after the request (the sender's, or the outcome write's) loses the answer
        requestMade);
  }

  /**
   * Records the provider's answer for one message.
   *
   * @return whether the outcome starts a hold, so the tick stops
   */
  private boolean record(ClaimedEmail message, Fence fence, SendOutcome outcome, long durationMs) {
    Instant now = clock.instant();
    switch (outcome) {
      case Accepted accepted -> {
        boolean held =
            repository.markSent(fence, sender.provider(), accepted.providerMessageId(), now);
        holds.accepted();
        if (held) {
          boolean idMissing = accepted.providerMessageId() == null;
          // An accepted message without the provider's ID is still sent and never retried; the
          // row's code and the counter's reason say so (review L2)
          meters.count(
              message.kind(),
              Outcome.SENT,
              idMissing ? EmailMessageRepository.PROVIDER_ID_MISSING : null);
          if (idMissing) {
            LOG.atWarn()
                .setMessage("Email accepted without a provider message ID")
                .addKeyValue("kind", message.kind().name())
                .addKeyValue("errorCode", EmailMessageRepository.PROVIDER_ID_MISSING)
                .log();
          }
          LOG.atInfo()
              .setMessage("Email sent")
              .addKeyValue("kind", message.kind().name())
              .addKeyValue("organizationId", message.organizationId())
              .addKeyValue("attempt", message.attempts())
              .addKeyValue("durationMs", durationMs)
              .addKeyValue("providerIdPresent", accepted.providerMessageId() != null)
              .log();
        } else {
          fencedOutcome(message);
        }
        return false;
      }
      case Retryable retryable -> {
        // A timeout, a deadline abort or a lost connection after the request leaves the outcome
        // unknown: the provider may have accepted it (core re-review N1)
        retry(
            message,
            fence,
            true,
            retryPolicy.afterCountedFailure(message.retryStep() + 1, now),
            retryable.errorCode(),
            now,
            true,
            EmailErrorCodes.OUTCOME_UNKNOWN.contains(retryable.errorCode()));
        return false;
      }
      case RateLimited limited -> {
        // Shared backpressure (D-E61): the team's limit may be used up by another environment, so
        // the instance, not only the message, waits until the message is due again
        Instant dueAgain = retryPolicy.afterRateLimit(limited.retryAfter(), now);
        retry(message, fence, false, dueAgain, limited.errorCode(), now);
        holds.rateLimited(dueAgain, now);
        return true;
      }
      case ConcurrentRequest concurrent -> {
        retry(
            message,
            fence,
            false,
            retryPolicy.afterConcurrentRequest(now),
            concurrent.errorCode(),
            now);
        return false;
      }
      case Rejected rejected -> {
        FailureReason reason =
            EmailErrorCodes.IDEMPOTENCY_CONFLICT.equals(rejected.errorCode())
                ? FailureReason.PROVIDER_IDEMPOTENCY_CONFLICT
                : FailureReason.PROVIDER_REJECTED;
        boolean held = repository.failClaimed(fence, reason, sender.provider(), now);
        recordTerminal(held, message, Outcome.FAILED, reason.name());
        if (held && reason == FailureReason.PROVIDER_IDEMPOTENCY_CONFLICT) {
          LOG.atError()
              .setMessage(
                  "Email provider refused a retry as an idempotency conflict; the original request"
                      + " may have been sent")
              .addKeyValue("kind", message.kind().name())
              .log();
        }
        return false;
      }
      case QuotaExhausted quota -> {
        releaseAfterAnswer(message, fence, quota.errorCode());
        holds.quotaExhausted(quota.window(), now);
        return true;
      }
      case ProviderAuthFailure auth -> {
        releaseAfterAnswer(message, fence, auth.errorCode());
        holds.authFailed(now, auth.status());
        return true;
      }
    }
  }

  private void retry(
      ClaimedEmail message,
      Fence fence,
      boolean counted,
      Instant availableAt,
      String errorCode,
      Instant now) {
    retry(message, fence, counted, availableAt, errorCode, now, true, false);
  }

  /**
   * @param afterRequest whether a provider request was made
   * @param outcomeUnknown whether that request may have been accepted without an answer saying so
   */
  private void retry(
      ClaimedEmail message,
      Fence fence,
      boolean counted,
      Instant availableAt,
      String errorCode,
      Instant now,
      boolean afterRequest,
      boolean outcomeUnknown) {
    // The safety stop bounds counted failures only (review L1): rate limits and concurrent
    // requests are bounded by the deadline, however many there are
    if (counted && retryPolicy.countedFailuresExhausted(message.retryStep() + 1)) {
      boolean held =
          afterRequest
              ? repository.failClaimed(
                  fence, FailureReason.MAX_ATTEMPTS, sender.provider(), outcomeUnknown, now)
              : repository.failClaimed(fence, FailureReason.MAX_ATTEMPTS, null, now);
      recordTerminal(held, message, Outcome.FAILED, FailureReason.MAX_ATTEMPTS.name());
      return;
    }
    Optional<EmailMessageState> next;
    if (!afterRequest) {
      next = repository.scheduleRetryWithoutRequest(fence, availableAt, errorCode, now);
    } else if (outcomeUnknown) {
      next = repository.scheduleRetryOutcomeUnknown(fence, availableAt, errorCode, now);
    } else {
      next = repository.scheduleRetry(fence, availableAt, counted, errorCode, now);
    }
    next.ifPresentOrElse(
        state -> {
          if (state == EmailMessageState.FAILED) {
            meters.count(message.kind(), Outcome.FAILED, FailureReason.EXPIRED.name());
            logFailed(message, FailureReason.EXPIRED.name());
          } else {
            meters.count(message.kind(), Outcome.RETRIED, null);
            LOG.atInfo()
                .setMessage("Email retry scheduled")
                .addKeyValue("kind", message.kind().name())
                .addKeyValue("organizationId", message.organizationId())
                .addKeyValue("attempt", message.attempts())
                .addKeyValue("errorCode", errorCode)
                .addKeyValue("counted", counted)
                .log();
          }
        },
        () -> fencedOutcome(message));
  }

  /**
   * Releases the current message unchanged after an answer that holds the instance (a quota or an
   * authentication answer); it says nothing about an earlier request, so an unknown outcome stays.
   */
  private void releaseAfterAnswer(ClaimedEmail message, Fence fence, String code) {
    repository
        .releaseUnchanged(fence, code, clock.instant())
        .ifPresentOrElse(
            state -> {
              if (state == EmailMessageState.FAILED) {
                meters.count(message.kind(), Outcome.FAILED, FailureReason.EXPIRED.name());
                logFailed(message, FailureReason.EXPIRED.name());
              }
            },
            () -> fencedOutcome(message));
  }

  /**
   * A database failure aborted the tick: the messages it had claimed but not reached go back
   * unchanged (no request was made, nothing counted), so lease recovery does not count them as
   * crashed attempts. Best effort: when the database is still unavailable the rest is left to the
   * recovery.
   */
  private void releaseAfterAbort(List<ClaimedEmail> messages) {
    String owner = properties.worker().instanceId();
    for (ClaimedEmail message : messages) {
      try {
        repository.releaseUnchanged(message.fence(owner), TICK_ABORTED, clock.instant());
      } catch (RuntimeException stillUnavailable) {
        LOG.atWarn()
            .setMessage("Email messages of a failed tick are left to lease recovery")
            .addKeyValue("count", messages.size())
            .addKeyValue("errorClass", stillUnavailable.getClass().getSimpleName())
            .log();
        return;
      }
    }
  }

  private void releaseUnchanged(List<ClaimedEmail> messages, String code) {
    String owner = properties.worker().instanceId();
    for (ClaimedEmail message : messages) {
      repository
          .releaseUnchanged(message.fence(owner), code, clock.instant())
          .ifPresentOrElse(
              state -> {
                if (state == EmailMessageState.FAILED) {
                  meters.count(message.kind(), Outcome.FAILED, FailureReason.EXPIRED.name());
                  logFailed(message, FailureReason.EXPIRED.name());
                }
              },
              () -> fencedOutcome(message));
    }
  }

  private void recordTerminal(boolean held, ClaimedEmail message, Outcome outcome, String reason) {
    if (!held) {
      fencedOutcome(message);
      return;
    }
    meters.count(message.kind(), outcome, reason);
    if (outcome == Outcome.FAILED) {
      logFailed(message, reason);
    } else {
      LOG.atInfo()
          .setMessage("Email cancelled")
          .addKeyValue("kind", message.kind().name())
          .addKeyValue("organizationId", message.organizationId())
          .addKeyValue("reason", reason)
          .log();
    }
  }

  private void logFailed(ClaimedEmail message, String reason) {
    LOG.atWarn()
        .setMessage("Email failed")
        .addKeyValue("kind", message.kind().name())
        .addKeyValue("organizationId", message.organizationId())
        .addKeyValue("attempt", message.attempts())
        .addKeyValue("reason", reason)
        .log();
  }

  private void fencedOutcome(ClaimedEmail message) {
    fenced.increment();
    LOG.atWarn()
        .setMessage("Email outcome dropped: the message's lease was lost")
        .addKeyValue("kind", message.kind().name())
        .log();
  }

  private void countHousekeeping(Transition transition) {
    if (transition.state() == EmailMessageState.FAILED) {
      // EXPIRED, or MAX_ATTEMPTS when a crashed attempt reached the safety stop
      meters.count(transition.kind(), Outcome.FAILED, transition.errorCode());
    } else if (transition.state() == EmailMessageState.RETRY_SCHEDULED) {
      meters.count(transition.kind(), Outcome.RETRIED, null);
    } else if (transition.state() == EmailMessageState.CANCELLED) {
      // RECIPIENT_DELETED: the rest of an erasure that found the row sending
      meters.count(transition.kind(), Outcome.CANCELLED, transition.errorCode());
    }
  }

  // ==================== HELPERS ====================

  /** The stored envelope, or null when it cannot be decrypted or decoded (logged, no content). */
  private EmailEnvelope envelope(ClaimedEmail message) {
    try {
      return EmailContentCodec.decode(cipher.decrypt(message.id(), message.content()));
    } catch (IllegalStateException unreadable) {
      LOG.atError()
          .setMessage("Email content cannot be read; the message fails")
          .addKeyValue("kind", message.kind().name())
          .addKeyValue("keyVersion", message.content().keyVersion())
          .log();
      return null;
    }
  }

  /**
   * Waits until {@code min-send-interval} has passed since this instance's last send.
   *
   * @return false when interrupted (the interrupt flag is restored)
   */
  private boolean paced() {
    Duration interval = properties.worker().minSendInterval();
    if (!sentBefore || interval.isZero()) {
      return true;
    }
    long remaining = interval.toNanos() - (nanoTime.getAsLong() - lastSendNanos);
    if (remaining <= 0) {
      return true;
    }
    try {
      pause.pause(Duration.ofNanos(remaining));
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static EmailSendContext sendContext(ClaimedEmail message, Instant now) {
    return new EmailSendContext(
        message.id(),
        message.kind(),
        message.organizationId(),
        message.recipientUserId(),
        message.recipientAddress(),
        message.subjectId(),
        message.subjectFingerprint(),
        now);
  }

  private int housekeepingBatch() {
    return Math.min(
        EmailMessageRepository.MAX_HOUSEKEEPING_BATCH, properties.worker().batchSize() * 10);
  }

  /** Samples the queue and budget gauges at most every {@link #SAMPLE_INTERVAL}. */
  private void sampleIfDue() {
    long now = nanoTime.getAsLong();
    if (sampledBefore && now - lastSampleNanos < SAMPLE_INTERVAL.toNanos()) {
      return;
    }
    sample();
    lastSampleNanos = now;
    sampledBefore = true;
  }

  /** Samples the queue and budget gauges now. */
  void sample() {
    Instant now = clock.instant();
    lastSample.set(repository.queueSample(now));
    lastBudget.set(repository.budgetUse(now));
  }

  private void registerGauges(MeterRegistry registry) {
    for (String status : List.of("pending", "retry_scheduled", "sending")) {
      Gauge.builder(HookRelayMeters.EMAIL_QUEUE_DEPTH, lastSample, sample -> depth(sample, status))
          .description("Transactional email messages by state (pending: due), saturating")
          .tag(HookRelayMeters.STATUS, status)
          .register(registry);
    }
    Gauge.builder(HookRelayMeters.EMAIL_QUEUE_OLDEST_DUE_AGE, lastSample, this::oldestDueAge)
        .description("Seconds since the oldest due waiting email became due (0 when none is)")
        .baseUnit("seconds")
        .register(registry);
    Gauge.builder(HookRelayMeters.EMAIL_HOLD, holds, h -> h.authActive(clock.instant()) ? 1 : 0)
        .description("1 while this instance pauses email after a provider authentication failure")
        .tag(HookRelayMeters.REASON, "auth")
        .register(registry);
    Gauge.builder(HookRelayMeters.EMAIL_HOLD, holds, h -> h.quotaActive(clock.instant()) ? 1 : 0)
        .description("1 while this instance holds email because the provider quota is exhausted")
        .tag(HookRelayMeters.REASON, "quota")
        .register(registry);
    int daily = properties.budget().dailyLimit();
    if (daily > 0) {
      Gauge.builder(
              HookRelayMeters.EMAIL_BUDGET_DAILY_REMAINING,
              lastBudget,
              budget -> remaining(budget, daily, BudgetUse::sentToday))
          .description("Email budget left in the current UTC day (NaN before a sample)")
          .register(registry);
    }
    int monthly = properties.budget().monthlyLimit();
    if (monthly > 0) {
      Gauge.builder(
              HookRelayMeters.EMAIL_BUDGET_MONTHLY_REMAINING,
              lastBudget,
              budget -> remaining(budget, monthly, BudgetUse::sentInWindow))
          .description("Email budget left in the rolling 31-day window (NaN before a sample)")
          .register(registry);
    }
  }

  private static double depth(AtomicReference<QueueSample> reference, String status) {
    QueueSample sample = reference.get();
    if (sample == null) {
      return Double.NaN;
    }
    long count =
        switch (status) {
          case "pending" -> sample.pending();
          case "retry_scheduled" -> sample.retryScheduled();
          default -> sample.sending();
        };
    return Math.min(count, EmailMessageRepository.QUEUE_COUNT_CAP);
  }

  private double oldestDueAge(AtomicReference<QueueSample> reference) {
    QueueSample sample = reference.get();
    if (sample == null) {
      return Double.NaN;
    }
    if (sample.oldestDue() == null) {
      return 0;
    }
    return Math.max(0, Duration.between(sample.oldestDue(), clock.instant()).toMillis() / 1000.0);
  }

  private static double remaining(
      AtomicReference<BudgetUse> reference, int limit, ToLongFunction<BudgetUse> sent) {
    BudgetUse use = reference.get();
    if (use == null) {
      return Double.NaN;
    }
    return Math.max(0, limit - sent.applyAsLong(use) - use.reserved());
  }

  /** The holds of this instance (for tests). */
  Holds holds() {
    return holds;
  }

  private record BatchResult(int sent, boolean stop) {}

  /**
   * What follows one message: whether it was accepted, and the code under which the rest of the
   * batch is released (null to go on), from this message on or after it.
   */
  private record Next(boolean sent, String stopCode, boolean releaseCurrent) {

    static final Next CONTINUE = new Next(false, null, false);

    static Next stopAt(String code) {
      return new Next(false, code, true);
    }
  }

  /**
   * The instance-wide holds of Section 7.5, in memory: an escalating pause after provider
   * authentication failures and a quota hold. Every instance discovers them with its own request.
   */
  static final class Holds {

    private final EmailRetryPolicy policy;
    private Instant authUntil = Instant.MIN;
    private int authFailures;
    private Instant quotaUntil = Instant.MIN;
    private Instant rateLimitUntil = Instant.MIN;

    Holds(EmailRetryPolicy policy) {
      this.policy = policy;
    }

    synchronized boolean active(Instant now) {
      return authActive(now) || quotaActive(now) || rateLimitActive(now);
    }

    synchronized boolean rateLimitActive(Instant now) {
      return now.isBefore(rateLimitUntil);
    }

    synchronized boolean authActive(Instant now) {
      return now.isBefore(authUntil);
    }

    synchronized boolean quotaActive(Instant now) {
      return now.isBefore(quotaUntil);
    }

    synchronized void authFailed(Instant now, int status) {
      authFailures++;
      Duration pause = policy.authPause(authFailures);
      authUntil = now.plus(pause);
      LOG.atWarn()
          .setMessage(
              "Email sending paused: the provider refused the API key or the sending domain")
          .addKeyValue("httpStatus", status)
          .addKeyValue("pauseSeconds", pause.toSeconds())
          .addKeyValue("failuresInARow", authFailures)
          .log();
    }

    synchronized void rateLimited(Instant dueAgain, Instant now) {
      rateLimitUntil = dueAgain;
      LOG.atInfo()
          .setMessage("Email sending paused: the provider's rate limit answered")
          .addKeyValue("pauseMillis", Duration.between(now, dueAgain).toMillis())
          .log();
    }

    synchronized void accepted() {
      authFailures = 0;
    }

    synchronized void quotaExhausted(QuotaWindow window, Instant now) {
      quotaUntil =
          window == QuotaWindow.DAY
              ? policy.dailyQuotaHoldEnd(now)
              : policy.monthlyQuotaHoldEnd(now);
      LOG.atWarn()
          .setMessage("Email sending held: the provider's quota is used up")
          .addKeyValue("window", window.name())
          .addKeyValue("holdUntil", quotaUntil)
          .log();
    }

    synchronized Instant authUntil() {
      return authUntil;
    }

    synchronized Instant quotaUntil() {
      return quotaUntil;
    }

    synchronized Instant rateLimitUntil() {
      return rateLimitUntil;
    }
  }
}
