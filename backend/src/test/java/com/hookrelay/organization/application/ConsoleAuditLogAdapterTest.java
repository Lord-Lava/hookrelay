package com.hookrelay.organization.application;

import static org.mockito.Mockito.verify;

import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditTargetType;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link ConsoleAuditLogAdapter} ({@code docs/AUTH_PLAN.md} step A.5): each
 * project and API-key mutation becomes the documented action, target and details, with the project
 * as {@code project_id}. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsoleAuditLogAdapterTest {

  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final UUID PROJECT = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f");
  private static final UUID KEY = UUID.fromString("9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");

  @Mock private OrganizationAuditService audit;
  @InjectMocks private ConsoleAuditLogAdapter adapter;

  // ==================== MAPPING TESTS ====================

  @Test
  void givenProjectMutations_whenRecorded_thenProjectTargetAndNoDetails() {
    // When
    adapter.projectCreated(ORGANIZATION, PROJECT);
    adapter.projectRenamed(ORGANIZATION, PROJECT);

    // Then
    verify(audit)
        .record(
            ORGANIZATION,
            PROJECT,
            AuditAction.PROJECT_CREATED,
            AuditTargetType.PROJECT,
            PROJECT,
            Map.of());
    verify(audit)
        .record(
            ORGANIZATION,
            PROJECT,
            AuditAction.PROJECT_RENAMED,
            AuditTargetType.PROJECT,
            PROJECT,
            Map.of());
  }

  @Test
  void givenApiKeyMutations_whenRecorded_thenKeyTargetAndOnlyThePrefixOnCreation() {
    // When
    adapter.apiKeyCreated(ORGANIZATION, PROJECT, KEY, "Q7mZx2Lk9pTb");
    adapter.apiKeyRevoked(ORGANIZATION, PROJECT, KEY);

    // Then
    verify(audit)
        .record(
            ORGANIZATION,
            PROJECT,
            AuditAction.API_KEY_CREATED,
            AuditTargetType.API_KEY,
            KEY,
            Map.of("keyPrefix", "Q7mZx2Lk9pTb"));
    verify(audit)
        .record(
            ORGANIZATION,
            PROJECT,
            AuditAction.API_KEY_REVOKED,
            AuditTargetType.API_KEY,
            KEY,
            Map.of());
  }
}
