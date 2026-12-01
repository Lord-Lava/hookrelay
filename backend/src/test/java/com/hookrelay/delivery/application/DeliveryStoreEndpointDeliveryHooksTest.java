package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.repository.DeliveryStore;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link DeliveryStoreEndpointDeliveryHooks}: every hook refuses to run without
 * an active transaction (audit L-23) and otherwise delegates to {@link DeliveryStore}; a deletion's
 * cancellation carries {@code ENDPOINT_DELETED} and the configured statement bound. The SQL is
 * covered against PostgreSQL by {@code DeliveryStoreIntegrationTest}, {@code
 * EndpointLifecycleIntegrationTest} and {@code EndpointDeletionIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryStoreEndpointDeliveryHooksTest {

  private static final String CANONICAL_URL = "https://8.8.4.31/lifecycle-new";

  @Mock private DeliveryStore deliveryStore;

  private DeliveryStoreEndpointDeliveryHooks hooks;

  private final UUID projectId = UUID.randomUUID();
  private final UUID endpointId = UUID.randomUUID();

  /** The hooks, invoked with this test's project and endpoint. */
  enum Hook {
    LOCK_DISPATCH_CONTROL(
        (hooks, test) -> hooks.lockDispatchControl(test.projectId, test.endpointId)),
    RETARGET_NON_TERMINAL_DELIVERIES((hooks, test) ->
        hooks.retargetNonTerminalDeliveries(test.projectId, test.endpointId, CANONICAL_URL)),
    CANCEL_QUEUED_DELIVERIES(
        (hooks, test) -> hooks.cancelQueuedDeliveries(test.projectId, test.endpointId));

    private final BiConsumer<
            DeliveryStoreEndpointDeliveryHooks, DeliveryStoreEndpointDeliveryHooksTest>
        call;

    Hook(
        BiConsumer<DeliveryStoreEndpointDeliveryHooks, DeliveryStoreEndpointDeliveryHooksTest>
            call) {
      this.call = call;
    }
  }

  @BeforeEach
  void createHooks() {
    // Constructed explicitly: the class has a second, test-bound constructor, which @InjectMocks
    // would pick
    hooks = new DeliveryStoreEndpointDeliveryHooks(deliveryStore);
  }

  @AfterEach
  void clearTransactionFlag() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== TRANSACTION GUARD TESTS ====================

  @ParameterizedTest
  @EnumSource(Hook.class)
  void givenNoActiveTransaction_whenHookCalled_thenIllegalStateAndStoreUntouched(Hook hook) {
    // Given: no transaction is active on this thread
    TransactionSynchronizationManager.setActualTransactionActive(false);

    // When / Then
    assertThatThrownBy(() -> hook.call.accept(hooks, this))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("transaction");
    verifyNoInteractions(deliveryStore);
  }

  // ==================== DELEGATION TESTS ====================

  @Test
  void givenActiveTransaction_whenLockDispatchControl_thenStoreLocksTheControlRow() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When
    hooks.lockDispatchControl(projectId, endpointId);

    // Then
    verify(deliveryStore).lockEndpointDispatchControl(projectId, endpointId);
  }

  @Test
  void givenActiveTransaction_whenRetargetNonTerminalDeliveries_thenReturnsRowsRetargeted() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    when(deliveryStore.retargetNonTerminalDeliveries(projectId, endpointId, CANONICAL_URL))
        .thenReturn(new DeliveryStore.Retargeted(1200, 3));

    // When
    int retargeted = hooks.retargetNonTerminalDeliveries(projectId, endpointId, CANONICAL_URL);

    // Then
    assertThat(retargeted).isEqualTo(1200);
    verify(deliveryStore).retargetNonTerminalDeliveries(projectId, endpointId, CANONICAL_URL);
  }

  @Test
  void
      givenActiveTransaction_whenCancelQueuedDeliveries_thenStoreCancelsWithEndpointDeletedAndFullBound() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    when(deliveryStore.cancelQueuedDeliveriesForEndpoint(
            projectId, endpointId, DeliveryErrorCodes.ENDPOINT_DELETED, 20))
        .thenReturn(new DeliveryStore.Cancelled(1250, 3));

    // When
    int cancelled = hooks.cancelQueuedDeliveries(projectId, endpointId);

    // Then: the production bound is 20 statements of 500 rows
    assertThat(cancelled).isEqualTo(1250);
    verify(deliveryStore)
        .cancelQueuedDeliveriesForEndpoint(
            projectId,
            endpointId,
            DeliveryErrorCodes.ENDPOINT_DELETED,
            DeliveryStore.MAX_CANCEL_BATCHES);
  }

  @Test
  void givenLowerBound_whenCancelQueuedDeliveries_thenStoreGetsThatBound() {
    // Given
    TransactionSynchronizationManager.setActualTransactionActive(true);
    DeliveryStoreEndpointDeliveryHooks bounded =
        new DeliveryStoreEndpointDeliveryHooks(deliveryStore, 2);
    when(deliveryStore.cancelQueuedDeliveriesForEndpoint(
            projectId, endpointId, DeliveryErrorCodes.ENDPOINT_DELETED, 2))
        .thenReturn(new DeliveryStore.Cancelled(1000, 2));

    // When
    int cancelled = bounded.cancelQueuedDeliveries(projectId, endpointId);

    // Then
    assertThat(cancelled).isEqualTo(1000);
  }

  // ==================== CONSTRUCTION TESTS ====================

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 21})
  void givenBoundOutsideOneToTwenty_whenConstructed_thenIllegalArgument(int maxCancelBatches) {
    // When / Then
    assertThatThrownBy(
            () -> new DeliveryStoreEndpointDeliveryHooks(deliveryStore, maxCancelBatches))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(deliveryStore);
  }
}
