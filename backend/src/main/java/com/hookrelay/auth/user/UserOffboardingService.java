package com.hookrelay.auth.user;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.keycloak.KeycloakAdminUnavailableException;
import com.hookrelay.auth.keycloak.KeycloakUser;
import com.hookrelay.auth.user.UserOffboardingRepository.LockedUser;
import com.hookrelay.auth.user.UserOffboardingRepository.PendingDeletion;
import com.hookrelay.auth.user.UserOffboardingRepository.StoredAddress;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.notification.application.EmailNotificationService;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes a dashboard account ({@code docs/AUTH_PLAN.md} step A.7, H.1; ADR-032) in three phases,
 * with every Keycloak call outside a database transaction (AGENTS.md rule 9; the client refuses a
 * call inside one):
 *
 * <ol start="0">
 *   <li><b>Quota and live address.</b> First the user's {@code account-delete} quota (step A.8,
 *       charge-on-attempt: its own statement, committed before anything else, so a deletion refused
 *       with 409 still counts and a repeated refusal stops before Keycloak is asked); then {@link
 *       KeycloakAdminClient#getUser}: the address Keycloak holds now ({@code 200}), no such user
 *       ({@code 404}) or Keycloak unreachable.
 *   <li><b>Transaction 1.</b> The user's row {@code FOR NO KEY UPDATE} (it must be {@code ACTIVE});
 *       with a live answer the stored address becomes the live one. Only a live-confirmed verified
 *       address takes the address lock and reaches other organizations' invitations ({@link
 *       OrganizationOffboardingPort}). A sole owner of an active organization gets 409 and nothing
 *       changes; otherwise the memberships go and the row becomes {@code DELETION_PENDING} with
 *       {@code deletion_email_confirmed} recording the live confirmation. From the commit on, every
 *       console request of the user is 401.
 *   <li><b>Keycloak deletion</b>, when Keycloak answered and still had the user.
 *   <li><b>Transaction 2</b> after a deletion or a {@code 404}: the row lock, the invitation sweep
 *       of a persisted confirmed verified address, and the anonymised {@code DELETED} row.
 * </ol>
 *
 * <p>When Keycloak cannot answer, the request ends after transaction 1 ({@link
 * Outcome#DELETION_PENDING}); {@link #retry} completes it later ({@code UserOffboardingJob}),
 * persisting a live confirmation and its invitation revocation before it deletes the Keycloak user,
 * so a crash between the deletion and transaction 2 still finalizes with the confirmed address. Two
 * retries of one user may both call Keycloak; the second gets {@code 404}, which counts as deleted,
 * and the guarded updates change the row once.
 */
public class UserOffboardingService {

  private static final Logger LOG = LoggerFactory.getLogger(UserOffboardingService.class);

  private final UserOffboardingRepository users;
  private final OrganizationOffboardingPort organizations;
  private final KeycloakAdminClient keycloak;
  private final TransactionTemplate transactions;
  private final ConsoleActionLimiter actionLimiter;
  private final EmailNotificationService emails;

  public UserOffboardingService(
      UserOffboardingRepository users,
      OrganizationOffboardingPort organizations,
      KeycloakAdminClient keycloak,
      TransactionTemplate transactions,
      ConsoleActionLimiter actionLimiter,
      EmailNotificationService emails) {
    this.users = users;
    this.organizations = organizations;
    this.keycloak = keycloak;
    this.transactions = transactions;
    this.actionLimiter = actionLimiter;
    this.emails = Objects.requireNonNull(emails, "emails");
  }

  /** How a deletion request ended. */
  public enum Outcome {
    /** The Keycloak user is gone and the row is anonymised ({@code 204}). */
    DELETED,
    /** The row is {@code DELETION_PENDING}; the job completes it ({@code 202}). */
    DELETION_PENDING
  }

  /**
   * Deletes the console request's own account.
   *
   * @param userId the user ({@code users.id})
   * @param subject its Keycloak user ID
   * @throws ConsoleRateLimitedException when the user's deletion quota is used; nothing changed
   * @throws AccountDeletionBlockedException when the user is the only owner of active
   *     organizations; nothing changed
   * @throws ConsoleUserInactiveException when the user is no longer active (a concurrent deletion)
   * @throws IllegalStateException inside a transaction
   */
  public Outcome requestDeletion(UUID userId, String subject) {
    requireNoTransaction();
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(subject, "subject");
    actionLimiter.acquire(ConsoleAction.ACCOUNT_DELETE, userId);
    LiveAddress live = liveAddress(subject);
    List<UUID> blocking =
        Objects.requireNonNull(
            transactions.execute(status -> phaseOne(status, userId, live)), "phase one");
    if (!blocking.isEmpty()) {
      throw new AccountDeletionBlockedException(blocking);
    }
    if (live.state() == LiveState.UNREACHABLE) {
      LOG.info("Account deletion pending: Keycloak could not be asked; the job retries");
      return Outcome.DELETION_PENDING;
    }
    if (live.state() == LiveState.CONFIRMED) {
      try {
        keycloak.deleteUser(subject);
      } catch (KeycloakAdminUnavailableException unavailable) {
        LOG.info(
            "Account deletion pending: the Keycloak user could not be deleted; the job retries");
        return Outcome.DELETION_PENDING;
      }
    }
    finalizeDeletion(userId);
    return Outcome.DELETED;
  }

  /**
   * One retry of a pending deletion ({@code UserOffboardingJob}, H.1 step 4).
   *
   * <ul>
   *   <li>Unconfirmed: the live address first. Keycloak unreachable: nothing changes. {@code 404}
   *       (removed in Keycloak before HookRelay confirmed it): finalized without touching other
   *       organizations' invitations. {@code 200}: the pre-delete confirmation transaction stores
   *       the live address, confirms it and, when verified, revokes its open invitations in every
   *       organization, and commits before the Keycloak deletion.
   *   <li>Then (or when confirmed before): the Keycloak deletion ({@code 404} counts as deleted)
   *       and transaction 2.
   * </ul>
   *
   * @return whether this call finalized the deletion
   * @throws KeycloakAdminUnavailableException when Keycloak cannot answer; nothing was finalized
   * @throws IllegalStateException inside a transaction
   */
  public boolean retry(PendingDeletion pending) {
    requireNoTransaction();
    if (!pending.deletionEmailConfirmed()) {
      Optional<KeycloakUser> live = keycloak.getUser(pending.subject());
      if (live.isEmpty()) {
        return finalizeDeletion(pending.id());
      }
      transactions.executeWithoutResult(status -> confirmBeforeDelete(pending.id(), live.get()));
    }
    keycloak.deleteUser(pending.subject());
    return finalizeDeletion(pending.id());
  }

  // ==================== TRANSACTIONS ====================

  /** Transaction 1; an empty list after the user became {@code DELETION_PENDING}. */
  private List<UUID> phaseOne(TransactionStatus status, UUID userId, LiveAddress live) {
    users
        .lock(userId)
        .filter(user -> user.status() == UserStatus.ACTIVE)
        .orElseThrow(ConsoleUserInactiveException::new);
    String confirmedAddress = null;
    if (live.state() == LiveState.CONFIRMED) {
      StoredAddress synced =
          users.syncLiveAddress(userId, live.user().email(), live.user().emailVerified());
      confirmedAddress = synced.verifiedAddress();
    }
    List<UUID> blocking = organizations.lockAndRemoveMemberships(userId, confirmedAddress);
    if (!blocking.isEmpty()) {
      status.setRollbackOnly();
      return blocking;
    }
    users.markDeletionPending(userId, live.state() == LiveState.CONFIRMED);
    return List.of();
  }

  /** The job's pre-delete confirmation of a deletion left unconfirmed. */
  private void confirmBeforeDelete(UUID userId, KeycloakUser live) {
    Optional<LockedUser> user = users.lock(userId);
    if (user.isEmpty()
        || user.get().status() != UserStatus.DELETION_PENDING
        || user.get().deletionEmailConfirmed()) {
      return;
    }
    users
        .confirmPendingAddress(userId, live.email(), live.emailVerified())
        .map(StoredAddress::verifiedAddress)
        .ifPresent(address -> organizations.revokeOpenInvitations(userId, address));
  }

  /**
   * Transaction 2: the sweep of a persisted confirmed verified address, then the anonymised row.
   *
   * @return whether this transaction finalized the deletion (false: already finalized)
   */
  private boolean finalizeDeletion(UUID userId) {
    Boolean finalized =
        transactions.execute(status -> {
          Optional<LockedUser> user = users.lock(userId);
          if (user.isEmpty() || user.get().status() != UserStatus.DELETION_PENDING) {
            return false;
          }
          String confirmedAddress = user.get().confirmedAddress();
          if (confirmedAddress != null) {
            organizations.revokeOpenInvitations(userId, confirmedAddress);
          }
          // The queue keeps no address of the user (docs/EMAIL_PLAN.md Section 14.2, review M5)
          emails.eraseForDeletedUser(userId, confirmedAddress);
          return users.finalizeDeletion(userId);
        });
    if (Boolean.TRUE.equals(finalized)) {
      LOG.info("Account deletion finalized: the user row is anonymised");
    }
    return Boolean.TRUE.equals(finalized);
  }

  // ==================== HELPERS ====================

  /** H.1 step 0, outside any transaction. */
  private LiveAddress liveAddress(String subject) {
    try {
      return keycloak
          .getUser(subject)
          .map(user -> new LiveAddress(LiveState.CONFIRMED, user))
          .orElse(new LiveAddress(LiveState.GONE, null));
    } catch (KeycloakAdminUnavailableException unavailable) {
      return new LiveAddress(LiveState.UNREACHABLE, null);
    }
  }

  private static void requireNoTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Account deletion calls Keycloak and must not run inside a database transaction");
    }
  }

  /** What Keycloak said about the user before transaction 1. */
  private enum LiveState {
    /** {@code 200}: the live address is known. */
    CONFIRMED,
    /** {@code 404}: Keycloak has no such user; the address cannot be confirmed. */
    GONE,
    /** Keycloak could not be asked. */
    UNREACHABLE
  }

  /**
   * The answer of H.1 step 0.
   *
   * @param state what Keycloak said
   * @param user the live user for {@link LiveState#CONFIRMED}, null otherwise
   */
  private record LiveAddress(LiveState state, KeycloakUser user) {}
}
