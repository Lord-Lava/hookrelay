package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.organization.domain.AuditAction;
import com.hookrelay.organization.domain.AuditActor;
import com.hookrelay.organization.domain.AuditTargetType;
import com.hookrelay.organization.repository.OrganizationAuditRepository;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure unit tests for {@link OrganizationAuditService} ({@code docs/AUTH_PLAN.md} step A.3, H.5):
 * an audit row only inside a transaction, the console user as actor, the request ID from the MDC,
 * and details only from the action's allowlist. The repository is a Mockito mock; the JSON mapper
 * is real. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class OrganizationAuditServiceTest {

  private static final UUID USER = UUID.fromString("5b0c4a6e-2f1d-4c83-9a54-0f2e6d7c8b91");
  private static final UUID ORGANIZATION = UUID.fromString("0e2b7f3a-81c4-4d5e-a6f7-1b2c3d4e5f60");
  private static final UUID TARGET = UUID.fromString("9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d");
  private static final UUID PROJECT = UUID.fromString("3c4d5e6f-7a8b-4c9d-8e0f-1a2b3c4d5e6f");

  @Mock private OrganizationAuditRepository repository;

  private OrganizationAuditService audit;

  @BeforeEach
  void setUp() {
    audit = new OrganizationAuditService(repository, JsonMapper.builder().build());
  }

  @AfterEach
  void clearThreadState() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    ConsoleContext.clear();
    MDC.clear();
  }

  // ==================== TRANSACTION TESTS ====================

  @Test
  void givenNoTransaction_whenRecord_thenIllegalStateException() {
    // Given: a console caller but no transaction
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When / Then: a row that could outlive a rolled-back mutation is refused
    assertThatThrownBy(() ->
            audit.record(
                ORGANIZATION,
                null,
                AuditAction.ORGANIZATION_RENAMED,
                AuditTargetType.ORGANIZATION,
                ORGANIZATION,
                Map.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("An organization audit row must be written in its mutation's transaction");
    verifyNoInteractions(repository);
  }

  @Test
  void givenNoTransaction_whenRecordWithExplicitActor_thenIllegalStateException() {
    // When / Then
    assertThatThrownBy(() ->
            audit.record(
                AuditActor.system(),
                ORGANIZATION,
                null,
                AuditAction.ORGANIZATION_DEACTIVATED,
                AuditTargetType.ORGANIZATION,
                ORGANIZATION,
                Map.of()))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(repository);
  }

  // ==================== ACTOR AND DETAILS TESTS ====================

  @Test
  void
      givenTransactionAndConsoleCaller_whenRecord_thenUserActorRequestIdAndSortedDetailsInserted() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));
    MDC.put(LogContext.REQUEST_ID, "req-42");

    // When
    audit.record(
        ORGANIZATION,
        null,
        AuditAction.MEMBERSHIP_ROLE_CHANGED,
        AuditTargetType.MEMBERSHIP,
        TARGET,
        Map.of("to", "developer", "from", "admin"));

    // Then
    ArgumentCaptor<AuditActor> actor = ArgumentCaptor.forClass(AuditActor.class);
    ArgumentCaptor<String> details = ArgumentCaptor.forClass(String.class);
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            isNull(),
            actor.capture(),
            eq(AuditAction.MEMBERSHIP_ROLE_CHANGED),
            eq(AuditTargetType.MEMBERSHIP),
            eq(TARGET),
            details.capture(),
            eq("req-42"));
    assertThat(actor.getValue()).isEqualTo(AuditActor.user(USER));
    assertThat(details.getValue()).isEqualTo("{\"from\":\"admin\",\"to\":\"developer\"}");
  }

  @Test
  void givenOperatorActorOutsideRequest_whenRecord_thenNoUserAndNoRequestId() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When
    audit.record(
        AuditActor.operator(),
        ORGANIZATION,
        null,
        AuditAction.MEMBERSHIP_ADDED,
        AuditTargetType.MEMBERSHIP,
        TARGET,
        Map.of("role", "owner", "reason", "legacy-owner-assignment"));

    // Then
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            isNull(),
            eq(AuditActor.operator()),
            eq(AuditAction.MEMBERSHIP_ADDED),
            eq(AuditTargetType.MEMBERSHIP),
            eq(TARGET),
            eq("{\"reason\":\"legacy-owner-assignment\",\"role\":\"owner\"}"),
            isNull());
  }

  /** Keys outside the action's allowlist and values that are free text never reach the log. */
  @ParameterizedTest(name = "{0}: {1}={2}")
  @CsvSource({
    "ORGANIZATION_CREATED,    name,  Acme Payments",
    "ORGANIZATION_RENAMED,    name,  acme",
    "MEMBERSHIP_ROLE_CHANGED, email, dev@example.com",
    "MEMBERSHIP_ROLE_CHANGED, from,  Admin",
    "MEMBERSHIP_ROLE_CHANGED, to,    dev@example.com",
    "MEMBERSHIP_REMOVED,      role,  owner; drop table",
    "MEMBERSHIP_LEFT,         role,  ''",
    "API_KEY_CREATED,         keyPrefix, hr_live_Q7mZx2Lk9pTb_secret",
    "API_KEY_CREATED,         keyPrefix, abc",
    "API_KEY_CREATED,         keyPrefix, Q7mZx2Lk9pTb-x",
    "API_KEY_CREATED,         role,  owner",
    "API_KEY_REVOKED,         keyPrefix, Q7mZx2Lk9pTb",
    "PROJECT_CREATED,         name,  Payments",
    "ENDPOINT_CREATED,        url,   https://example.com/hook",
    "SUBSCRIPTION_ADDED,      eventType, Order.Created",
    "SUBSCRIPTION_ADDED,      eventType, order created",
    "SUBSCRIPTION_ADDED,      eventType, order..created",
    "SUBSCRIPTION_ADDED,      cycleNumber, 1",
    "SUBSCRIPTION_REMOVED,    eventType, ''",
    "DELIVERY_REPLAYED,       cycleNumber, 0",
    "DELIVERY_REPLAYED,       cycleNumber, -1",
    "DELIVERY_REPLAYED,       cycleNumber, 01",
    "DELIVERY_REPLAYED,       cycleNumber, 12345678901",
    "DELIVERY_REPLAYED,       eventType, order.created"
  })
  void givenDetailOutsideAllowlistOrFreeText_whenRecord_thenRefusedAndNothingInserted(
      AuditAction action, String key, String value) {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When / Then
    assertThatThrownBy(() ->
            audit.record(
                ORGANIZATION, null, action, AuditTargetType.MEMBERSHIP, TARGET, Map.of(key, value)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining(value.isEmpty() ? "\u0000" : value);
    verify(repository, never())
        .insert(any(), any(), any(), any(), any(), any(), any(), anyString(), any());
  }

  @Test
  void givenApiKeyCreatedWithMixedCasePrefix_whenRecord_thenPrefixIsTheOnlyDetail() {
    // Given: the public prefix of a console-created key (step A.5), letters of both cases and
    // digits, which no lower-case token rule would admit
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When
    audit.record(
        ORGANIZATION,
        PROJECT,
        AuditAction.API_KEY_CREATED,
        AuditTargetType.API_KEY,
        TARGET,
        Map.of(AuditAction.KEY_PREFIX, "Q7mZx2Lk9pTb"));

    // Then
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(PROJECT),
            eq(AuditActor.user(USER)),
            eq(AuditAction.API_KEY_CREATED),
            eq(AuditTargetType.API_KEY),
            eq(TARGET),
            eq("{\"keyPrefix\":\"Q7mZx2Lk9pTb\"}"),
            isNull());
  }

  @ParameterizedTest(name = "{0}: {1}={2}")
  @CsvSource({
    "SUBSCRIPTION_ADDED,   eventType,   order.created",
    "SUBSCRIPTION_REMOVED, eventType,   invoice_paid-v2",
    "DELIVERY_REPLAYED,    cycleNumber, 1",
    "DELIVERY_REPLAYED,    cycleNumber, 1234567890"
  })
  void givenStepA6DetailOfItsOwnForm_whenRecord_thenStoredAsTheOnlyDetail(
      AuditAction action, String key, String value) {
    // Given: a subscription's validated event type or a replay's new cycle number (step A.6),
    // whose forms no lower-case token rule would admit (dots, digits only)
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));

    // When
    audit.record(
        ORGANIZATION, PROJECT, action, AuditTargetType.ENDPOINT, TARGET, Map.of(key, value));

    // Then
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(PROJECT),
            eq(AuditActor.user(USER)),
            eq(action),
            eq(AuditTargetType.ENDPOINT),
            eq(TARGET),
            eq("{\"" + key + "\":\"" + value + "\"}"),
            isNull());
  }

  @Test
  void givenLongestEventType_whenSubscriptionRecorded_thenStoredWhole() {
    // Given: an event type of the documented 128 characters (EventTypes.MAX_LENGTH)
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));
    String eventType = "a".repeat(64) + "." + "b".repeat(63);

    // When
    audit.record(
        ORGANIZATION,
        PROJECT,
        AuditAction.SUBSCRIPTION_ADDED,
        AuditTargetType.ENDPOINT,
        TARGET,
        Map.of(AuditAction.EVENT_TYPE, eventType));

    // Then: accepted whole, where an ordinary details value stops at 64 characters
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            eq(PROJECT),
            eq(AuditActor.user(USER)),
            eq(AuditAction.SUBSCRIPTION_ADDED),
            eq(AuditTargetType.ENDPOINT),
            eq(TARGET),
            eq("{\"eventType\":\"" + eventType + "\"}"),
            isNull());
  }

  @Test
  void givenEventTypeLongerThan128_whenSubscriptionRecorded_thenRefused() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));
    String eventType = "a".repeat(129);

    // When / Then
    assertThatThrownBy(() ->
            audit.record(
                ORGANIZATION,
                PROJECT,
                AuditAction.SUBSCRIPTION_ADDED,
                AuditTargetType.ENDPOINT,
                TARGET,
                Map.of(AuditAction.EVENT_TYPE, eventType)))
        .isInstanceOf(IllegalArgumentException.class);
    verify(repository, never())
        .insert(any(), any(), any(), any(), any(), any(), any(), anyString(), any());
  }

  @Test
  void givenTooLongRequestId_whenRecord_thenStoredWithoutRequestId() {
    // Given: an MDC value longer than the column (never set so by RequestIdFilter)
    TransactionSynchronizationManager.setActualTransactionActive(true);
    ConsoleContext.set(new ConsoleCaller(USER, "subject", true));
    MDC.put(LogContext.REQUEST_ID, "r".repeat(65));

    // When
    audit.record(
        ORGANIZATION,
        null,
        AuditAction.ORGANIZATION_CREATED,
        AuditTargetType.ORGANIZATION,
        ORGANIZATION,
        Map.of());

    // Then
    verify(repository)
        .insert(
            any(UUID.class),
            eq(ORGANIZATION),
            isNull(),
            eq(AuditActor.user(USER)),
            eq(AuditAction.ORGANIZATION_CREATED),
            eq(AuditTargetType.ORGANIZATION),
            eq(ORGANIZATION),
            eq("{}"),
            isNull());
  }
}
