package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hookrelay.security.SigningSecretService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link DeliveryDispatcherStartupValidator}. The Spring wiring (validator
 * present only with the dispatcher enabled, startup aborted without a key) is proven by {@code
 * DispatcherEnabledContextIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryDispatcherStartupValidatorTest {

  @Mock private SigningSecretService signingSecretService;

  @InjectMocks private DeliveryDispatcherStartupValidator validator;

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenUnconfiguredSigningService_whenAfterPropertiesSet_thenThrowsIllegalStateWithKeyName() {
    // Given
    when(signingSecretService.isConfigured()).thenReturn(false);

    // When / Then
    assertThatThrownBy(validator::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "hookrelay.delivery.dispatcher.enabled=true requires a configured"
                + " hookrelay.signing.encryption-key (SIGNING_ENCRYPTION_KEY)");
    verify(signingSecretService).isConfigured();
  }

  @Test
  void givenConfiguredSigningService_whenAfterPropertiesSet_thenReturnsNormally() {
    // Given
    when(signingSecretService.isConfigured()).thenReturn(true);

    // When / Then
    assertThatCode(validator::afterPropertiesSet).doesNotThrowAnyException();
    verify(signingSecretService).isConfigured();
  }
}
