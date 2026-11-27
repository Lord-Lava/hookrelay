package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.DeliveryPolicy;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link DeliveryPolicyProvider}, the single source of cycle limits. */
@ExtendWith(MockitoExtension.class)
class DeliveryPolicyProviderTest {

  // ==================== POLICY TESTS ====================

  @Test
  void givenDefaultProperties_whenReadingProvider_thenPolicyIsV2WithEightAttemptsAnd24hHorizon() {
    // Given
    DeliveryPolicyProvider provider = new DeliveryPolicyProvider(RetryPolicyProperties.defaults());

    // When
    DeliveryPolicy policy = provider.current();

    // Then
    assertThat(policy.version()).isEqualTo("v2");
    assertThat(policy.maxAttempts()).isEqualTo(8);
    assertThat(policy.horizon()).isEqualTo(Duration.ofHours(24));
  }

  @Test
  void givenCustomSchedule_whenReadingProvider_thenAttemptsAreStepsPlusOneAndHorizonConfigured() {
    // Given: the pre-v2 nominal window as an explicit schedule (ADR-018 rollback form)
    RetryPolicyProperties properties =
        new RetryPolicyProperties(
            List.of(
                Duration.ofSeconds(10),
                Duration.ofSeconds(20),
                Duration.ofSeconds(40),
                Duration.ofSeconds(80),
                Duration.ofSeconds(160),
                Duration.ofSeconds(320),
                Duration.ofSeconds(640)),
            Duration.ofHours(12),
            null,
            null,
            "v2-rollback");

    // When
    DeliveryPolicy policy = new DeliveryPolicyProvider(properties).current();

    // Then
    assertThat(policy.version()).isEqualTo("v2-rollback");
    assertThat(policy.maxAttempts()).isEqualTo(8);
    assertThat(policy.horizon()).isEqualTo(Duration.ofHours(12));
  }

  @Test
  void givenProvider_whenReadTwice_thenSameImmutablePolicy() {
    // Given
    DeliveryPolicyProvider provider = new DeliveryPolicyProvider(RetryPolicyProperties.defaults());

    // When / Then
    assertThat(provider.current()).isSameAs(provider.current());
  }
}
