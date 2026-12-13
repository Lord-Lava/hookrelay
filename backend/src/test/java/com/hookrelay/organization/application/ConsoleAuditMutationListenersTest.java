package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.ProjectIdentity;
import com.hookrelay.auth.TenantContext;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.endpoint.application.EndpointMutationListener.EndpointMutation;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.project.application.ProjectNotFoundException;
import com.hookrelay.project.repository.ProjectRepository;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link ConsoleAuditMutationListeners} ({@code docs/AUTH_PLAN.md} step A.6,
 * D): for the caller of a console project route, every {@code before...} call takes the
 * organization lock of {@link ConsoleMutationGuard} and then the project row's key-share lock, and
 * every {@code on...} call writes one audit row with the documented action, target and details; for
 * a machine request (no {@link ConsoleContext}) nothing happens. The guard, the project repository
 * and the audit service are Mockito mocks. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsoleAuditMutationListenersTest {

  private static final UUID USER = UUID.fromString("5b0c4a6e-2f1d-4c83-9a54-0f2e6d7c8b91");
  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final UUID PROJECT = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f");
  private static final UUID OTHER_PROJECT = UUID.fromString("7d6c5b4a-3928-4716-a5b4-c3d2e1f0a9b8");
  private static final UUID ENDPOINT = UUID.fromString("9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");
  private static final UUID DELIVERY = UUID.fromString("1f2e3d4c-5b6a-4798-8a7b-6c5d4e3f2a1b");

  @Mock private ConsoleMutationGuard guard;
  @Mock private ProjectRepository projects;
  @Mock private OrganizationAuditService audit;
  @Mock private ConsoleActionLimiter actionLimiter;
  @Mock private SecurityMail mail;

  private ConsoleAuditMutationListeners listeners;

  @BeforeEach
  void setUp() {
    listeners = new ConsoleAuditMutationListeners(guard, projects, audit, actionLimiter, mail);
  }

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
    TenantContext.clear();
  }

  private static void consoleCaller(UUID project) {
    ConsoleContext.set(
        new ConsoleCaller(USER, "subject", true)
            .withAccess(ORGANIZATION, project, Role.DEVELOPER, Permission.ENDPOINT_WRITE));
  }

  /** Every {@code on...} call of the listeners, with the row it records. */
  static Stream<Arguments> recordings() {
    return Stream.of(
        recording(
            "created",
            (l, p) -> l.onEndpointCreated(p, ENDPOINT),
            AuditAction.ENDPOINT_CREATED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "updated",
            (l, p) -> l.onEndpointUpdated(p, ENDPOINT),
            AuditAction.ENDPOINT_UPDATED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "enabled",
            (l, p) -> l.onEndpointEnabled(p, ENDPOINT),
            AuditAction.ENDPOINT_ENABLED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "disabled",
            (l, p) -> l.onEndpointDisabled(p, ENDPOINT),
            AuditAction.ENDPOINT_DISABLED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "deleted",
            (l, p) -> l.onEndpointDeleted(p, ENDPOINT),
            AuditAction.ENDPOINT_DELETED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "secret rotated",
            (l, p) -> l.onSecretRotated(p, ENDPOINT, "https://hooks.example.com/hooks?token=x"),
            AuditAction.ENDPOINT_SECRET_ROTATED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of()),
        recording(
            "subscription added",
            (l, p) -> l.onSubscriptionAdded(p, ENDPOINT, "order.created"),
            AuditAction.SUBSCRIPTION_ADDED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of("eventType", "order.created")),
        recording(
            "subscription removed",
            (l, p) -> l.onSubscriptionRemoved(p, ENDPOINT, "order.created"),
            AuditAction.SUBSCRIPTION_REMOVED,
            AuditTargetType.ENDPOINT,
            ENDPOINT,
            Map.of("eventType", "order.created")),
        recording(
            "replayed",
            (l, p) -> l.onReplayed(p, DELIVERY, 3),
            AuditAction.DELIVERY_REPLAYED,
            AuditTargetType.DELIVERY,
            DELIVERY,
            Map.of("cycleNumber", "3")));
  }

  private static Arguments recording(
      String name,
      BiConsumer<ConsoleAuditMutationListeners, UUID> call,
      AuditAction action,
      AuditTargetType targetType,
      UUID target,
      Map<String, String> details) {
    return Arguments.of(name, call, action, targetType, target, details);
  }

  // ==================== CONSOLE REQUESTS ====================

  @ParameterizedTest
  @EnumSource(EndpointMutation.class)
  void givenConsoleCaller_whenBeforeMutation_thenOrganizationThenProjectLockedAndNothingRecorded(
      EndpointMutation kind) {
    // Given
    consoleCaller(PROJECT);
    when(projects.lockKeyShare(ORGANIZATION, PROJECT)).thenReturn(true);

    // When
    listeners.beforeMutation(PROJECT, kind);

    // Then: the organization row first (lock order step 4), then the project row (step 5)
    InOrder order = inOrder(guard, projects);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(projects).lockKeyShare(ORGANIZATION, PROJECT);
    verifyNoInteractions(audit);
  }

  @Test
  void givenConsoleCaller_whenBeforeRotateSecret_thenRotationQuotaChargedBeforeTheLocks() {
    // Given
    consoleCaller(PROJECT);
    when(projects.lockKeyShare(ORGANIZATION, PROJECT)).thenReturn(true);

    // When
    listeners.beforeMutation(PROJECT, EndpointMutation.ROTATE_SECRET);

    // Then: the project's endpoint-secret-rotate row first (step A.8, Section 5.6), then the locks
    InOrder order = inOrder(actionLimiter, guard, projects);
    order.verify(actionLimiter).acquire(ConsoleAction.ENDPOINT_SECRET_ROTATE, PROJECT);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(projects).lockKeyShare(ORGANIZATION, PROJECT);
  }

  @ParameterizedTest
  @EnumSource(
      value = EndpointMutation.class,
      names = "ROTATE_SECRET",
      mode = EnumSource.Mode.EXCLUDE)
  void givenConsoleCaller_whenBeforeOtherMutation_thenNoQuotaCharged(EndpointMutation kind) {
    // Given
    consoleCaller(PROJECT);
    when(projects.lockKeyShare(ORGANIZATION, PROJECT)).thenReturn(true);

    // When
    listeners.beforeMutation(PROJECT, kind);

    // Then: only a secret rotation has a console action quota
    verifyNoInteractions(actionLimiter);
  }

  @Test
  void givenRotationQuotaUsed_whenBeforeRotateSecret_thenRateLimitedBeforeAnyLock() {
    // Given
    consoleCaller(PROJECT);
    doThrow(new ConsoleRateLimitedException(900))
        .when(actionLimiter)
        .acquire(ConsoleAction.ENDPOINT_SECRET_ROTATE, PROJECT);

    // When / Then
    assertThatThrownBy(() -> listeners.beforeMutation(PROJECT, EndpointMutation.ROTATE_SECRET))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(guard, projects, audit);
  }

  @Test
  void givenMachineRequest_whenBeforeRotateSecret_thenNotChargedAndNothingLocked() {
    // When: no console caller on the thread (an API-key rotation)
    listeners.beforeMutation(PROJECT, EndpointMutation.ROTATE_SECRET);

    // Then
    verifyNoInteractions(actionLimiter, guard, projects, audit);
  }

  @Test
  void givenConsoleCaller_whenBeforeReplay_thenOrganizationThenProjectLocked() {
    // Given
    consoleCaller(PROJECT);
    when(projects.lockKeyShare(ORGANIZATION, PROJECT)).thenReturn(true);

    // When
    listeners.beforeReplay(PROJECT);

    // Then
    InOrder order = inOrder(guard, projects);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(projects).lockKeyShare(ORGANIZATION, PROJECT);
    verifyNoInteractions(audit);
  }

  @Test
  void givenProjectGoneAfterOrganizationLock_whenBeforeMutation_thenProjectNotFound() {
    // Given: no row of the project in the authorized organization under the lock
    consoleCaller(PROJECT);
    when(projects.lockKeyShare(ORGANIZATION, PROJECT)).thenReturn(false);

    // When / Then: the interceptor's 404, nothing recorded
    assertThatThrownBy(() -> listeners.beforeMutation(PROJECT, EndpointMutation.DELETE))
        .isInstanceOf(ProjectNotFoundException.class);
    verifyNoInteractions(audit);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  void givenConsoleCaller_whenMutationRecorded_thenOneRowWithDocumentedActionTargetAndDetails(
      String name,
      BiConsumer<ConsoleAuditMutationListeners, UUID> call,
      AuditAction action,
      AuditTargetType targetType,
      UUID target,
      Map<String, String> details) {
    // Given
    consoleCaller(PROJECT);

    // When
    call.accept(listeners, PROJECT);

    // Then: the authorized organization and the project; the audit service adds the actor
    verify(audit).record(ORGANIZATION, PROJECT, action, targetType, target, details);
    verifyNoMoreInteractions(audit);
    verifyNoInteractions(guard, projects);
  }

  // ==================== MACHINE REQUESTS ====================

  @ParameterizedTest
  @EnumSource(EndpointMutation.class)
  void givenMachineRequest_whenBeforeMutationOrReplay_thenNoLockAndNoRow(EndpointMutation kind) {
    // Given: no console caller on this thread (an API-key request or a background job)

    // When
    listeners.beforeMutation(PROJECT, kind);
    listeners.beforeReplay(PROJECT);

    // Then
    verifyNoInteractions(guard, projects, audit);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  void givenMachineRequest_whenMutationRecorded_thenNoRow(
      String name,
      BiConsumer<ConsoleAuditMutationListeners, UUID> call,
      AuditAction action,
      AuditTargetType targetType,
      UUID target,
      Map<String, String> details) {
    // When
    call.accept(listeners, PROJECT);

    // Then
    verifyNoInteractions(guard, projects, audit);
  }

  // ==================== WIRING FAULTS ====================

  @ParameterizedTest(name = "{0}")
  @MethodSource("recordings")
  void givenConsoleCallerOfAnotherProject_whenMutationRecorded_thenIllegalStateAndNoRow(
      String name,
      BiConsumer<ConsoleAuditMutationListeners, UUID> call,
      AuditAction action,
      AuditTargetType targetType,
      UUID target,
      Map<String, String> details) {
    // Given: a console route that authorized another project than the one being changed
    consoleCaller(OTHER_PROJECT);

    // When / Then
    assertThatThrownBy(() -> call.accept(listeners, PROJECT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The console route authorized another project");
    verifyNoInteractions(guard, projects, audit);
  }

  @Test
  void givenConsoleCallerWithoutProject_whenBeforeMutation_thenIllegalStateAndNoLock() {
    // Given: a caller whose route authorized no project (for example GET /v1/console/me)
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When / Then
    assertThatThrownBy(() -> listeners.beforeMutation(PROJECT, EndpointMutation.CREATE))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(guard, projects, audit);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void givenNonPositiveCycle_whenReplayed_thenIllegalArgumentAndNoRow(int cycle) {
    // Given
    consoleCaller(PROJECT);

    // When / Then: a replay opens cycle 1 or later; cycle 0 is the fan-out
    assertThatThrownBy(() -> listeners.onReplayed(PROJECT, DELIVERY, cycle))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(guard, projects, audit);
  }

  // ==================== ROTATION NOTIFICATIONS (docs/EMAIL_PLAN.md E4) ====================

  @Test
  void givenMachineRotation_whenRotated_thenNotifiedWithTheKeyActorAndNoAuditRow() {
    // Given: a machine request of the project (no console caller)
    UUID apiKey = UUID.randomUUID();
    TenantContext.set(new ProjectIdentity(ORGANIZATION, PROJECT, new ApiKeyActor(apiKey)));

    // When
    listeners.onSecretRotated(PROJECT, ENDPOINT, "https://hooks.example.com/hooks?token=x");

    // Then
    verify(mail)
        .secretRotated(
            ORGANIZATION,
            PROJECT,
            ENDPOINT,
            "https://hooks.example.com/hooks?token=x",
            new ApiKeyActor(apiKey));
    verifyNoInteractions(audit);
  }

  @Test
  void givenRequestOfAnotherProject_whenRotated_thenNoNotification() {
    // Given
    TenantContext.set(
        new ProjectIdentity(ORGANIZATION, OTHER_PROJECT, new ApiKeyActor(UUID.randomUUID())));

    // When
    listeners.onSecretRotated(PROJECT, ENDPOINT, "https://hooks.example.com/hooks?token=x");

    // Then
    verifyNoInteractions(mail);
  }
}
