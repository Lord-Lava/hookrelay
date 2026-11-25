package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for the lease-owner rule of {@link DeliveryDispatcherProperties}. */
@ExtendWith(MockitoExtension.class)
class DeliveryDispatcherPropertiesTest {

  // ==================== INSTANCE ID TESTS ====================

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   "})
  void givenBlankInstanceId_whenCreated_thenDefaultsToSanitizedHostnameAndPid(String instanceId) {
    // When
    DeliveryDispatcherProperties properties = properties(instanceId);

    // Then
    assertThat(properties.instanceId())
        .matches("[A-Za-z0-9._:-]{1,80}")
        .endsWith("-" + ProcessHandle.current().pid());
  }

  @Test
  void givenConfiguredInstanceId_whenCreated_thenKeptAsLeaseOwner() {
    // When
    DeliveryDispatcherProperties properties = properties("eu-west-1a:node-7");

    // Then
    assertThat(properties.instanceId()).isEqualTo("eu-west-1a:node-7");
    assertThat(properties.maxConcurrentClaims()).isEqualTo(16);
    assertThat(properties.leaseDuration()).hasSeconds(60);
  }

  @Test
  void givenAnyHostName_whenDefaultInstanceIdDerived_thenFitsTheLeaseOwnerAlphabet() {
    // When
    String defaultId = DeliveryDispatcherProperties.defaultInstanceId();

    // Then
    assertThat(DeliveryDispatcherProperties.INSTANCE_ID.matcher(defaultId).matches()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"node 1", "node/1", "nöde-1"})
  void givenInstanceIdOutsideAlphabet_whenCreated_thenRejectedNamingTheKey(String instanceId) {
    // When / Then
    assertThatThrownBy(() -> properties(instanceId))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.dispatcher.instance-id");
  }

  @Test
  void givenInstanceIdLongerThanEightyCharacters_whenCreated_thenRejected() {
    // When / Then
    assertThatThrownBy(() -> properties("n".repeat(81)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.dispatcher.instance-id");
  }

  private static DeliveryDispatcherProperties properties(String instanceId) {
    return new DeliveryDispatcherProperties(
        true, null, 0, null, null, 0, 0, 0, 0, 0, 0, null, instanceId);
  }
}
