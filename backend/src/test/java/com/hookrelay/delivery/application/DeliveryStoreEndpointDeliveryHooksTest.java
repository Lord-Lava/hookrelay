package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.delivery.repository.DeliveryStore;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Pure unit tests for {@link DeliveryStoreEndpointDeliveryHooks}: both hooks refuse to run without
 * an active transaction (audit L-23) and otherwise delegate to {@link DeliveryStore}. The SQL is
 * covered against PostgreSQL by {@code DeliveryStoreIntegrationTest} and {@code
 * EndpointLifecycleIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryStoreEndpointDeliveryHooksTest {

  private static final String CANONICAL_URL = "https://8.8.4.31/lifecycle-new";

  @Mock private DeliveryStore deliveryStore;

  @InjectMocks private DeliveryStoreEndpointDeliveryHooks hooks;

  private final UUID projectId = UUID.randomUUID();
  private final UUID endpointId = UUID.randomUUID();

  /** The two hooks, invoked with this test's project and endpoint. */
  enum Hook {
    LOCK_DISPATCH_CONTROL(
        (hooks, test) -> hooks.lockDispatchControl(test.projectId, test.endpointId)),
    RETARGET_NON_TERMINAL_DELIVERIES((hooks, test) ->
        hooks.retargetNonTerminalDeliveries(test.projectId, test.endpointId, CANONICAL_URL));

    private final BiConsumer<
            DeliveryStoreEndpointDeliveryHooks, DeliveryStoreEndpointDeliveryHooksTest>
        call;

    Hook(
        BiConsumer<DeliveryStoreEndpointDeliveryHooks, DeliveryStoreEndpointDeliveryHooksTest>
            call) {
      this.call = call;
    }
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
}
