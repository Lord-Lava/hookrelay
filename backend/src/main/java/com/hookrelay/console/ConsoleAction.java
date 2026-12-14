package com.hookrelay.console;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;

/**
 * The console actions with a per-action quota ({@code docs/AUTH_PLAN.md} step A.8, G; ADR-030
 * amendment), each counted in a fixed window per authenticated subject in {@code
 * console_action_limits}. The defaults are the plan's values (approved 2026-12-05, question Q-A10);
 * {@code hookrelay.console.rate-limit.actions.<key>.limit} and {@code .window} override them.
 *
 * <p><b>Charging rule.</b> A charge-on-attempt action ({@link #chargedOnAttempt()}) is charged in
 * its own statement, committed before the operation's transaction begins, so a failed attempt still
 * counts and no request holds two pool connections. Every other action is charged as the first
 * statement inside the operation's transaction, before the user and organization locks, and rolls
 * back with it, so only an operation that commits counts (Section 5.6, "Combined order").
 *
 * <p>The billing actions {@code spend-cap-change}, {@code trial-start}, {@code subscription-cancel}
 * and {@code plan-change} are added with their defaults by the billing steps that charge them
 * ({@code docs/BILLING_PLAN.md} B.3 and B.6), so that an unknown action key keeps failing start-up.
 */
public enum ConsoleAction {

  /** {@code POST /v1/console/organizations}, per user: 5 per 24 h. */
  ORGANIZATION_CREATE("organization-create", Subject.USER, 5, Duration.ofHours(24), false),

  /** {@code POST /v1/console/organizations/{organizationId}/invitations}: 30 per hour. */
  INVITATION_CREATE("invitation-create", Subject.ORGANIZATION, 30, Duration.ofHours(1), false),

  /**
   * The same creation, per inviting user: 50 per 24 h, charged on success after {@code
   * invitation-create} ({@code docs/EMAIL_PLAN.md} Section 15, decision D-E23): every invitation
   * now sends an email, so one compromised account cannot spread invitation mail over many
   * organizations.
   */
  INVITATION_EMAIL_USER("invitation-email-user", Subject.USER, 50, Duration.ofHours(24), false),

  /**
   * {@code POST /v1/console/invitations/accept}, per user: 20 per hour, charged on attempt so that
   * failed token guesses count.
   */
  INVITATION_ACCEPT("invitation-accept", Subject.USER, 20, Duration.ofHours(1), true),

  /** {@code POST /v1/console/projects/{projectId}/api-keys}, per project: 30 per hour. */
  API_KEY_CREATE("api-key-create", Subject.PROJECT, 30, Duration.ofHours(1), false),

  /**
   * A console secret rotation ({@code POST .../endpoints/{endpointId}/rotate-secret}), per project:
   * 30 per hour; the machine API's rotations are not charged.
   */
  ENDPOINT_SECRET_ROTATE("endpoint-secret-rotate", Subject.PROJECT, 30, Duration.ofHours(1), false),

  /**
   * {@code DELETE /v1/console/me}, per user: 3 per 24 h, charged on attempt, before the live
   * Keycloak lookup: a successful deletion ends the user's console access, so only refused attempts
   * (a sole owner's 409) can repeat, and each costs a Keycloak Admin round trip and the locks of
   * transaction 1.
   */
  ACCOUNT_DELETE("account-delete", Subject.USER, 3, Duration.ofHours(24), true),

  /**
   * {@code POST /v1/console/organizations/{organizationId}/deactivate}: 3 per 24 h, charged on
   * success. A refused attempt makes no outbound call (the organization lock and a name comparison,
   * bounded by the request window), and charging it would lock an owner out for a day after three
   * mistyped confirmation names; since a deactivation ends the organization's console access, the
   * quota bounds repeated deactivations after an operator's reactivation.
   */
  ORGANIZATION_DEACTIVATE(
      "organization-deactivate", Subject.ORGANIZATION, 3, Duration.ofHours(24), false),

  /**
   * A checkout of {@code docs/BILLING_PLAN.md} B.5 ({@code POST .../billing/checkouts}), per
   * organization: 10 per hour, charged on attempt (each attempt calls the payment provider).
   * Defined here so that B.5 only calls the limiter; no Phase A route charges it.
   */
  CHECKOUT_START("checkout-start", Subject.ORGANIZATION, 10, Duration.ofHours(1), true);

  /** Whose quota an action counts against: always an authenticated ID, never request content. */
  public enum Subject {
    /** The console request's user ({@code users.id}). */
    USER,
    /** The authorized organization. */
    ORGANIZATION,
    /** The authorized project. */
    PROJECT
  }

  private final String key;
  private final Subject subject;
  private final int defaultLimit;
  private final Duration defaultWindow;
  private final boolean chargedOnAttempt;

  ConsoleAction(
      String key,
      Subject subject,
      int defaultLimit,
      Duration defaultWindow,
      boolean chargedOnAttempt) {
    this.key = key;
    this.subject = subject;
    this.defaultLimit = defaultLimit;
    this.defaultWindow = defaultWindow;
    this.chargedOnAttempt = chargedOnAttempt;
  }

  /**
   * The action's name in configuration ({@code hookrelay.console.rate-limit.actions.<key>}) and in
   * {@code console_action_limits.action}.
   */
  public String key() {
    return key;
  }

  /** Whose quota the action counts against. */
  public Subject subject() {
    return subject;
  }

  /** The plan's limit per window. */
  public int defaultLimit() {
    return defaultLimit;
  }

  /** The plan's window. */
  public Duration defaultWindow() {
    return defaultWindow;
  }

  /**
   * Whether the action is charged before its operation's transaction (charge-on-attempt), rather
   * than inside it (charge-on-success).
   */
  public boolean chargedOnAttempt() {
    return chargedOnAttempt;
  }

  /** The action whose {@link #key()} is {@code key}. */
  public static Optional<ConsoleAction> ofKey(String key) {
    return Arrays.stream(values()).filter(action -> action.key.equals(key)).findFirst();
  }
}
