package com.hookrelay.project.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.console.ConsoleAuditLog;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.project.domain.Environment;
import com.hookrelay.project.domain.Project;
import com.hookrelay.project.repository.ProjectRepository;
import java.time.Instant;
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
import org.springframework.dao.DuplicateKeyException;

/**
 * Pure unit tests for {@link ProjectService} ({@code docs/AUTH_PLAN.md} step A.5, H.1): the
 * organization lock comes first, then the limit, then the conflict-free insert and one audit row; a
 * rename locks, updates and audits only a changed name; every refusal writes nothing. The SQL is
 * proven over HTTP by {@code ProjectConsoleHttpIntegrationTest}. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ProjectServiceTest {

  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final UUID PROJECT = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f");
  private static final UUID USER = UUID.fromString("5b0c4a6e-2f1d-4c83-9a54-0f2e6d7c8b91");
  private static final int LIMIT = 3;

  @Mock private ProjectRepository projects;
  @Mock private ConsoleMutationGuard guard;
  @Mock private ConsoleAuditLog audit;

  private ProjectService service;

  @BeforeEach
  void setUp() {
    service =
        new ProjectService(
            projects,
            guard,
            audit,
            new ConsoleProperties(
                false,
                null,
                null,
                null,
                null,
                null,
                new ConsoleProperties.Projects(LIMIT),
                null,
                null,
                null,
                null));
    ConsoleContext.set(
        new ConsoleCaller(USER, "subject", true)
            .withAccess(ORGANIZATION, null, Role.ADMIN, Permission.PROJECT_MANAGE));
  }

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
  }

  // ==================== CREATE TESTS ====================

  @Test
  void givenRoomForProject_whenCreate_thenLockFirstThenCountInsertAndAudit() {
    // Given
    Project created = project("Payments");
    when(projects.count(ORGANIZATION)).thenReturn(LIMIT - 1);
    when(projects.insert(
            any(UUID.class), eq(ORGANIZATION), eq("Payments"), eq(Environment.STAGING), eq(USER)))
        .thenReturn(Optional.of(created));

    // When
    Project result = service.create(ORGANIZATION, "Payments", Environment.STAGING);

    // Then
    InOrder order = inOrder(guard, projects, audit);
    order.verify(guard).lockActiveOrganization(ORGANIZATION);
    order.verify(projects).count(ORGANIZATION);
    order
        .verify(projects)
        .insert(
            any(UUID.class), eq(ORGANIZATION), eq("Payments"), eq(Environment.STAGING), eq(USER));
    order.verify(audit).projectCreated(ORGANIZATION, PROJECT);
    assertThat(result).isEqualTo(created);
  }

  @Test
  void givenOrganizationAtLimit_whenCreate_thenLimitReachedAndNothingInserted() {
    // Given
    when(projects.count(ORGANIZATION)).thenReturn(LIMIT);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, "Payments", Environment.STAGING))
        .isInstanceOf(ProjectLimitReachedException.class)
        .hasMessage("Project limit reached");
    verify(projects, never()).insert(any(), any(), any(), any(), any());
    verifyNoInteractions(audit);
  }

  @Test
  void givenNameTakenInEnvironment_whenCreate_thenAlreadyExistsAndNoAudit() {
    // Given
    when(projects.count(ORGANIZATION)).thenReturn(0);
    when(projects.insert(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, "Payments", Environment.STAGING))
        .isInstanceOf(ProjectAlreadyExistsException.class)
        .hasMessage("A project with this name and environment already exists");
    verifyNoInteractions(audit);
  }

  @Test
  void givenGuardRefuses_whenCreate_thenNothingCountedOrInserted() {
    // Given: the organization was deactivated after the interceptor's check
    doThrow(new IllegalStateException("organization gone"))
        .when(guard)
        .lockActiveOrganization(ORGANIZATION);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, "Payments", Environment.STAGING))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(projects, audit);
  }

  // ==================== READ TESTS ====================

  @Test
  void givenOrganization_whenList_thenAtMostTheLimit() {
    // Given
    List<Project> listed = List.of(project("Alpha"), project("Beta"));
    when(projects.list(ORGANIZATION, LIMIT)).thenReturn(listed);

    // When / Then
    assertThat(service.list(ORGANIZATION)).isEqualTo(listed);
  }

  @Test
  void givenProjectOfOtherOrganization_whenGet_thenProjectNotFound() {
    // Given
    when(projects.find(ORGANIZATION, PROJECT)).thenReturn(Optional.empty());

    // When / Then
    assertThatThrownBy(() -> service.get(ORGANIZATION, PROJECT))
        .isInstanceOf(ProjectNotFoundException.class)
        .hasMessage("Project not found");
  }

  // ==================== RENAME TESTS ====================

  @Test
  void givenNewName_whenRename_thenGuardThenUpdateThenAudit() {
    // Given
    Project renamed = project("Billing");
    when(projects.rename(ORGANIZATION, PROJECT, "Billing")).thenReturn(Optional.of(renamed));

    // When
    Project result = service.rename(ORGANIZATION, PROJECT, "Billing");

    // Then
    InOrder order = inOrder(guard, projects, audit);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(projects).rename(ORGANIZATION, PROJECT, "Billing");
    order.verify(audit).projectRenamed(ORGANIZATION, PROJECT);
    assertThat(result).isEqualTo(renamed);
  }

  @Test
  void givenSameName_whenRename_thenCurrentProjectAndNoAudit() {
    // Given: the update matches no row because the name is unchanged
    Project current = project("Payments");
    when(projects.rename(ORGANIZATION, PROJECT, "Payments")).thenReturn(Optional.empty());
    when(projects.find(ORGANIZATION, PROJECT)).thenReturn(Optional.of(current));

    // When
    Project result = service.rename(ORGANIZATION, PROJECT, "Payments");

    // Then
    assertThat(result).isEqualTo(current);
    verifyNoInteractions(audit);
  }

  @Test
  void givenNameTakenInEnvironment_whenRename_thenAlreadyExistsAndNoAudit() {
    // Given: the unique index refuses the update
    when(projects.rename(ORGANIZATION, PROJECT, "Billing"))
        .thenThrow(new DuplicateKeyException("duplicate"));

    // When / Then
    assertThatThrownBy(() -> service.rename(ORGANIZATION, PROJECT, "Billing"))
        .isInstanceOf(ProjectAlreadyExistsException.class);
    verifyNoInteractions(audit);
  }

  @Test
  void givenGuardRefuses_whenRename_thenNoUpdate() {
    // Given
    doThrow(new ProjectNotFoundException()).when(guard).lockActiveOrganizationOfProject(PROJECT);

    // When / Then
    assertThatThrownBy(() -> service.rename(ORGANIZATION, PROJECT, "Billing"))
        .isInstanceOf(ProjectNotFoundException.class);
    verifyNoInteractions(projects, audit);
  }

  // ==================== HELPERS ====================

  private static Project project(String name) {
    return new Project(
        PROJECT, ORGANIZATION, name, Environment.STAGING, Instant.parse("2026-12-06T10:00:00Z"));
  }
}
