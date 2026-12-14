package com.hookrelay.auth.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.keycloak.KeycloakAdminUnavailableException;
import com.hookrelay.auth.keycloak.KeycloakUser;
import com.hookrelay.auth.user.UserOffboardingRepository.LockedUser;
import com.hookrelay.auth.user.UserOffboardingRepository.PendingDeletion;
import com.hookrelay.auth.user.UserOffboardingRepository.StoredAddress;
import com.hookrelay.auth.user.UserOffboardingService.Outcome;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.notification.application.EmailNotificationService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unit tests for {@link UserOffboardingService} ({@code docs/AUTH_PLAN.md} step A.7, H.1): the
 * order of the phases, which address reaches {@link OrganizationOffboardingPort}, the outcomes of
 * every Keycloak answer, and that no Keycloak call runs inside a transaction. The transactions are
 * those of a recording {@link PlatformTransactionManager} that marks the thread transactional
 * between begin and end, as the real one does; every Keycloak answer records that flag.
 */
@ExtendWith(MockitoExtension.class)
class UserOffboardingServiceTest {

  private static final UUID USER = UUID.fromString("5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f");
  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final String SUBJECT = "0b9c6f1e-3a52-4b0e-9a57-6f3f1f2d8c41";
  private static final String ADDRESS = "dev@example.com";
  private static final KeycloakUser VERIFIED = new KeycloakUser("Dev@Example.com", true, "Dev");
  private static final KeycloakUser UNVERIFIED = new KeycloakUser("Dev@Example.com", false, "Dev");
  private static final LockedUser ACTIVE = new LockedUser(UserStatus.ACTIVE, ADDRESS, true, false);
  private static final LockedUser PENDING_UNCONFIRMED =
      new LockedUser(UserStatus.DELETION_PENDING, ADDRESS, false, false);
  private static final LockedUser PENDING_CONFIRMED =
      new LockedUser(UserStatus.DELETION_PENDING, ADDRESS, true, true);

  @Mock private UserOffboardingRepository users;
  @Mock private OrganizationOffboardingPort organizations;
  @Mock private KeycloakAdminClient keycloak;
  @Mock private ConsoleActionLimiter actionLimiter;
  @Mock private EmailNotificationService emails;

  private final List<Boolean> transactionDuringKeycloakCall = new ArrayList<>();
  private RecordingTransactions transactions;
  private UserOffboardingService service;

  @BeforeEach
  void setUp() {
    transactions = new RecordingTransactions();
    service =
        new UserOffboardingService(
            users,
            organizations,
            keycloak,
            new TransactionTemplate(transactions),
            actionLimiter,
            emails);
  }

  @AfterEach
  void tearDown() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    // AGENTS.md rule 9: no Keycloak call while a transaction is open
    assertThat(transactionDuringKeycloakCall).doesNotContain(true);
  }

  // ==================== QUOTA TESTS (STEP A.8) ====================

  @Test
  void givenDeletion_whenRequested_thenQuotaChargedOnAttemptBeforeTheLiveLookup() {
    // Given
    List<Boolean> transactionDuringCharge = new ArrayList<>();
    doAnswer(
            invocation -> {
              transactionDuringCharge.add(
                  TransactionSynchronizationManager.isActualTransactionActive());
              return null;
            })
        .when(actionLimiter)
        .acquire(ConsoleAction.ACCOUNT_DELETE, USER);
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER))
        .thenReturn(Optional.of(ACTIVE))
        .thenReturn(Optional.of(PENDING_CONFIRMED));
    when(users.syncLiveAddress(USER, VERIFIED.email(), true))
        .thenReturn(new StoredAddress(ADDRESS, true));
    when(organizations.lockAndRemoveMemberships(USER, ADDRESS)).thenReturn(List.of());
    deletes(true);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    service.requestDeletion(USER, SUBJECT);

    // Then: the charge first, on its own (no transaction yet), then the Keycloak lookup, then
    // transaction 1's user row
    InOrder order = inOrder(actionLimiter, keycloak, users);
    order.verify(actionLimiter).acquire(ConsoleAction.ACCOUNT_DELETE, USER);
    order.verify(keycloak).getUser(SUBJECT);
    order.verify(users).lock(USER);
    assertThat(transactionDuringCharge).containsExactly(false);
  }

  @Test
  void givenDeletionQuotaUsed_whenRequested_thenRateLimitedBeforeKeycloakAndAnyTransaction() {
    // Given
    doThrow(new ConsoleRateLimitedException(7200))
        .when(actionLimiter)
        .acquire(ConsoleAction.ACCOUNT_DELETE, USER);

    // When / Then: Keycloak not asked, nothing locked or changed, no transaction begun
    assertThatThrownBy(() -> service.requestDeletion(USER, SUBJECT))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(keycloak, users, organizations);
    assertThat(transactions.outcomes).isEmpty();
  }

  // ==================== REQUEST TESTS ====================

  @Test
  void givenVerifiedLiveAddress_whenRequestDeletion_thenPhasesInOrderAndDeleted() {
    // Given
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER))
        .thenReturn(Optional.of(ACTIVE))
        .thenReturn(Optional.of(PENDING_CONFIRMED));
    when(users.syncLiveAddress(USER, VERIFIED.email(), true))
        .thenReturn(new StoredAddress(ADDRESS, true));
    when(organizations.lockAndRemoveMemberships(USER, ADDRESS)).thenReturn(List.of());
    deletes(true);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    Outcome outcome = service.requestDeletion(USER, SUBJECT);

    // Then: live lookup, transaction 1, Keycloak deletion, transaction 2 with the sweep
    assertThat(outcome).isEqualTo(Outcome.DELETED);
    InOrder order = inOrder(keycloak, users, organizations);
    order.verify(keycloak).getUser(SUBJECT);
    order.verify(users).lock(USER);
    order.verify(users).syncLiveAddress(USER, VERIFIED.email(), true);
    order.verify(organizations).lockAndRemoveMemberships(USER, ADDRESS);
    order.verify(users).markDeletionPending(USER, true);
    order.verify(keycloak).deleteUser(SUBJECT);
    order.verify(users).lock(USER);
    order.verify(organizations).revokeOpenInvitations(USER, ADDRESS);
    order.verify(users).finalizeDeletion(USER);
    assertThat(transactions.outcomes).containsExactly("commit", "commit");
    assertThat(transactionDuringKeycloakCall).hasSize(2);
  }

  @Test
  void givenUnverifiedLiveAddress_whenRequestDeletion_thenOtherOrganizationsUntouched() {
    // Given: Keycloak holds the address unverified
    liveUser(Optional.of(UNVERIFIED));
    when(users.lock(USER))
        .thenReturn(Optional.of(ACTIVE))
        .thenReturn(Optional.of(new LockedUser(UserStatus.DELETION_PENDING, ADDRESS, false, true)));
    when(users.syncLiveAddress(USER, UNVERIFIED.email(), false))
        .thenReturn(new StoredAddress(ADDRESS, false));
    when(organizations.lockAndRemoveMemberships(USER, null)).thenReturn(List.of());
    deletes(true);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    Outcome outcome = service.requestDeletion(USER, SUBJECT);

    // Then: no address reaches the port, nothing is swept
    assertThat(outcome).isEqualTo(Outcome.DELETED);
    verify(organizations).lockAndRemoveMemberships(USER, null);
    verify(organizations, never()).revokeOpenInvitations(any(), anyString());
  }

  @Test
  void givenSoleOwner_whenRequestDeletion_thenBlockedRolledBackAndKeycloakUntouched() {
    // Given
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER)).thenReturn(Optional.of(ACTIVE));
    when(users.syncLiveAddress(USER, VERIFIED.email(), true))
        .thenReturn(new StoredAddress(ADDRESS, true));
    when(organizations.lockAndRemoveMemberships(USER, ADDRESS)).thenReturn(List.of(ORGANIZATION));

    // When / Then: 409 naming the organization; transaction 1 rolled back
    assertThatThrownBy(() -> service.requestDeletion(USER, SUBJECT))
        .isInstanceOfSatisfying(
            AccountDeletionBlockedException.class,
            blocked -> assertThat(blocked.organizationIds()).containsExactly(ORGANIZATION));
    assertThat(transactions.outcomes).containsExactly("rollback");
    verify(users, never()).markDeletionPending(any(), anyBoolean());
    verify(keycloak, never()).deleteUser(anyString());
  }

  @Test
  void givenKeycloakUnreachable_whenRequestDeletion_thenPendingUnconfirmedWithoutDelete() {
    // Given
    when(keycloak.getUser(SUBJECT))
        .thenAnswer(invocation -> {
          recordTransaction();
          throw new KeycloakAdminUnavailableException("status 503");
        });
    when(users.lock(USER)).thenReturn(Optional.of(ACTIVE));
    when(organizations.lockAndRemoveMemberships(USER, null)).thenReturn(List.of());

    // When
    Outcome outcome = service.requestDeletion(USER, SUBJECT);

    // Then: the stored address is not trusted; the job finishes the deletion
    assertThat(outcome).isEqualTo(Outcome.DELETION_PENDING);
    verify(users, never()).syncLiveAddress(any(), any(), anyBoolean());
    verify(users).markDeletionPending(USER, false);
    verify(keycloak, never()).deleteUser(anyString());
    verify(users, never()).finalizeDeletion(any());
  }

  @Test
  void givenKeycloakUserGone_whenRequestDeletion_thenFinalizedWithoutDeleteCall() {
    // Given: Keycloak has no such user (404)
    liveUser(Optional.empty());
    when(users.lock(USER))
        .thenReturn(Optional.of(ACTIVE))
        .thenReturn(Optional.of(PENDING_UNCONFIRMED));
    when(organizations.lockAndRemoveMemberships(USER, null)).thenReturn(List.of());
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    Outcome outcome = service.requestDeletion(USER, SUBJECT);

    // Then
    assertThat(outcome).isEqualTo(Outcome.DELETED);
    verify(users).markDeletionPending(USER, false);
    verify(keycloak, never()).deleteUser(anyString());
    verify(organizations, never()).revokeOpenInvitations(any(), anyString());
  }

  @Test
  void givenKeycloakDeleteFails_whenRequestDeletion_thenDeletionPending() {
    // Given
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER)).thenReturn(Optional.of(ACTIVE));
    when(users.syncLiveAddress(USER, VERIFIED.email(), true))
        .thenReturn(new StoredAddress(ADDRESS, true));
    when(organizations.lockAndRemoveMemberships(USER, ADDRESS)).thenReturn(List.of());
    when(keycloak.deleteUser(SUBJECT))
        .thenAnswer(invocation -> {
          recordTransaction();
          throw new KeycloakAdminUnavailableException("request failed");
        });

    // When
    Outcome outcome = service.requestDeletion(USER, SUBJECT);

    // Then: confirmed and pending; transaction 2 waits for the job
    assertThat(outcome).isEqualTo(Outcome.DELETION_PENDING);
    verify(users).markDeletionPending(USER, true);
    verify(users, never()).finalizeDeletion(any());
    assertThat(transactions.outcomes).containsExactly("commit");
  }

  @Test
  void givenInactiveUser_whenRequestDeletion_thenConsoleUserInactiveException() {
    // Given: a concurrent deletion moved the row on
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER)).thenReturn(Optional.of(PENDING_CONFIRMED));

    // When / Then
    assertThatThrownBy(() -> service.requestDeletion(USER, SUBJECT))
        .isInstanceOf(ConsoleUserInactiveException.class);
    verifyNoInteractions(organizations);
    verify(keycloak, never()).deleteUser(anyString());
  }

  @Test
  void givenActiveTransaction_whenRequestDeletion_thenRefusedBeforeKeycloak() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When / Then
    assertThatThrownBy(() -> service.requestDeletion(USER, SUBJECT))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(keycloak, users, organizations);
  }

  // ==================== RETRY TESTS ====================

  @Test
  void givenUnconfirmedPendingAndKeycloak404_whenRetry_thenFinalizedWithoutRevocation() {
    // Given
    liveUser(Optional.empty());
    when(users.lock(USER)).thenReturn(Optional.of(PENDING_UNCONFIRMED));
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    boolean finalized = service.retry(pending(false));

    // Then: another holder's invitations stay as they are
    assertThat(finalized).isTrue();
    verify(keycloak, never()).deleteUser(anyString());
    verifyNoInteractions(organizations);
  }

  @Test
  void
      givenUnconfirmedPendingAndVerifiedLiveAddress_whenRetry_thenConfirmedAndRevokedBeforeDelete() {
    // Given
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER))
        .thenReturn(Optional.of(PENDING_UNCONFIRMED))
        .thenReturn(Optional.of(PENDING_CONFIRMED));
    when(users.confirmPendingAddress(USER, VERIFIED.email(), true))
        .thenReturn(Optional.of(new StoredAddress(ADDRESS, true)));
    deletes(true);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    boolean finalized = service.retry(pending(false));

    // Then: the confirmation and its revocation commit before the Keycloak deletion
    assertThat(finalized).isTrue();
    InOrder order = inOrder(keycloak, users, organizations);
    order.verify(keycloak).getUser(SUBJECT);
    order.verify(users).confirmPendingAddress(USER, VERIFIED.email(), true);
    order.verify(organizations).revokeOpenInvitations(USER, ADDRESS);
    order.verify(keycloak).deleteUser(SUBJECT);
    order.verify(organizations).revokeOpenInvitations(USER, ADDRESS);
    order.verify(users).finalizeDeletion(USER);
    assertThat(transactions.outcomes).containsExactly("commit", "commit");
  }

  @Test
  void givenUnconfirmedPendingAndUnverifiedLiveAddress_whenRetry_thenConfirmedWithoutRevocation() {
    // Given
    liveUser(Optional.of(UNVERIFIED));
    when(users.lock(USER))
        .thenReturn(Optional.of(PENDING_UNCONFIRMED))
        .thenReturn(Optional.of(new LockedUser(UserStatus.DELETION_PENDING, ADDRESS, false, true)));
    when(users.confirmPendingAddress(USER, UNVERIFIED.email(), false))
        .thenReturn(Optional.of(new StoredAddress(ADDRESS, false)));
    deletes(true);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    boolean finalized = service.retry(pending(false));

    // Then
    assertThat(finalized).isTrue();
    verifyNoInteractions(organizations);
  }

  @Test
  void givenConfirmedConcurrently_whenRetryConfirms_thenSecondConfirmationSkipped() {
    // Given: another worker confirmed the row between the read and the lock
    liveUser(Optional.of(VERIFIED));
    when(users.lock(USER)).thenReturn(Optional.of(PENDING_CONFIRMED));
    deletes(false);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    boolean finalized = service.retry(pending(false));

    // Then: no second confirmation; transaction 2 sweeps the persisted address
    assertThat(finalized).isTrue();
    verify(users, never()).confirmPendingAddress(any(), any(), anyBoolean());
    verify(organizations).revokeOpenInvitations(USER, ADDRESS);
  }

  @Test
  void givenConfirmedPending_whenRetry_thenDeletedWithoutLookup() {
    // Given: phase 1 confirmed the address; a crash came before transaction 2
    when(users.lock(USER)).thenReturn(Optional.of(PENDING_CONFIRMED));
    deletes(false);
    when(users.finalizeDeletion(USER)).thenReturn(true);

    // When
    boolean finalized = service.retry(pending(true));

    // Then: Keycloak's 404 counts as deleted; the persisted address is swept
    assertThat(finalized).isTrue();
    verify(keycloak, never()).getUser(anyString());
    verify(organizations).revokeOpenInvitations(USER, ADDRESS);
  }

  @Test
  void givenKeycloakUnavailable_whenRetry_thenThrowsAndNothingFinalized() {
    // Given
    when(keycloak.deleteUser(SUBJECT))
        .thenAnswer(invocation -> {
          recordTransaction();
          throw new KeycloakAdminUnavailableException("status 503");
        });

    // When / Then
    assertThatThrownBy(() -> service.retry(pending(true)))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    verifyNoInteractions(users, organizations);
  }

  @Test
  void givenAlreadyFinalized_whenRetry_thenFalseAndRowUntouched() {
    // Given: a second worker finalized it first
    deletes(false);
    when(users.lock(USER))
        .thenReturn(Optional.of(new LockedUser(UserStatus.DELETED, null, false, false)));

    // When
    boolean finalized = service.retry(pending(true));

    // Then
    assertThat(finalized).isFalse();
    verify(users, never()).finalizeDeletion(any());
    verifyNoInteractions(organizations);
  }

  // ==================== HELPERS ====================

  private void liveUser(Optional<KeycloakUser> user) {
    when(keycloak.getUser(SUBJECT))
        .thenAnswer(invocation -> {
          recordTransaction();
          return user;
        });
  }

  private void deletes(boolean existed) {
    when(keycloak.deleteUser(SUBJECT))
        .thenAnswer(invocation -> {
          recordTransaction();
          return existed;
        });
  }

  private void recordTransaction() {
    transactionDuringKeycloakCall.add(
        TransactionSynchronizationManager.isActualTransactionActive());
  }

  private static PendingDeletion pending(boolean confirmed) {
    return new PendingDeletion(
        USER, SUBJECT, confirmed, Instant.parse("2026-12-01T10:00:00Z"), false);
  }

  /** Marks the thread transactional from begin to end and records each end. */
  private static final class RecordingTransactions implements PlatformTransactionManager {

    private final List<String> outcomes = new ArrayList<>();

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      return new SimpleTransactionStatus(true);
    }

    @Override
    public void commit(TransactionStatus status) {
      TransactionSynchronizationManager.setActualTransactionActive(false);
      outcomes.add(status.isRollbackOnly() ? "rollback" : "commit");
    }

    @Override
    public void rollback(TransactionStatus status) {
      TransactionSynchronizationManager.setActualTransactionActive(false);
      outcomes.add("rollback");
    }
  }
}
