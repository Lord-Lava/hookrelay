package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.transport.WebhookTransportProperties;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;

/**
 * Pure unit tests for {@link DeliveryTimingInvariants}. The Spring wiring (present only with the
 * dispatcher enabled, startup aborted on a violation) is proven by {@code
 * DispatcherEnabledContextIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryTimingInvariantsTest {

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenLeaseShorterThanAttemptBudget_whenValidate_thenThrowsNamingKeys() {
    // Given: 3 s connect + 3 s handshake + 10 s total + 5 s margin = 21 s > 20 s lease
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(16, "20s"), transport("3s", "3s", "5s", "10s", 16), scheduling(4));

    // When / Then
    assertThatThrownBy(invariants::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Invalid delivery dispatcher configuration:"
                + " hookrelay.delivery.transport.connect-timeout (PT3S) + handshake-timeout (PT3S)"
                + " + total-timeout (PT10S) + PT5S margin = PT21S exceeds"
                + " hookrelay.delivery.dispatcher.lease-duration (PT20S)");
  }

  @Test
  void givenDefaults_whenValidate_thenNoViolation() {
    // Given: every record default, and the application.yml scheduler size
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            new DeliveryDispatcherProperties(null, null, 0, null, null, 0, 0, "node-1", 0, 0),
            new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null),
            scheduling(4));

    // When / Then
    assertThatCode(invariants::afterPropertiesSet).doesNotThrowAnyException();
    assertThat(invariants.violations()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("singleViolations")
  void givenOneBrokenRule_whenValidate_thenOnlyThatRuleIsReported(
      String rule,
      DeliveryDispatcherProperties dispatcher,
      WebhookTransportProperties transport,
      TaskSchedulingProperties scheduling,
      String expectedViolation) {
    // Given
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(dispatcher, transport, scheduling);

    // When / Then
    assertThat(invariants.violations()).containsExactly(expectedViolation);
    assertThatThrownBy(invariants::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(expectedViolation);
  }

  static Stream<Arguments> singleViolations() {
    return Stream.of(
        Arguments.of(
            "attempt budget exceeds the lease",
            dispatcher(16, "15s"),
            transport("2s", "2s", "1s", "8s", 16),
            scheduling(4),
            "hookrelay.delivery.transport.connect-timeout (PT2S) + handshake-timeout (PT2S)"
                + " + total-timeout (PT8S) + PT5S margin = PT17S exceeds"
                + " hookrelay.delivery.dispatcher.lease-duration (PT15S)"),
        Arguments.of(
            "response timeout exceeds total timeout",
            dispatcher(16, "60s"),
            transport("3s", "3s", "12s", "10s", 16),
            scheduling(4),
            "hookrelay.delivery.transport.response-timeout (PT12S) exceeds"
                + " hookrelay.delivery.transport.total-timeout (PT10S)"),
        Arguments.of(
            "fewer connections than workers",
            dispatcher(32, "60s"),
            transport("3s", "3s", "5s", "10s", 16),
            scheduling(4),
            "hookrelay.delivery.transport.max-connections (16) is below"
                + " hookrelay.delivery.dispatcher.max-concurrent-claims (32)"),
        Arguments.of(
            "scheduler pool smaller than the number of loops",
            dispatcher(16, "60s"),
            transport("3s", "3s", "5s", "10s", 16),
            scheduling(1),
            "spring.task.scheduling.pool.size (1) is below 4 (one thread per scheduled loop)"));
  }

  @Test
  void givenAttemptBudgetEqualToLease_whenValidate_thenAccepted() {
    // Given: 3 s + 3 s + 10 s + 5 s = 21 s, exactly the lease
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(16, "21s"), transport("3s", "3s", "5s", "10s", 16), scheduling(4));

    // When / Then
    assertThat(invariants.violations()).isEmpty();
  }

  @Test
  void givenSeveralBrokenRules_whenValidate_thenAllAreReportedTogether() {
    // Given
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(32, "10s"), transport("3s", "3s", "12s", "10s", 16), scheduling(2));

    // When / Then
    assertThat(invariants.violations()).hasSize(4);
    assertThatThrownBy(invariants::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("lease-duration (PT10S)")
        .hasMessageContaining("response-timeout (PT12S)")
        .hasMessageContaining("max-concurrent-claims (32)")
        .hasMessageContaining("spring.task.scheduling.pool.size (2)");
  }

  // ==================== ATTEMPT BUDGET TESTS ====================

  @Test
  void givenTransportTimeouts_whenAttemptBudget_thenConnectPlusHandshakePlusTotalPlusMargin() {
    // Given
    WebhookTransportProperties defaults =
        new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null);
    WebhookTransportProperties custom =
        new WebhookTransportProperties(
            Duration.ofSeconds(2),
            Duration.ofSeconds(4),
            Duration.ofSeconds(7),
            0,
            0,
            0,
            null,
            Duration.ofSeconds(1));

    // When / Then: the lease an attempt needs left when it starts (CodeRabbit PR #26 B8)
    assertThat(DeliveryTimingInvariants.attemptBudget(defaults)).isEqualTo(Duration.ofSeconds(21));
    assertThat(DeliveryTimingInvariants.attemptBudget(custom)).isEqualTo(Duration.ofSeconds(15));
  }

  // ==================== HELPERS ====================

  private static DeliveryDispatcherProperties dispatcher(int maxConcurrentClaims, String lease) {
    return new DeliveryDispatcherProperties(
        true, null, maxConcurrentClaims, duration(lease), null, 0, 0, "node-1", 0, 0);
  }

  private static WebhookTransportProperties transport(
      String connect, String handshake, String response, String total, int maxConnections) {
    return new WebhookTransportProperties(
        duration(connect),
        duration(response),
        duration(total),
        0,
        maxConnections,
        0,
        null,
        duration(handshake));
  }

  private static Duration duration(String value) {
    return Duration.parse("PT" + value.toUpperCase());
  }

  private static TaskSchedulingProperties scheduling(int poolSize) {
    TaskSchedulingProperties properties = new TaskSchedulingProperties();
    properties.getPool().setSize(poolSize);
    return properties;
  }
}
