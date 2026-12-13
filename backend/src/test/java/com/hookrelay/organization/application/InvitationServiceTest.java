package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.console.EmailNotVerifiedException;
import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.auth.user.UserStatus;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.CancelReason;
import com.hookrelay.organization.application.InvitationService.AcceptedInvitation;
import com.hookrelay.organization.application.InvitationService.CreatedInvitation;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.domain.Invitation;
import com.hookrelay.organization.domain.InvitationAddressLock;
import com.hookrelay.organization.domain.InvitationStatus;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.InvitationRepository.LockedUser;
import com.hookrelay.organization.repository.InvitationRepository.OpenInvitation;
import com.hookrelay.organization.repository.InvitationRepository.TokenInvitation;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pure unit tests for {@link InvitationService} ({@code docs/AUTH_PLAN.md} step A.4, H): the lock
 * order of ADR-030 (creation: the address lock, then the organization lock with the caller's role
 * re-read, then the open invitation's row; acceptance: the user row, then the organization, then
 * the invitation row), H.2's rank rule on the role of an invitation that is revoked or replaced,
 * the pending limit counted after a replacement, and no write or audit row when a rule refuses.
 * Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class InvitationServiceTest {

  private static final UUID ORGANIZATION = UUID.fromString("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d");
  private static final UUID CALLER = UUID.fromString("2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e");
  private static final UUID INVITER = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e1f-2a3b4c5d6e7f");
  private static final UUID OLD = UUID.fromString("4d5e6f7a-8b9c-4d0e-9f2a-3b4c5d6e7f8a");
  private static final UUID INVITATION = UUID.fromString("5e6f7a8b-9c0d-4e1f-8a3b-4c5d6e7f8a9b");
  private static final String EMAIL = "invitee@example.com";
  private static final String TOKEN = "hri_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private static final String TOKEN_HASH =
      "c4a85a080e45514431bba44413b2b2ed2ada8748758b085db4f490636062e086";
  private static final Duration TTL = Duration.ofDays(7);
  private static final int PENDING_LIMIT = 2;
  private static final int MEMBERSHIP_LIMIT = 3;
  private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");

  @Mock private InvitationRepository invitations;
  @Mock private OrganizationRepository organizations;
  @Mock private MembershipRepository memberships;
  @Mock private OrganizationMutationGuard guard;
  @Mock private OrganizationAuditService audit;
  @Mock private InvitationTokens tokens;
  @Mock private ConsoleActionLimiter actionLimiter;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private InvitationMail mail;
  @Mock private SecurityMail security;

  private InvitationService service;

  @BeforeEach
  void setUp() {
    ConsoleProperties properties =
        new ConsoleProperties(
            false,
            null,
            null,
            new ConsoleProperties.Memberships(MEMBERSHIP_LIMIT),
            new ConsoleProperties.Invitations(TTL, PENDING_LIMIT),
            "https://app.example.com/",
            null,
            null,
            null,
            null,
            null);
    service =
        new InvitationService(
            invitations,
            organizations,
            memberships,
            guard,
            audit,
            tokens,
            properties,
            actionLimiter,
            new TransactionTemplate(transactionManager),
            mail,
            security);
  }

  private void organization() {
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", NOW)));
  }

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
  }

  // ==================== QUOTAS (STEP A.8) ====================

  @Test
  void givenCreate_whenCharged_thenOrganizationQuotaChargedBeforeTheAddressLock() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.countPending(ORGANIZATION)).thenReturn(0);
    when(tokens.generate()).thenReturn(TOKEN);
    when(invitations.insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(EMAIL),
            eq(Role.DEVELOPER),
            eq(TOKEN_HASH),
            eq(CALLER),
            eq(TTL)))
        .thenReturn(invitation(Role.DEVELOPER));

    organization();

    // When
    service.create(ORGANIZATION, EMAIL, Role.DEVELOPER);

    // Then: the action-limit rows first (charge-on-success, inside the transaction; the inviter's
    // email quota of docs/EMAIL_PLAN.md Section 15 after the organization's), then the locks
    InOrder order = inOrder(actionLimiter, invitations, guard);
    order.verify(actionLimiter).acquire(ConsoleAction.INVITATION_CREATE, ORGANIZATION);
    order.verify(actionLimiter).acquire(ConsoleAction.INVITATION_EMAIL_USER, CALLER);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(EMAIL));
    order.verify(guard).lockForCaller(ORGANIZATION);
  }

  @Test
  void givenInviterEmailQuotaUsed_whenCreate_thenRateLimitedBeforeAnyLock() {
    // Given
    caller(Role.OWNER);
    lenient()
        .doNothing()
        .when(actionLimiter)
        .acquire(ConsoleAction.INVITATION_CREATE, ORGANIZATION);
    doThrow(new ConsoleRateLimitedException(600))
        .when(actionLimiter)
        .acquire(ConsoleAction.INVITATION_EMAIL_USER, CALLER);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.DEVELOPER))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(invitations, guard, audit, tokens, mail);
  }

  @Test
  void givenRecipientCapReached_whenCreate_thenRateLimitedWithoutTokenInsertOrMail() {
    // Given: the address's caps, counted under its advisory lock (docs/EMAIL_PLAN.md Section 15)
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.countPending(ORGANIZATION)).thenReturn(0);
    when(mail.recipientLimit(ORGANIZATION, EMAIL)).thenReturn(Optional.of(Duration.ofMinutes(90)));

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.DEVELOPER))
        .isInstanceOfSatisfying(
            ConsoleRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isEqualTo(5400));
    InOrder order = inOrder(invitations, mail);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(EMAIL));
    order.verify(mail).recipientLimit(ORGANIZATION, EMAIL);
    verify(invitations, never())
        .insert(any(), any(), anyString(), any(), anyString(), any(), any());
    verify(mail, never()).queue(any(), any(), any(), any());
    verifyNoInteractions(tokens, audit);
  }

  @Test
  void givenSubSecondRecipientWait_whenCreate_thenRetryAfterAtLeastOneSecond() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.countPending(ORGANIZATION)).thenReturn(0);
    when(mail.recipientLimit(ORGANIZATION, EMAIL)).thenReturn(Optional.of(Duration.ofMillis(10)));

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.DEVELOPER))
        .isInstanceOfSatisfying(
            ConsoleRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isEqualTo(1));
  }

  @Test
  void givenCreationQuotaUsed_whenCreate_thenRateLimitedBeforeAnyLock() {
    // Given
    doThrow(new ConsoleRateLimitedException(120))
        .when(actionLimiter)
        .acquire(ConsoleAction.INVITATION_CREATE, ORGANIZATION);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.DEVELOPER))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(invitations, guard, audit, tokens);
  }

  @Test
  void givenAccept_whenCharged_thenUserQuotaChargedBeforeTheAcceptTransactionBegins() {
    // Given
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false);
    inviterHolds(Role.OWNER);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.empty());
    when(memberships.countActive(CALLER)).thenReturn(0);

    // When
    service.accept(CALLER, TOKEN);

    // Then: the charge, then the transaction, then its first lock (the user row)
    InOrder order = inOrder(actionLimiter, transactionManager, invitations);
    order.verify(actionLimiter).acquire(ConsoleAction.INVITATION_ACCEPT, CALLER);
    order.verify(transactionManager).getTransaction(any());
    order.verify(invitations).lockUser(CALLER);
    order.verify(transactionManager).commit(any());
  }

  @Test
  void givenAcceptQuotaUsed_whenAccept_thenRateLimitedAndNoTransactionBegun() {
    // Given
    doThrow(new ConsoleRateLimitedException(60))
        .when(actionLimiter)
        .acquire(ConsoleAction.INVITATION_ACCEPT, CALLER);

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(transactionManager, invitations, organizations, memberships, audit);
  }

  @Test
  void givenInvalidToken_whenAccept_thenChargedAndTransactionRolledBack() {
    // Given: a well-formed token that names no invitation
    activeUser(EMAIL, true);
    when(invitations.organizationOfToken(TOKEN_HASH)).thenReturn(Optional.empty());

    // When / Then: the guess was charged before the transaction, which rolls back
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationInvalidException.class);
    InOrder order = inOrder(actionLimiter, transactionManager);
    order.verify(actionLimiter).acquire(ConsoleAction.INVITATION_ACCEPT, CALLER);
    order.verify(transactionManager).getTransaction(any());
    order.verify(transactionManager).rollback(any());
    verify(transactionManager, never()).commit(any());
  }

  // ==================== CREATE: LOCK ORDER ====================

  @Test
  void givenOwnerReplacesOpenInvitation_whenCreate_thenAddressLockFirstAndAuditAfterEachWrite() {
    // Given: an owner, and an open admin invitation of the address
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.lockOpenForAddress(ORGANIZATION, EMAIL))
        .thenReturn(Optional.of(new OpenInvitation(OLD, Role.ADMIN)));
    when(invitations.revoke(ORGANIZATION, OLD, CALLER)).thenReturn(true);
    when(invitations.countPending(ORGANIZATION)).thenReturn(PENDING_LIMIT - 1);
    when(tokens.generate()).thenReturn(TOKEN);
    when(invitations.insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(EMAIL),
            eq(Role.DEVELOPER),
            eq(TOKEN_HASH),
            eq(CALLER),
            eq(TTL)))
        .thenReturn(invitation(Role.DEVELOPER));
    organization();

    // When
    CreatedInvitation created = service.create(ORGANIZATION, EMAIL, Role.DEVELOPER);

    // Then: address lock, organization lock, address checks, the old row, its revocation and
    // audit, the count after it, the insert and its audit (ADR-030 lock order); only the hash is
    // stored and the token is in the link's fragment
    InOrder order = inOrder(invitations, guard, audit, tokens);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(EMAIL));
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(invitations).deletionPendingFor(EMAIL);
    order.verify(invitations).activeMemberWithAddress(ORGANIZATION, EMAIL);
    order.verify(invitations).lockOpenForAddress(ORGANIZATION, EMAIL);
    order.verify(invitations).revoke(ORGANIZATION, OLD, CALLER);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.INVITATION_REVOKED,
            AuditTargetType.INVITATION,
            OLD,
            Map.of("role", "admin", "reason", "replaced"));
    order.verify(invitations).countPending(ORGANIZATION);
    order.verify(tokens).generate();
    order
        .verify(invitations)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(EMAIL),
            eq(Role.DEVELOPER),
            eq(TOKEN_HASH),
            eq(CALLER),
            eq(TTL));
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.INVITATION_CREATED,
            AuditTargetType.INVITATION,
            INVITATION,
            Map.of("role", "developer"));
    // the replaced invitation's waiting mails are cancelled; the new token goes into the mails
    // only (docs/EMAIL_PLAN.md D-E05), never into the result
    InOrder mails = inOrder(invitations, mail);
    mails.verify(invitations).revoke(ORGANIZATION, OLD, CALLER);
    mails.verify(mail).cancel(ORGANIZATION, List.of(OLD), CancelReason.TOKEN_REPLACED);
    mails.verify(mail).recipientLimit(ORGANIZATION, EMAIL);
    mails.verify(mail).queue(created.invitation(), "Acme", TOKEN, TOKEN_HASH);
    assertThat(created.toString()).doesNotContain(TOKEN);
  }

  // ==================== CREATE: RANK RULE ====================

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"OWNER", "ADMIN"})
  void givenAdmin_whenInviteToPrivilegedRole_thenInsufficientRoleBeforeAnyAddressRead(
      Role invited) {
    // Given
    caller(Role.ADMIN);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.ADMIN);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, invited))
        .isInstanceOf(InsufficientRoleException.class);
    verify(invitations, never()).deletionPendingFor(anyString());
    verify(invitations, never()).lockOpenForAddress(any(), anyString());
    verifyNoInteractions(audit, tokens);
  }

  @ParameterizedTest
  @EnumSource(
      value = Role.class,
      names = {"OWNER", "ADMIN"})
  void givenAdminAndOpenPrivilegedInvitation_whenReplacedAsViewer_thenInsufficientRoleUnrevoked(
      Role existing) {
    // Given: the address's open invitation grants a role the admin may not revoke
    caller(Role.ADMIN);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.ADMIN);
    when(invitations.lockOpenForAddress(ORGANIZATION, EMAIL))
        .thenReturn(Optional.of(new OpenInvitation(OLD, existing)));

    // When / Then: refused before the revocation, the count and the insert
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.VIEWER))
        .isInstanceOf(InsufficientRoleException.class);
    verify(invitations, never()).revoke(any(), any(), any());
    verify(invitations, never()).countPending(any());
    verifyNoInteractions(audit, tokens);
  }

  // ==================== CREATE: ADDRESS AND LIMIT ====================

  @Test
  void givenVerifiedDeletionPendingAddress_whenCreate_thenAddressUnavailableUnderTheLock() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.deletionPendingFor(EMAIL)).thenReturn(true);

    // When / Then: decided after the address lock and the authorization, nothing written
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.VIEWER))
        .isInstanceOf(InvitationAddressUnavailableException.class);
    InOrder order = inOrder(invitations, guard);
    order.verify(invitations).lockAddress(InvitationAddressLock.key(EMAIL));
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(invitations).deletionPendingFor(EMAIL);
    verify(invitations, never()).lockOpenForAddress(any(), anyString());
    verifyNoInteractions(audit, tokens);
  }

  @Test
  void givenActiveMemberWithAddress_whenCreate_thenAlreadyMemberAndNothingWritten() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.activeMemberWithAddress(ORGANIZATION, EMAIL)).thenReturn(true);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.VIEWER))
        .isInstanceOf(AlreadyMemberException.class);
    verify(invitations, never()).lockOpenForAddress(any(), anyString());
    verifyNoInteractions(audit, tokens);
  }

  @Test
  void givenLimitReachedAfterReplacement_whenCreate_thenLimitReachedWithoutInsert() {
    // Given: the replaced invitation was expired, so revoking it frees no pending place
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.lockOpenForAddress(ORGANIZATION, EMAIL))
        .thenReturn(Optional.of(new OpenInvitation(OLD, Role.VIEWER)));
    when(invitations.revoke(ORGANIZATION, OLD, CALLER)).thenReturn(true);
    when(invitations.countPending(ORGANIZATION)).thenReturn(PENDING_LIMIT);

    // When / Then: the limit is counted after the revocation, which the transaction rolls back
    assertThatThrownBy(() -> service.create(ORGANIZATION, EMAIL, Role.VIEWER))
        .isInstanceOf(InvitationLimitReachedException.class)
        .hasMessage("Too many pending invitations");
    verify(invitations, never())
        .insert(any(), any(), anyString(), any(), anyString(), any(), any());
    verifyNoInteractions(tokens);
  }

  // ==================== REVOKE ====================

  @ParameterizedTest(name = "{0} revokes {1}: {2}")
  @CsvSource({
    "OWNER, OWNER, true",
    "OWNER, ADMIN, true",
    "OWNER, VIEWER, true",
    "ADMIN, OWNER, false",
    "ADMIN, ADMIN, false",
    "ADMIN, DEVELOPER, true",
    "ADMIN, VIEWER, true"
  })
  void givenActorAndInvitationRole_whenRevoke_thenRankRuleOnTheInvitationsRoleDecides(
      Role actor, Role invitationRole, boolean allowed) {
    // Given
    caller(actor);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(actor);
    when(invitations.lockOpen(ORGANIZATION, INVITATION))
        .thenReturn(Optional.of(new OpenInvitation(INVITATION, invitationRole)));
    if (allowed) {
      when(invitations.revoke(ORGANIZATION, INVITATION, CALLER)).thenReturn(true);
    }

    // When / Then
    if (allowed) {
      service.revoke(ORGANIZATION, INVITATION);
      InOrder order = inOrder(invitations, mail);
      order.verify(invitations).revoke(ORGANIZATION, INVITATION, CALLER);
      order.verify(mail).cancel(ORGANIZATION, List.of(INVITATION), CancelReason.INVITATION_CLOSED);
      verify(audit)
          .record(
              ORGANIZATION,
              null,
              AuditAction.INVITATION_REVOKED,
              AuditTargetType.INVITATION,
              INVITATION,
              Map.of("role", invitationRole.databaseValue()));
    } else {
      assertThatThrownBy(() -> service.revoke(ORGANIZATION, INVITATION))
          .isInstanceOf(InsufficientRoleException.class);
      verify(invitations, never()).revoke(any(), any(), any());
      verifyNoInteractions(audit, mail);
    }
  }

  @Test
  void givenNoOpenInvitation_whenRevoke_thenInvitationNotFoundAfterOrganizationLock() {
    // Given
    caller(Role.OWNER);
    when(guard.lockForCaller(ORGANIZATION)).thenReturn(Role.OWNER);
    when(invitations.lockOpen(ORGANIZATION, INVITATION)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.revoke(ORGANIZATION, INVITATION))
        .isInstanceOf(InvitationNotFoundException.class);
    InOrder order = inOrder(guard, invitations);
    order.verify(guard).lockForCaller(ORGANIZATION);
    order.verify(invitations).lockOpen(ORGANIZATION, INVITATION);
    verifyNoInteractions(audit);
  }

  // ==================== ACCEPT: LOCK ORDER ====================

  @Test
  void givenActiveVerifiedInvitee_whenAccept_thenUserRowThenOrganizationThenInvitationLocked() {
    // Given
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false);
    inviterHolds(Role.ADMIN);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.empty());
    when(memberships.countActive(CALLER)).thenReturn(MEMBERSHIP_LIMIT - 1);

    // When
    AcceptedInvitation accepted = service.accept(CALLER, TOKEN);

    // Then: user row, the token's organization, its lock, the invitation's lock, the inviter's
    // current role, membership, acceptance and the two audit rows (ADR-030 lock order)
    assertThat(accepted).isEqualTo(new AcceptedInvitation(ORGANIZATION, "Acme", Role.DEVELOPER));
    InOrder order = inOrder(invitations, organizations, memberships, audit);
    order.verify(invitations).lockUser(CALLER);
    order.verify(invitations).organizationOfToken(TOKEN_HASH);
    order.verify(organizations).lockActive(ORGANIZATION);
    order.verify(invitations).lockByToken(ORGANIZATION, TOKEN_HASH);
    order.verify(memberships).findRole(ORGANIZATION, INVITER);
    order.verify(memberships).insert(ORGANIZATION, CALLER, Role.DEVELOPER, INVITER);
    order.verify(invitations).markAccepted(ORGANIZATION, INVITATION, CALLER);
    // the waiting reminder is cancelled in the same transaction (docs/EMAIL_PLAN.md Section 8.4)
    verify(mail).cancel(ORGANIZATION, List.of(INVITATION), CancelReason.INVITATION_CLOSED);
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.INVITATION_ACCEPTED,
            AuditTargetType.INVITATION,
            INVITATION,
            Map.of("role", "developer"));
    order
        .verify(audit)
        .record(
            ORGANIZATION,
            null,
            AuditAction.MEMBERSHIP_ADDED,
            AuditTargetType.MEMBERSHIP,
            CALLER,
            Map.of("role", "developer"));
  }

  // ==================== ACCEPT: THE LOCKED USER ROW ====================

  @ParameterizedTest
  @EnumSource(
      value = UserStatus.class,
      names = {"DELETION_PENDING", "DELETED"})
  void givenInactiveLockedUser_whenAccept_thenConsoleUserInactiveBeforeTokenLookup(
      UserStatus status) {
    // Given
    when(invitations.lockUser(CALLER)).thenReturn(Optional.of(new LockedUser(status, null, false)));

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(ConsoleUserInactiveException.class);
    verify(invitations, never()).organizationOfToken(anyString());
    verifyNoInteractions(organizations, memberships, audit);
  }

  @Test
  void givenUnverifiedLockedUser_whenAccept_thenEmailNotVerifiedBeforeTokenLookup() {
    // Given
    activeUser(EMAIL, false);

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(EmailNotVerifiedException.class);
    verify(invitations, never()).organizationOfToken(anyString());
    verifyNoInteractions(organizations, memberships, audit);
  }

  // ==================== ACCEPT: INVALID STATES ====================

  enum InvalidState {
    UNKNOWN_TOKEN,
    DEACTIVATED_ORGANIZATION,
    ACCEPTED_BY_ANOTHER_USER,
    REVOKED,
    EXPIRED
  }

  @ParameterizedTest
  @EnumSource(InvalidState.class)
  void givenInvalidState_whenAccept_thenInvitationInvalidAndNothingWritten(InvalidState state) {
    // Given
    activeUser(EMAIL, true);
    switch (state) {
      case UNKNOWN_TOKEN ->
          when(invitations.organizationOfToken(TOKEN_HASH)).thenReturn(Optional.empty());
      case DEACTIVATED_ORGANIZATION -> {
        when(invitations.organizationOfToken(TOKEN_HASH)).thenReturn(Optional.of(ORGANIZATION));
        when(organizations.lockActive(ORGANIZATION)).thenReturn(false);
      }
      case ACCEPTED_BY_ANOTHER_USER -> openInvitationOfToken(INVITER, false, false);
      case REVOKED -> openInvitationOfToken(null, true, false);
      case EXPIRED -> openInvitationOfToken(null, false, true);
    }

    // When / Then: one exception for every invalid state
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationInvalidException.class)
        .hasMessage("This invitation is not valid.");
    verify(memberships, never()).insert(any(), any(), any(), any());
    verify(invitations, never()).markAccepted(any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenInvitationAcceptedBySameUser_whenAcceptAgain_thenSameAnswerWithoutWrites() {
    // Given: the user is still a member (with a role changed since)
    activeUser(EMAIL, true);
    openInvitationOfToken(CALLER, false, true);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.of(Role.VIEWER));

    // When
    AcceptedInvitation again = service.accept(CALLER, TOKEN);

    // Then: the same answer even after expiry, no inviter check, write or audit row
    assertThat(again).isEqualTo(new AcceptedInvitation(ORGANIZATION, "Acme", Role.DEVELOPER));
    verify(memberships, never()).findRole(ORGANIZATION, INVITER);
    verify(memberships, never()).insert(any(), any(), any(), any());
    verify(invitations, never()).markAccepted(any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenInvitationAcceptedBySameUserWhoLeftSince_whenAcceptAgain_thenInvitationInvalid() {
    // Given: accepted by the caller, who is no longer a member
    activeUser(EMAIL, true);
    openInvitationOfToken(CALLER, false, false);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.empty());

    // When / Then: the uniform 404, without the organization's name or a role
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationInvalidException.class);
    verify(memberships, never()).insert(any(), any(), any(), any());
    verifyNoInteractions(audit);
  }

  @ParameterizedTest
  @CsvSource({"DEVELOPER, DEVELOPER", "VIEWER, DEVELOPER", "ADMIN, OWNER", "ADMIN, ADMIN"})
  void givenInviterWhoMayNoLongerGrantTheRole_whenAccept_thenInvitationInvalidAndNothingWritten(
      Role inviter, Role invited) {
    // Given: the inviter's role, read under the organization lock, no longer grants the
    // invitation's
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false, invited);
    inviterHolds(inviter);

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationInvalidException.class)
        .hasMessage("This invitation is not valid.");
    verify(memberships, never()).insert(any(), any(), any(), any());
    verify(invitations, never()).markAccepted(any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenInviterNoLongerMember_whenAccept_thenInvitationInvalidAndNothingWritten() {
    // Given: the inviter was removed (or deleted the account) after inviting
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false);
    when(memberships.findRole(ORGANIZATION, INVITER)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationInvalidException.class);
    verify(memberships, never()).insert(any(), any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenDifferentVerifiedAddress_whenAccept_thenEmailMismatchAndInvitationStaysOpen() {
    // Given
    activeUser("other@example.com", true);
    openInvitationOfToken(null, false, false);
    inviterHolds(Role.ADMIN);

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(InvitationEmailMismatchException.class);
    verify(invitations, never()).markAccepted(any(), any(), any());
    verify(memberships, never()).insert(any(), any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenExistingMember_whenAccept_thenAlreadyMemberAndNothingWritten() {
    // Given
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false);
    inviterHolds(Role.ADMIN);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.of(Role.VIEWER));

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(AlreadyMemberException.class);
    verify(memberships, never()).insert(any(), any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenMembershipLimitReached_whenAccept_thenMembershipLimitReachedAndNothingWritten() {
    // Given
    activeUser(EMAIL, true);
    openInvitationOfToken(null, false, false);
    inviterHolds(Role.ADMIN);
    when(memberships.findRole(ORGANIZATION, CALLER)).thenReturn(Optional.empty());
    when(memberships.countActive(CALLER)).thenReturn(MEMBERSHIP_LIMIT);

    // When / Then
    assertThatThrownBy(() -> service.accept(CALLER, TOKEN))
        .isInstanceOf(MembershipLimitReachedException.class);
    verify(memberships, never()).insert(any(), any(), any(), any());
    verify(invitations, never()).markAccepted(any(), any(), any());
    verify(audit, never()).record(any(), any(), any(), any(), any(), anyMap());
  }

  // ==================== HELPERS ====================

  private static void caller(Role role) {
    ConsoleContext.set(
        new ConsoleCaller(CALLER, "subject", true)
            .withAccess(ORGANIZATION, null, role, Permission.INVITATION_MANAGE));
  }

  private void activeUser(String email, boolean verified) {
    when(invitations.lockUser(CALLER))
        .thenReturn(Optional.of(new LockedUser(UserStatus.ACTIVE, email, verified)));
  }

  /** The token's invitation of {@code ORGANIZATION} (developer, invited by INVITER) in a state. */
  private void openInvitationOfToken(UUID acceptedBy, boolean revoked, boolean expired) {
    openInvitationOfToken(acceptedBy, revoked, expired, Role.DEVELOPER);
  }

  /** The token's invitation of {@code ORGANIZATION} to {@code role}, invited by INVITER. */
  private void openInvitationOfToken(UUID acceptedBy, boolean revoked, boolean expired, Role role) {
    when(invitations.organizationOfToken(TOKEN_HASH)).thenReturn(Optional.of(ORGANIZATION));
    when(organizations.lockActive(ORGANIZATION)).thenReturn(true);
    when(invitations.lockByToken(ORGANIZATION, TOKEN_HASH))
        .thenReturn(
            Optional.of(
                new TokenInvitation(
                    INVITATION, EMAIL, role, INVITER, acceptedBy, revoked, expired)));
    when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", NOW)));
  }

  /** The inviter's current role in {@code ORGANIZATION}. */
  private void inviterHolds(Role role) {
    when(memberships.findRole(ORGANIZATION, INVITER)).thenReturn(Optional.of(role));
  }

  private static Invitation invitation(Role role) {
    return new Invitation(
        INVITATION,
        ORGANIZATION,
        EMAIL,
        role,
        InvitationStatus.PENDING,
        NOW,
        NOW.plus(TTL),
        CALLER,
        "owner@example.com");
  }
}
