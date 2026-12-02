package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for the lease-owner rule, the housekeeping batch bounds and the claim intervals
 * (remediation step R5.4b) of {@link DeliveryDispatcherProperties}.
 */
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

  // ==================== HOUSEKEEPING BATCH TESTS ====================

  @Test
  void givenUnsetHousekeepingKeys_whenCreated_thenBatchOfFiveHundredAndTwentyBatchesPerTick() {
    // When
    DeliveryDispatcherProperties properties = properties("node-1");

    // Then
    assertThat(properties.housekeepingBatchSize()).isEqualTo(500);
    assertThat(properties.maxBatchesPerTick()).isEqualTo(20);
  }

  @ParameterizedTest
  @CsvSource({"1, 1", "1000, 100", "250, 5"})
  void givenHousekeepingValuesInBounds_whenCreated_thenKept(int batchSize, int maxBatches) {
    // When
    DeliveryDispatcherProperties properties = housekeeping(batchSize, maxBatches);

    // Then
    assertThat(properties.housekeepingBatchSize()).isEqualTo(batchSize);
    assertThat(properties.maxBatchesPerTick()).isEqualTo(maxBatches);
  }

  @ParameterizedTest
  @CsvSource({"1001, 20", "500, 101"})
  void givenHousekeepingValueAboveBound_whenCreated_thenRejectedNamingTheKeys(
      int batchSize, int maxBatches) {
    // When / Then
    assertThatThrownBy(() -> housekeeping(batchSize, maxBatches))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("housekeeping-batch-size")
        .hasMessageContaining("max-batches-per-tick");
  }

  // ==================== CLAIM INTERVAL TESTS ====================

  @Test
  void givenUnsetClaimIntervals_whenCreated_thenPollingTwoHundredFiftyAndMinimumTwentyFiveMillis() {
    // When
    DeliveryDispatcherProperties properties = properties("node-1");

    // Then
    assertThat(properties.pollingInterval()).isEqualTo(Duration.ofMillis(250));
    assertThat(properties.minClaimInterval()).isEqualTo(Duration.ofMillis(25));
  }

  @ParameterizedTest
  @CsvSource({"PT0.01S, PT0.01S", "PT0.025S, PT0.025S", "PT0.026S, PT0.025S", "PT1S, PT0.025S"})
  void givenOmittedMinimum_whenCreated_thenDefaultsToShorterOfTwentyFiveMillisAndPollingInterval(
      String pollingInterval, String expectedMinimum) {
    // When: a polling interval below 25 ms was valid before min-claim-interval existed
    DeliveryDispatcherProperties properties =
        new DeliveryDispatcherProperties(
            true, Duration.parse(pollingInterval), 0, null, null, 0, 0, "node-1", 0, 0, null);

    // Then
    assertThat(properties.pollingInterval()).isEqualTo(Duration.parse(pollingInterval));
    assertThat(properties.minClaimInterval()).isEqualTo(Duration.parse(expectedMinimum));
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0.001S", "PT0.025S", "PT0.25S"})
  void givenMinimumWithinPollingInterval_whenCreated_thenKept(String minimum) {
    // When: up to and including the polling interval (equal turns the trigger off)
    DeliveryDispatcherProperties properties = claimIntervals(Duration.parse(minimum));

    // Then
    assertThat(properties.minClaimInterval()).isEqualTo(Duration.parse(minimum));
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT-0.001S", "PT0.251S"})
  void givenMinimumNotPositiveOrAbovePollingInterval_whenCreated_thenRejectedNamingTheKey(
      String minimum) {
    // When / Then
    assertThatThrownBy(() -> claimIntervals(Duration.parse(minimum)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("hookrelay.delivery.dispatcher.min-claim-interval");
  }

  private static DeliveryDispatcherProperties claimIntervals(Duration minimum) {
    return new DeliveryDispatcherProperties(
        true, Duration.ofMillis(250), 0, null, null, 0, 0, "node-1", 0, 0, minimum);
  }

  private static DeliveryDispatcherProperties housekeeping(int batchSize, int maxBatches) {
    return new DeliveryDispatcherProperties(
        true, null, 0, null, null, 0, 0, "node-1", batchSize, maxBatches, null);
  }

  private static DeliveryDispatcherProperties properties(String instanceId) {
    return new DeliveryDispatcherProperties(
        true, null, 0, null, null, 0, 0, instanceId, 0, 0, null);
  }
}
