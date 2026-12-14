package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.UserActor;
import com.hookrelay.console.Role;
import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailNotificationService.QueuedEmail;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.NotificationEmailProperties.Limits;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.organization.repository.EmailRecipientRepository;
import com.hookrelay.organization.repository.EmailRecipientRepository.KeyFacts;
import com.hookrelay.organization.repository.EmailRecipientRepository.Recipient;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.project.domain.Environment;
import com.hookrelay.project.domain.Project;
import com.hookrelay.project.repository.ProjectRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Pure unit tests of {@link SecurityMail} ({@code docs/EMAIL_PLAN.md} Section 8.1, E4; D-E14,
 * D-E29, R10): recipient selection, the per-kind variants and parameters, the cap, and that no
 * failure of a notification reaches the action.
 */
@ExtendWith(MockitoExtension.class)
class SecurityMailTest {

  private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID PROJECT = UUID.randomUUID();
  private static final UUID KEY = UUID.randomUUID();
  private static final UUID OWNER = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID MEMBER = UUID.randomUUID();
  private static final Recipient OWNER_RECIPIENT = new Recipient(OWNER, "owner@example.com");
  private static final Recipient ADMIN_RECIPIENT = new Recipient(ADMIN, "admin@example.com");
  private static final Recipient MEMBER_RECIPIENT = new Recipient(MEMBER, "member@example.com");

  @Mock private EmailNotificationService emails;
  @Mock private EmailRecipientRepository recipients;
  @Mock private OrganizationRepository organizations;
  @Mock private ProjectRepository projects;
  @Mock private MembershipRepository memberships;
  @Mock private PlatformTransactionManager transactionManager;

  private SecurityMail mail;

  @BeforeEach
  void setUp() {
    mail = mail(25);
    lenient()
        .when(organizations.findActive(ORGANIZATION))
        .thenReturn(Optional.of(new Organization(ORGANIZATION, "Acme", NOW)));
    lenient()
        .when(projects.find(ORGANIZATION, PROJECT))
        .thenReturn(
            Optional.of(
                new Project(PROJECT, ORGANIZATION, "Payments", Environment.PRODUCTION, NOW)));
    lenient()
        .when(emails.securityCapAllowed(any(), any(), anyList()))
        .thenAnswer(invocation -> invocation.getArgument(2));
    lenient().when(recipients.displayEmail(OWNER)).thenReturn(Optional.of("owner@example.com"));
    lenient().when(recipients.displayEmail(MEMBER)).thenReturn(Optional.of("member@example.com"));
  }

  // ==================== RECIPIENTS ====================

  @Test
  void givenJoinedAdmin_whenNotified_thenSecurityGroupWithoutTheJoiningUser() {
    // Given: the joining admin is already in the security group
    when(recipients.securityGroup(ORGANIZATION, 25))
        .thenReturn(List.of(OWNER_RECIPIENT, MEMBER_RECIPIENT));

    // When
    mail.memberJoined(ORGANIZATION, MEMBER, Role.ADMIN);

    // Then
    List<QueuedEmail> queued = queued(1);
    assertThat(queued.getFirst().recipientUserId()).isEqualTo(OWNER);
    assertThat(queued.getFirst().kind()).isEqualTo(EmailKind.MEMBER_JOINED);
    assertThat(queued.getFirst().subjectId()).isEqualTo(MEMBER);
    assertThat(queued.getFirst().envelope().subject())
        .isEqualTo("HookRelay: member@example.com joined Acme");
  }

  @Test
  void givenActorInTheGroup_whenKeyCreated_thenEachUserOnceActorFirst() {
    // Given: the owner creates the key and is also in the group
    when(recipients.apiKey(ORGANIZATION, PROJECT, KEY))
        .thenReturn(Optional.of(new KeyFacts("CI key", "Q7mZx2Lk9pTb", OWNER)));
    when(recipients.eligibleUsers(List.of(OWNER))).thenReturn(List.of(OWNER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25))
        .thenReturn(List.of(OWNER_RECIPIENT, ADMIN_RECIPIENT));

    // When
    mail.apiKeyCreated(ORGANIZATION, PROJECT, KEY, OWNER);

    // Then: one mail each, with the prefix and never more of the key
    List<QueuedEmail> queued = queued(2);
    assertThat(queued).extracting(QueuedEmail::recipientUserId).containsExactly(OWNER, ADMIN);
    assertThat(queued.getFirst().envelope().text())
        .contains("(prefix Q7mZx2Lk9pTb)")
        .contains("owner@example.com created the API key CI key");
    assertThat(queued.getFirst().dedupeKey()).startsWith("API_KEY_CREATED:").endsWith(":" + OWNER);
  }

  @ParameterizedTest
  @ValueSource(ints = {24, 25, 26})
  void givenGroupAroundTheLimit_whenNotified_thenAtMostTheLimit(int groupSize) {
    // Given: the repository returns up to the limit; the named user comes on top
    List<Recipient> group =
        IntStream.range(0, Math.min(groupSize, 25))
            .mapToObj(index -> new Recipient(UUID.randomUUID(), "admin" + index + "@example.com"))
            .toList();
    when(recipients.eligibleUsers(List.of(MEMBER))).thenReturn(List.of(MEMBER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(group);

    // When
    mail.roleChanged(ORGANIZATION, MEMBER, Role.VIEWER, Role.DEVELOPER, OWNER);

    // Then: the affected member first, then the group, 25 in all at most
    List<QueuedEmail> queued = queued(Math.min(groupSize + 1, 25));
    assertThat(queued.getFirst().recipientUserId()).isEqualTo(MEMBER);
  }

  @Test
  void givenTwoEvents_whenNotified_thenEachHasItsOwnDedupeKeys() {
    // Given
    when(recipients.eligibleUsers(List.of(MEMBER))).thenReturn(List.of(MEMBER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of());

    // When: a second role change of the same member
    mail.roleChanged(ORGANIZATION, MEMBER, Role.VIEWER, Role.DEVELOPER, OWNER);
    mail.roleChanged(ORGANIZATION, MEMBER, Role.DEVELOPER, Role.VIEWER, OWNER);

    // Then
    List<QueuedEmail> queued = queued(2);
    assertThat(queued.get(0).dedupeKey()).isNotEqualTo(queued.get(1).dedupeKey());
  }

  // ==================== VARIANTS AND ACTORS ====================

  @Test
  void givenMemberRemoved_whenNotified_thenRemovedUserGetsTheVariantWithoutTheRemover() {
    // Given
    when(recipients.eligibleUsers(List.of(MEMBER))).thenReturn(List.of(MEMBER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of(OWNER_RECIPIENT));

    // When
    mail.memberRemoved(ORGANIZATION, MEMBER, Role.DEVELOPER, OWNER);

    // Then
    List<QueuedEmail> queued = queued(2);
    QueuedEmail removed = queued.get(0);
    QueuedEmail group = queued.get(1);
    assertThat(removed.envelope().subject()).isEqualTo("HookRelay: You were removed from Acme");
    assertThat(removed.envelope().text() + removed.envelope().html())
        .doesNotContain("owner@example.com");
    assertThat(group.envelope().text()).contains("owner@example.com removed member@example.com");
  }

  @Test
  void givenMachineRotation_whenNotified_thenActorIsTheKeyPrefixAndOnlyTheGroupReceives() {
    // Given
    UUID endpoint = UUID.randomUUID();
    when(recipients.apiKey(ORGANIZATION, PROJECT, KEY))
        .thenReturn(Optional.of(new KeyFacts("machine", "Q7mZx2Lk9pTb", null)));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of(OWNER_RECIPIENT));

    // When
    mail.secretRotated(
        ORGANIZATION,
        PROJECT,
        endpoint,
        "https://user:pass@Hooks.Example.com/path?token=x",
        new ApiKeyActor(KEY));

    // Then: the host only, lower case; the key named by its prefix
    QueuedEmail queued = queued(1).getFirst();
    assertThat(queued.envelope().text())
        .contains("API key hr_live_Q7mZx2Lk9pTb rotated the signing secret")
        .contains("(hooks.example.com)")
        .doesNotContain("/path")
        .doesNotContain("token=")
        .doesNotContain("pass");
    assertThat(queued.subjectId()).isEqualTo(endpoint);
  }

  @Test
  void givenConsoleRotation_whenNotified_thenTheActingUserIsARecipient() {
    // Given
    when(recipients.eligibleUsers(List.of(MEMBER))).thenReturn(List.of(MEMBER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of(OWNER_RECIPIENT));

    // When
    mail.secretRotated(
        ORGANIZATION,
        PROJECT,
        UUID.randomUUID(),
        "https://hooks.example.com/",
        new UserActor(MEMBER));

    // Then
    assertThat(queued(2)).extracting(QueuedEmail::recipientUserId).containsExactly(MEMBER, OWNER);
  }

  @Test
  void givenRevokedKeyWhoseCreatorIsStillAMember_whenNotified_thenTheCreatorToo() {
    // Given
    when(recipients.apiKey(ORGANIZATION, PROJECT, KEY))
        .thenReturn(Optional.of(new KeyFacts("CI key", "Q7mZx2Lk9pTb", MEMBER)));
    when(memberships.findRole(ORGANIZATION, MEMBER)).thenReturn(Optional.of(Role.DEVELOPER));
    when(recipients.eligibleUsers(List.of(OWNER, MEMBER)))
        .thenReturn(List.of(OWNER_RECIPIENT, MEMBER_RECIPIENT));
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of(OWNER_RECIPIENT));

    // When
    mail.apiKeyRevoked(ORGANIZATION, PROJECT, KEY, OWNER);

    // Then
    assertThat(queued(2)).extracting(QueuedEmail::recipientUserId).containsExactly(OWNER, MEMBER);
  }

  @Test
  void givenDeletionRequest_whenNotified_thenOnlyTheConfirmedAddressWithoutOrganization() {
    // When
    mail.accountDeletionRequested(MEMBER, "member@example.com");

    // Then
    QueuedEmail queued = queued(1).getFirst();
    assertThat(queued.organizationId()).isNull();
    assertThat(queued.envelope().to()).isEqualTo("member@example.com");
    assertThat(queued.envelope().subject())
        .isEqualTo("HookRelay: Your HookRelay account is being deleted");
    verify(emails).securityCapAllowed(EmailKind.ACCOUNT_DELETION_REQUESTED, null, List.of(MEMBER));
  }

  // ==================== SUPPRESSION AND FAILURES (R10) ====================

  @Test
  void givenCapReached_whenNotified_thenNothingQueuedAndNoFailure() {
    // Given
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of(OWNER_RECIPIENT));
    when(emails.securityCapAllowed(EmailKind.MEMBER_LEFT, ORGANIZATION, List.of(OWNER)))
        .thenReturn(List.of());

    // When
    mail.memberLeft(ORGANIZATION, MEMBER, Role.VIEWER);

    // Then
    verify(emails, never()).enqueueBestEffort(any());
    verify(emails, never()).notificationFailed(any(), any(), any());
  }

  @Test
  void givenSomeRecipientsAtTheirRotationCap_whenRotationNotified_thenOnlyTheOthersQueued() {
    // Given: the cap allows the owner's copy only (D-E69: rotations are capped per recipient)
    when(recipients.securityGroup(ORGANIZATION, 25))
        .thenReturn(List.of(OWNER_RECIPIENT, ADMIN_RECIPIENT));
    when(emails.securityCapAllowed(
            EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED, ORGANIZATION, List.of(OWNER, ADMIN)))
        .thenReturn(List.of(OWNER));

    // When
    mail.secretRotated(
        ORGANIZATION,
        PROJECT,
        UUID.randomUUID(),
        "https://hooks.example.com/",
        new ApiKeyActor(KEY));

    // Then
    assertThat(queued(1)).extracting(QueuedEmail::recipientUserId).containsExactly(OWNER);
  }

  @Test
  void givenNoEligibleRecipient_whenNotified_thenNothingQueuedAndNoCapRead() {
    // Given
    when(recipients.securityGroup(ORGANIZATION, 25)).thenReturn(List.of());

    // When
    mail.organizationDeactivated(ORGANIZATION, "Acme", OWNER, 2, 1);

    // Then
    verify(emails, never()).enqueueBestEffort(any());
    verify(emails, never()).securityCapAllowed(any(), any(), anyList());
  }

  @Test
  void givenLookupFails_whenNotified_thenCountedAndNotThrown() {
    // Given: the statement fails (the savepoint rolls back)
    DataAccessResourceFailureException failure = new DataAccessResourceFailureException("down");
    when(recipients.securityGroup(ORGANIZATION, 25)).thenThrow(failure);

    // When / Then
    assertThatCode(() -> mail.memberLeft(ORGANIZATION, MEMBER, Role.VIEWER))
        .doesNotThrowAnyException();
    verify(emails).notificationFailed(EmailKind.MEMBER_LEFT, ORGANIZATION, failure);
    verify(emails, never()).enqueueBestEffort(any());
  }

  @Test
  void givenRenderFails_whenNotified_thenCountedAndNothingQueued() {
    // Given: a key prefix of the wrong shape (an operator-written row) fails the render
    when(recipients.apiKey(ORGANIZATION, PROJECT, KEY))
        .thenReturn(Optional.of(new KeyFacts("CI key", "bad prefix!", OWNER)));

    // When / Then
    assertThatCode(() -> mail.apiKeyCreated(ORGANIZATION, PROJECT, KEY, OWNER))
        .doesNotThrowAnyException();
    verify(emails).notificationFailed(eq(EmailKind.API_KEY_CREATED), eq(ORGANIZATION), any());
    verify(emails, never()).enqueueBestEffort(any());
  }

  @Test
  void givenOneRecipientWithAnUnmailableAddress_whenNotified_thenOnlyThatOneSkippedAndCounted() {
    // Given: an admin whose stored address has a header character (features review L2)
    Recipient unmailable = new Recipient(ADMIN, "admin(ops)@example.com");
    when(recipients.securityGroup(ORGANIZATION, 25))
        .thenReturn(List.of(OWNER_RECIPIENT, unmailable, MEMBER_RECIPIENT));

    // When
    mail.memberLeft(ORGANIZATION, UUID.randomUUID(), Role.VIEWER);

    // Then: the others are queued; the one refused is counted, its address never logged
    assertThat(queued(2)).extracting(QueuedEmail::recipientUserId).containsExactly(OWNER, MEMBER);
    verify(emails).notificationFailed(eq(EmailKind.MEMBER_LEFT), eq(ORGANIZATION), any());
    verify(emails).securityCapAllowed(EmailKind.MEMBER_LEFT, ORGANIZATION, List.of(OWNER, MEMBER));
  }

  @Test
  void givenDeactivatedOrganization_whenMemberNotified_thenNothingQueued() {
    // Given
    when(organizations.findActive(ORGANIZATION)).thenReturn(Optional.empty());

    // When
    mail.memberJoined(ORGANIZATION, MEMBER, Role.VIEWER);

    // Then
    verify(emails, never()).enqueueBestEffort(any());
    verify(recipients, never()).securityGroup(any(), anyInt());
  }

  // ==================== HELPERS ====================

  private List<QueuedEmail> queued(int count) {
    ArgumentCaptor<QueuedEmail> captor = ArgumentCaptor.forClass(QueuedEmail.class);
    verify(emails, times(count)).enqueueBestEffort(captor.capture());
    return captor.getAllValues();
  }

  private SecurityMail mail(int recipientsPerEvent) {
    NotificationEmailProperties properties =
        new NotificationEmailProperties(
            true,
            null,
            "notifications@notify.example.com",
            null,
            null,
            null,
            "production",
            null,
            null,
            null,
            new Budget(0, 0),
            null,
            new Limits(recipientsPerEvent, null, null, null, null, null, null),
            null,
            new ResendProperties(
                "https://127.0.0.1:1", "re_synthetic_not_a_secret", null, null, null, null, null));
    return new SecurityMail(
        emails,
        new EmailComposer(properties),
        new DashboardLinks("https://app.example.com"),
        properties,
        recipients,
        organizations,
        projects,
        memberships,
        transactionManager,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }
}
