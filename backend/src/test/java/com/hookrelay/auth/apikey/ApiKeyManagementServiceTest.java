package com.hookrelay.auth.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.apikey.ApiKeyGenerator.GeneratedApiKey;
import com.hookrelay.auth.apikey.ApiKeyManagementService.CreatedApiKey;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.common.pagination.InvalidCursorException;
import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleAuditLog;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.project.application.ProjectNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link ApiKeyManagementService} ({@code docs/AUTH_PLAN.md} step A.5, H.3 and
 * H.4): the lock order (organization guard, project row, count, insert, audit), every refusal
 * without a write, the prefix retry, revocation's three outcomes, the cursor binding and the
 * secret's redaction. The database behaviour is proven over HTTP by {@code
 * ApiKeyConsoleHttpIntegrationTest}. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ApiKeyManagementServiceTest {

  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final UUID PROJECT = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f");
  private static final UUID USER = UUID.fromString("5b0c4a6e-2f1d-4c83-9a54-0f2e6d7c8b91");
  private static final UUID KEY = UUID.fromString("9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");
  private static final int LIMIT = 2;
  private static final GeneratedApiKey GENERATED =
      new GeneratedApiKey(
          "Q7mZx2Lk9pTb",
          "hr_live_Q7mZx2Lk9pTb_V8tqf3J6m9aGkZx0q1Wl2bN4cYp7rS5uEyhDiKoLwA0",
          "a".repeat(64));

  @Mock private ApiKeyRepository keys;
  @Mock private ApiKeyGenerator generator;
  @Mock private ConsoleMutationGuard guard;
  @Mock private ConsoleAuditLog audit;
  @Mock private ConsoleActionLimiter actionLimiter;

  private ApiKeyManagementService service;

  @BeforeEach
  void setUp() {
    service =
        new ApiKeyManagementService(
            keys,
            generator,
            guard,
            audit,
            new ConsoleProperties(
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                new ConsoleProperties.ApiKeys(LIMIT),
                null,
                null,
                null),
            actionLimiter);
    ConsoleContext.set(
        new ConsoleCaller(USER, "subject", true)
            .withAccess(ORGANIZATION, PROJECT, Role.DEVELOPER, Permission.API_KEY_MANAGE));
  }

  @AfterEach
  void clearContext() {
    ConsoleContext.clear();
  }

  // ==================== QUOTA TESTS (STEP A.8) ====================

  @Test
  void givenRoomForKey_whenCreate_thenCreationQuotaChargedBeforeTheOrganizationLock() {
    // Given
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(true);
    when(generator.generate()).thenReturn(GENERATED);
    when(keys.insert(
            any(UUID.class),
            eq(PROJECT),
            eq("CI key"),
            eq(GENERATED.prefix()),
            eq(GENERATED.hash()),
            eq(USER)))
        .thenReturn(Optional.of(KEY));
    when(keys.find(PROJECT, KEY)).thenReturn(Optional.of(key()));

    // When
    service.create(ORGANIZATION, PROJECT, "CI key");

    // Then: the project's api-key-create row first (Section 5.6), then the organization lock
    InOrder order = inOrder(actionLimiter, guard);
    order.verify(actionLimiter).acquire(ConsoleAction.API_KEY_CREATE, PROJECT);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
  }

  @Test
  void givenCreationQuotaUsed_whenCreate_thenRateLimitedBeforeAnyLockOrKey() {
    // Given
    doThrow(new ConsoleRateLimitedException(30))
        .when(actionLimiter)
        .acquire(ConsoleAction.API_KEY_CREATE, PROJECT);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, PROJECT, "CI key"))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(guard, keys, generator, audit);
  }

  @Test
  void givenRevoke_whenCalled_thenNoQuotaCharged() {
    // Given
    when(keys.revoke(PROJECT, KEY, USER)).thenReturn(true);

    // When
    service.revoke(ORGANIZATION, PROJECT, KEY);

    // Then: revocation has no console action quota
    verifyNoInteractions(actionLimiter);
  }

  // ==================== CREATE TESTS ====================

  @Test
  void givenRoomForKey_whenCreate_thenLocksInOrderInsertsAuditsAndReturnsSecretOnce() {
    // Given
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(true);
    when(keys.countActive(PROJECT)).thenReturn(LIMIT - 1);
    when(generator.generate()).thenReturn(GENERATED);
    when(keys.insert(
            any(UUID.class),
            eq(PROJECT),
            eq("CI key"),
            eq(GENERATED.prefix()),
            eq(GENERATED.hash()),
            eq(USER)))
        .thenReturn(Optional.of(KEY));
    ApiKey stored = key();
    when(keys.find(PROJECT, KEY)).thenReturn(Optional.of(stored));

    // When
    CreatedApiKey created = service.create(ORGANIZATION, PROJECT, "CI key");

    // Then: guard, project row, count, insert, audit, in that order; the raw key is returned
    InOrder order = inOrder(guard, keys, generator, audit);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(keys).lockProject(ORGANIZATION, PROJECT);
    order.verify(keys).countActive(PROJECT);
    order.verify(generator).generate();
    order
        .verify(keys)
        .insert(
            any(UUID.class),
            eq(PROJECT),
            eq("CI key"),
            eq(GENERATED.prefix()),
            eq(GENERATED.hash()),
            eq(USER));
    order.verify(audit).apiKeyCreated(ORGANIZATION, PROJECT, KEY, GENERATED.prefix());
    assertThat(created.apiKey()).isEqualTo(stored);
    assertThat(created.secret()).isEqualTo(GENERATED.rawKey());
  }

  @Test
  void givenProjectAtLimit_whenCreate_thenApiKeyLimitReachedAndNothingWritten() {
    // Given
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(true);
    when(keys.countActive(PROJECT)).thenReturn(LIMIT);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, PROJECT, "one too many"))
        .isInstanceOf(ApiKeyLimitReachedException.class)
        .hasMessage("API key limit reached");
    verifyNoInteractions(generator, audit);
    verify(keys, never()).insert(any(), any(), any(), any(), any(), any());
  }

  @Test
  void givenGuardRefusesDeactivatedOrganization_whenCreate_thenNothingElseRuns() {
    // Given: the organization was deactivated after the interceptor's check
    doThrow(new ProjectNotFoundException()).when(guard).lockActiveOrganizationOfProject(PROJECT);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, PROJECT, "late key"))
        .isInstanceOf(ProjectNotFoundException.class);
    verifyNoInteractions(keys, generator, audit);
  }

  @Test
  void givenProjectNotInItsOrganization_whenCreate_thenIllegalStateAndNothingWritten() {
    // Given
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> service.create(ORGANIZATION, PROJECT, "key"))
        .isInstanceOf(IllegalStateException.class);
    verify(keys, never()).insert(any(), any(), any(), any(), any(), any());
    verifyNoInteractions(generator, audit);
  }

  @Test
  void givenPrefixTakenTwice_whenCreate_thenThirdFreshKeyStored() {
    // Given: the first two keys meet taken prefixes
    GeneratedApiKey first = new GeneratedApiKey("Aaaaaaaaaaaa", "hr_live_first", "b".repeat(64));
    GeneratedApiKey second = new GeneratedApiKey("Bbbbbbbbbbbb", "hr_live_second", "c".repeat(64));
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(true);
    when(keys.countActive(PROJECT)).thenReturn(0);
    when(generator.generate()).thenReturn(first, second, GENERATED);
    when(keys.insert(any(UUID.class), eq(PROJECT), eq("key"), anyString(), anyString(), eq(USER)))
        .thenReturn(Optional.empty(), Optional.empty(), Optional.of(KEY));
    when(keys.find(PROJECT, KEY)).thenReturn(Optional.of(key()));

    // When
    CreatedApiKey created = service.create(ORGANIZATION, PROJECT, "key");

    // Then: three keys drawn, the third stored and audited once
    verify(generator, times(3)).generate();
    verify(audit).apiKeyCreated(ORGANIZATION, PROJECT, KEY, GENERATED.prefix());
    assertThat(created.secret()).isEqualTo(GENERATED.rawKey());
  }

  @Test
  void givenPrefixTakenThreeTimes_whenCreate_thenIllegalStateAndNoAudit() {
    // Given
    when(keys.lockProject(ORGANIZATION, PROJECT)).thenReturn(true);
    when(keys.countActive(PROJECT)).thenReturn(0);
    when(generator.generate()).thenReturn(GENERATED);
    when(keys.insert(any(UUID.class), eq(PROJECT), eq("key"), anyString(), anyString(), eq(USER)))
        .thenReturn(Optional.empty());

    // When / Then: three misses are a 500, never a key with a guessed prefix
    assertThatThrownBy(() -> service.create(ORGANIZATION, PROJECT, "key"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining(GENERATED.rawKey());
    verify(generator, times(ApiKeyManagementService.MAX_ATTEMPTS)).generate();
    verifyNoInteractions(audit);
  }

  @Test
  void givenCreatedKey_whenPrinted_thenSecretRedacted() {
    // Given
    CreatedApiKey created = new CreatedApiKey(key(), GENERATED.rawKey());

    // When
    String printed = created.toString();

    // Then
    assertThat(printed).contains(KEY.toString()).doesNotContain(GENERATED.rawKey());
  }

  // ==================== REVOKE TESTS ====================

  @Test
  void givenActiveKey_whenRevoke_thenRevokedByCallerAndAudited() {
    // Given
    when(keys.revoke(PROJECT, KEY, USER)).thenReturn(true);

    // When
    service.revoke(ORGANIZATION, PROJECT, KEY);

    // Then: the guard first, then the update with the revoker, then one audit row
    InOrder order = inOrder(guard, keys, audit);
    order.verify(guard).lockActiveOrganizationOfProject(PROJECT);
    order.verify(keys).revoke(PROJECT, KEY, USER);
    order.verify(audit).apiKeyRevoked(ORGANIZATION, PROJECT, KEY);
    verify(keys, never()).exists(any(), any());
  }

  @Test
  void givenAlreadyRevokedKeyOfProject_whenRevoke_thenAnsweredWithoutAudit() {
    // Given
    when(keys.revoke(PROJECT, KEY, USER)).thenReturn(false);
    when(keys.exists(PROJECT, KEY)).thenReturn(true);

    // When
    service.revoke(ORGANIZATION, PROJECT, KEY);

    // Then
    verifyNoInteractions(audit);
  }

  @Test
  void givenKeyNotOfProject_whenRevoke_thenApiKeyNotFoundAndNoAudit() {
    // Given
    when(keys.revoke(PROJECT, KEY, USER)).thenReturn(false);
    when(keys.exists(PROJECT, KEY)).thenReturn(false);

    // When / Then
    assertThatThrownBy(() -> service.revoke(ORGANIZATION, PROJECT, KEY))
        .isInstanceOf(ApiKeyNotFoundException.class)
        .hasMessage("API key not found");
    verifyNoInteractions(audit);
  }

  @Test
  void givenGuardRefuses_whenRevoke_thenNoUpdate() {
    // Given
    doThrow(new ProjectNotFoundException()).when(guard).lockActiveOrganizationOfProject(PROJECT);

    // When / Then
    assertThatThrownBy(() -> service.revoke(ORGANIZATION, PROJECT, KEY))
        .isInstanceOf(ProjectNotFoundException.class);
    verifyNoInteractions(keys, audit);
  }

  // ==================== LIST TESTS ====================

  @Test
  void givenMoreKeysThanThePage_whenList_thenNextCursorBoundToProjectAndFilter() {
    // Given: three rows for a page of two (the service asks for one more than the page)
    List<ApiKey> rows =
        IntStream.range(0, 3)
            .mapToObj(index ->
                key(UUID.randomUUID(), Instant.parse("2026-12-06T10:00:0" + (3 - index) + "Z")))
            .toList();
    when(keys.page(PROJECT, true, null, 3)).thenReturn(rows);

    // When
    Page<ApiKey> page = service.list(PROJECT, true, 2, null);

    // Then: two items and a cursor at the second, valid only for this project with revoked keys
    assertThat(page.items()).containsExactlyElementsOf(rows.subList(0, 2));
    String scope = KeysetCursor.scope("api-keys", PROJECT, true);
    assertThat(KeysetCursor.decodeTimeId(page.nextCursor(), scope))
        .isEqualTo(new TimeIdPosition(rows.get(1).createdAt(), rows.get(1).id()));
    assertThatThrownBy(() -> service.list(PROJECT, false, 2, page.nextCursor()))
        .isInstanceOf(InvalidCursorException.class);
    assertThatThrownBy(() -> service.list(UUID.randomUUID(), true, 2, page.nextCursor()))
        .isInstanceOf(InvalidCursorException.class);
  }

  @Test
  void givenNoLimit_whenList_thenDefaultPageOfFiftyAndNoCursorOnLastPage() {
    // Given
    when(keys.page(eq(PROJECT), anyBoolean(), isNull(), anyInt())).thenReturn(List.of(key()));

    // When
    Page<ApiKey> page = service.list(PROJECT, false, null, null);

    // Then
    verify(keys).page(PROJECT, false, null, 51);
    assertThat(page.nextCursor()).isNull();
    assertThat(page.items()).hasSize(1);
  }

  // ==================== HELPERS ====================

  private static ApiKey key() {
    return key(KEY, Instant.parse("2026-12-06T10:00:00Z"));
  }

  private static ApiKey key(UUID id, Instant createdAt) {
    return new ApiKey(
        id,
        "CI key",
        "Q7mZx2Lk9pTb",
        createdAt,
        new ApiKey.ApiKeyUser(USER, "dev@example.com"),
        null,
        null,
        null);
  }
}
