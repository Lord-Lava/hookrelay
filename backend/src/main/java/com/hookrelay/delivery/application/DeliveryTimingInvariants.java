package com.hookrelay.delivery.application;

import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;

/**
 * Refuses to start the dispatcher with timing or sizing that breaks the execution model (ADR-017).
 *
 * <p>Registered by {@link DeliveryDispatcherConfiguration}, so it exists only when {@code
 * hookrelay.delivery.dispatcher.enabled=true}. Every rule is checked and all violations are
 * reported together in one {@link IllegalStateException}. Messages name configuration keys and
 * their values only.
 *
 * <ol>
 *   <li>A claim can prepare and then run its attempt within its lease: {@code attempt budget +
 *       preparation margin <= lease-duration} ({@link #minimumLease}). The attempt budget ({@link
 *       #attemptBudget}, {@code connect-timeout + handshake-timeout + total-timeout + 5 s}) is the
 *       longest an attempt can run plus the slack for recording its result; an attempt that
 *       outlived its lease would be rescheduled by lease recovery while still running, its late
 *       result discarded by the lease fence and the webhook sent again. The budget is also enforced
 *       per attempt at run time: the worker starts an attempt only while at least the budget of its
 *       lease remains ({@code DeliveryStore.startAttempt}) and otherwise hands the claim back with
 *       {@code LEASE_BUDGET_EXHAUSTED}. The lease starts at the claim, before the worker's
 *       preparation (delivery, body and endpoint reads, decryption, signing and the {@code
 *       startAttempt} transaction), so a lease of exactly the budget would hand back every claim
 *       (CodeRabbit PR #26 review, issue 1). The preparation margin ({@link #preparationMargin}) is
 *       the larger of 5 s and {@value #PREPARATION_CONNECTION_WAITS} x {@code
 *       spring.datasource.hikari.connection-timeout}: preparation takes a pooled connection {@value
 *       #PREPARATION_CONNECTION_WAITS} times, and each may wait up to that timeout and still
 *       succeed. With the defaults (2 s pool wait) the lease must be at least 21 s + 8 s = 29 s;
 *       the default 60 s leaves 31 s.
 *   <li>{@code response-timeout <= total-timeout}: the per-read bound must not outlast the attempt
 *       bound.
 *   <li>{@code transport.max-connections >= dispatcher.max-concurrent-claims}: every worker can get
 *       a connection without waiting.
 *   <li>{@code spring.task.scheduling.pool.size >= 4}: the outbox publisher, the dispatcher poll,
 *       lease recovery and horizon expiry each have their own scheduler thread.
 * </ol>
 */
public class DeliveryTimingInvariants implements InitializingBean {

  private static final Logger LOG = LoggerFactory.getLogger(DeliveryTimingInvariants.class);

  /** Slack between the longest possible attempt and the lease expiry. */
  static final Duration LEASE_SAFETY_MARGIN = Duration.ofSeconds(5);

  /**
   * Pooled-connection acquisitions between the claim and the run-time lease check: the delivery
   * read, the frozen body read, the endpoint (signing secret) read and the {@code startAttempt}
   * transaction.
   */
  static final int PREPARATION_CONNECTION_WAITS = 4;

  /**
   * Smallest preparation margin: covers decryption, signing, scheduling of the worker task and a
   * JVM pause when pool waits are short (or unknown, for a non-Hikari pool).
   */
  static final Duration MIN_PREPARATION_MARGIN = Duration.ofSeconds(5);

  /** Outbox publish, dispatch poll, lease recovery, horizon expiry. */
  static final int SCHEDULED_LOOPS = 4;

  private final DeliveryDispatcherProperties dispatcher;
  private final WebhookTransportProperties transport;
  private final TaskSchedulingProperties scheduling;
  private final Duration connectionTimeout;

  /**
   * @param connectionTimeout longest wait for a pooled database connection ({@link
   *     #connectionTimeout(DataSource)}), {@link Duration#ZERO} when unknown
   */
  public DeliveryTimingInvariants(
      DeliveryDispatcherProperties dispatcher,
      WebhookTransportProperties transport,
      TaskSchedulingProperties scheduling,
      Duration connectionTimeout) {
    this.dispatcher = dispatcher;
    this.transport = transport;
    this.scheduling = scheduling;
    this.connectionTimeout = connectionTimeout;
  }

  /**
   * The pool's {@code connection-timeout} when the {@link DataSource} is, or wraps (JDBC {@link
   * DataSource#unwrap}), a {@link HikariDataSource} (as bound from {@code
   * spring.datasource.hikari.connection-timeout}). Otherwise {@link Duration#ZERO}, which leaves
   * the preparation margin at its 5 s floor; that fallback is logged at WARN, because the floor may
   * be shorter than the real pool's wait. Called once, when the dispatcher's context starts.
   */
  static Duration connectionTimeout(DataSource dataSource) {
    SQLException unwrapFailure = null;
    try {
      if (dataSource.isWrapperFor(HikariDataSource.class)) {
        return Duration.ofMillis(dataSource.unwrap(HikariDataSource.class).getConnectionTimeout());
      }
    } catch (SQLException unwrapFailed) {
      unwrapFailure = unwrapFailed;
    }
    String reason =
        unwrapFailure == null
            ? "the DataSource is not a HikariDataSource"
            : "the DataSource could not be unwrapped to a HikariDataSource ("
                + unwrapFailure.getClass().getSimpleName()
                + ")";
    LOG.warn(
        "Delivery preparation margin uses its {} floor: {}, so"
            + " spring.datasource.hikari.connection-timeout is unknown. Check that"
            + " hookrelay.delivery.dispatcher.lease-duration covers the attempt budget plus {} x"
            + " the pool's real connection wait",
        MIN_PREPARATION_MARGIN,
        reason,
        PREPARATION_CONNECTION_WAITS);
    return Duration.ZERO;
  }

  @Override
  public void afterPropertiesSet() {
    List<String> violations = violations();
    if (!violations.isEmpty()) {
      throw new IllegalStateException(
          "Invalid delivery dispatcher configuration: " + String.join("; ", violations));
    }
  }

  /**
   * The longest an attempt can run, plus the margin for recording its result: {@code
   * connect-timeout + handshake-timeout + total-timeout + 5 s}. An attempt starts only while at
   * least this much of its lease remains; the lease must be longer by the preparation margin (rule
   * 1).
   */
  public static Duration attemptBudget(WebhookTransportProperties transport) {
    return transport
        .connectTimeout()
        .plus(transport.handshakeTimeout())
        .plus(transport.totalTimeout())
        .plus(LEASE_SAFETY_MARGIN);
  }

  /**
   * Lease a claim may spend before its attempt starts: the larger of {@value
   * #PREPARATION_CONNECTION_WAITS} x {@code connectionTimeout} and 5 s.
   */
  public static Duration preparationMargin(Duration connectionTimeout) {
    Duration waits = connectionTimeout.multipliedBy(PREPARATION_CONNECTION_WAITS);
    return waits.compareTo(MIN_PREPARATION_MARGIN) > 0 ? waits : MIN_PREPARATION_MARGIN;
  }

  /** The shortest lease rule 1 accepts: {@link #attemptBudget} plus {@link #preparationMargin}. */
  public static Duration minimumLease(
      WebhookTransportProperties transport, Duration connectionTimeout) {
    return attemptBudget(transport).plus(preparationMargin(connectionTimeout));
  }

  /** Every violated rule, in rule order; empty when the configuration is consistent. */
  List<String> violations() {
    List<String> violations = new ArrayList<>();
    Duration attemptBudget = attemptBudget(transport);
    Duration preparationMargin = preparationMargin(connectionTimeout);
    Duration minimumLease = attemptBudget.plus(preparationMargin);
    if (minimumLease.compareTo(dispatcher.leaseDuration()) > 0) {
      violations.add(
          ("hookrelay.delivery.transport.connect-timeout (%s) + handshake-timeout (%s)"
                  + " + total-timeout (%s) + %s margin = attempt budget %s, plus preparation"
                  + " margin %s (the larger of %s and %d x"
                  + " spring.datasource.hikari.connection-timeout (%s)) = %s exceeds"
                  + " hookrelay.delivery.dispatcher.lease-duration (%s)")
              .formatted(
                  transport.connectTimeout(),
                  transport.handshakeTimeout(),
                  transport.totalTimeout(),
                  LEASE_SAFETY_MARGIN,
                  attemptBudget,
                  preparationMargin,
                  MIN_PREPARATION_MARGIN,
                  PREPARATION_CONNECTION_WAITS,
                  connectionTimeout,
                  minimumLease,
                  dispatcher.leaseDuration()));
    }
    if (transport.responseTimeout().compareTo(transport.totalTimeout()) > 0) {
      violations.add(
          ("hookrelay.delivery.transport.response-timeout (%s) exceeds"
                  + " hookrelay.delivery.transport.total-timeout (%s)")
              .formatted(transport.responseTimeout(), transport.totalTimeout()));
    }
    if (transport.maxConnections() < dispatcher.maxConcurrentClaims()) {
      violations.add(
          ("hookrelay.delivery.transport.max-connections (%d) is below"
                  + " hookrelay.delivery.dispatcher.max-concurrent-claims (%d)")
              .formatted(transport.maxConnections(), dispatcher.maxConcurrentClaims()));
    }
    int schedulerThreads = scheduling.getPool().getSize();
    if (schedulerThreads < SCHEDULED_LOOPS) {
      violations.add(
          "spring.task.scheduling.pool.size (%d) is below %d (one thread per scheduled loop)"
              .formatted(schedulerThreads, SCHEDULED_LOOPS));
    }
    return violations;
  }
}
