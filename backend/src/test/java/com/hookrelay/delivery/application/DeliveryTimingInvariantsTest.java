package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Pure unit tests for {@link DeliveryTimingInvariants}. The Spring wiring (present only with the
 * dispatcher enabled, startup aborted on a violation) is proven by {@code
 * DispatcherEnabledContextIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class DeliveryTimingInvariantsTest {

  /** {@code spring.datasource.hikari.connection-timeout} of application.yml. */
  private static final Duration POOL_WAIT = Duration.ofSeconds(2);

  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  @BeforeEach
  void captureLogs() {
    logs.start();
    ((Logger) LoggerFactory.getLogger(DeliveryTimingInvariants.class)).addAppender(logs);
  }

  @AfterEach
  void releaseLogs() {
    ((Logger) LoggerFactory.getLogger(DeliveryTimingInvariants.class)).detachAppender(logs);
    logs.stop();
  }

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenLeaseShorterThanAttemptBudget_whenValidate_thenThrowsNamingKeys() {
    // Given: 3 s connect + 3 s handshake + 10 s total + 5 s margin = 21 s budget, plus the 8 s
    // preparation margin (4 x 2 s pool wait) = 29 s > 20 s lease
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(16, "20s"),
            transport("3s", "3s", "5s", "10s", 16),
            scheduling(4),
            POOL_WAIT);

    // When / Then
    assertThatThrownBy(invariants::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Invalid delivery dispatcher configuration:"
                + " hookrelay.delivery.transport.connect-timeout (PT3S) + handshake-timeout (PT3S)"
                + " + total-timeout (PT10S) + PT5S margin = attempt budget PT21S, plus preparation"
                + " margin PT8S (the larger of PT5S and 4 x"
                + " spring.datasource.hikari.connection-timeout (PT2S)) = PT29S exceeds"
                + " hookrelay.delivery.dispatcher.lease-duration (PT20S)");
  }

  @Test
  void givenDefaults_whenValidate_thenNoViolation() {
    // Given: every record default, and the application.yml scheduler size
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            new DeliveryDispatcherProperties(null, null, 0, null, null, 0, 0, "node-1", 0, 0, null),
            new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null),
            scheduling(4),
            POOL_WAIT);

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
        new DeliveryTimingInvariants(dispatcher, transport, scheduling, POOL_WAIT);

    // When / Then
    assertThat(invariants.violations()).containsExactly(expectedViolation);
    assertThatThrownBy(invariants::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(expectedViolation);
  }

  static Stream<Arguments> singleViolations() {
    return Stream.of(
        Arguments.of(
            "attempt budget plus preparation margin exceeds the lease",
            dispatcher(16, "24s"),
            transport("2s", "2s", "1s", "8s", 16),
            scheduling(4),
            "hookrelay.delivery.transport.connect-timeout (PT2S) + handshake-timeout (PT2S)"
                + " + total-timeout (PT8S) + PT5S margin = attempt budget PT17S, plus preparation"
                + " margin PT8S (the larger of PT5S and 4 x"
                + " spring.datasource.hikari.connection-timeout (PT2S)) = PT25S exceeds"
                + " hookrelay.delivery.dispatcher.lease-duration (PT24S)"),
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

  @ParameterizedTest(name = "lease {0} with a {1} pool wait")
  @CsvSource({
    // lease equal to the 21 s attempt budget: every claim would be handed back (review issue 1)
    "21s, 2s",
    // one second short of budget + preparation margin (21 s + 8 s)
    "28s, 2s",
    // the 5 s floor applies to short pool waits: 21 s + 5 s = 26 s
    "25s, 250ms",
    // a longer pool wait widens the margin: 21 s + 4 x 3 s = 33 s
    "32s, 3s"
  })
  void givenLeaseShorterThanAttemptBudgetPlusPreparationMargin_whenValidate_thenRejected(
      String lease, String poolWait) {
    // Given: the default transport bounds (attempt budget 21 s)
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(16, lease),
            transport("3s", "3s", "5s", "10s", 16),
            scheduling(4),
            duration(poolWait));

    // When / Then
    assertThat(invariants.violations())
        .singleElement()
        .asString()
        .contains("attempt budget PT21S")
        .contains("spring.datasource.hikari.connection-timeout (" + duration(poolWait) + ")")
        .endsWith("hookrelay.delivery.dispatcher.lease-duration (" + duration(lease) + ")");
    assertThatThrownBy(invariants::afterPropertiesSet).isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest(name = "lease {0} with a {1} pool wait")
  @CsvSource({"29s, 2s", "26s, 250ms", "26s, 1s", "33s, 3s", "60s, 2s"})
  void givenLeaseOfAtLeastAttemptBudgetPlusPreparationMargin_whenValidate_thenAccepted(
      String lease, String poolWait) {
    // Given: the default transport bounds (attempt budget 21 s)
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(16, lease),
            transport("3s", "3s", "5s", "10s", 16),
            scheduling(4),
            duration(poolWait));

    // When / Then
    assertThat(invariants.violations()).isEmpty();
    assertThatCode(invariants::afterPropertiesSet).doesNotThrowAnyException();
  }

  @Test
  void givenSeveralBrokenRules_whenValidate_thenAllAreReportedTogether() {
    // Given
    DeliveryTimingInvariants invariants =
        new DeliveryTimingInvariants(
            dispatcher(32, "10s"),
            transport("3s", "3s", "12s", "10s", 16),
            scheduling(2),
            POOL_WAIT);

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

  @ParameterizedTest(name = "pool wait {0} -> margin {1}")
  @CsvSource({"0s, 5s", "250ms, 5s", "1250ms, 5s", "1500ms, 6s", "2s, 8s", "30s, 120s"})
  void givenPoolWait_whenPreparationMargin_thenLargerOfFiveSecondsAndFourWaits(
      String poolWait, String expectedMargin) {
    // When / Then
    assertThat(DeliveryTimingInvariants.preparationMargin(duration(poolWait)))
        .isEqualTo(duration(expectedMargin));
  }

  @Test
  void givenDefaults_whenMinimumLease_thenAttemptBudgetPlusEightSecondsWellBelowTheDefaultLease() {
    // Given: the record defaults and the application.yml pool wait of 2 s
    WebhookTransportProperties defaults =
        new WebhookTransportProperties(null, null, null, 0, 0, 0, null, null);

    // When
    Duration minimum = DeliveryTimingInvariants.minimumLease(defaults, POOL_WAIT);

    // Then: 21 s + 8 s, leaving 31 s of the default 60 s lease
    assertThat(minimum).isEqualTo(Duration.ofSeconds(29));
    assertThat(new DeliveryDispatcherProperties(null, null, 0, null, null, 0, 0, "n", 0, 0, null))
        .extracting(DeliveryDispatcherProperties::leaseDuration)
        .isEqualTo(minimum.plusSeconds(31));
  }

  // ==================== POOL WAIT TESTS ====================

  @Test
  void givenHikariDataSource_whenConnectionTimeout_thenPoolConnectionTimeout() {
    // Given
    try (HikariDataSource hikari = new HikariDataSource()) {
      hikari.setConnectionTimeout(2_500);

      // When / Then
      assertThat(DeliveryTimingInvariants.connectionTimeout(hikari))
          .isEqualTo(Duration.ofMillis(2_500));
      assertThat(logs.list).isEmpty();
    }
  }

  @Test
  void givenHikariDataSourceBehindAWrapper_whenConnectionTimeout_thenUnwrapsThePoolTimeout() {
    // Given: a delegating proxy, as a transaction-aware or lazy-connection proxy would add (PR #26
    // review 2, nit 4: the wrapped pool's wait was ignored)
    try (HikariDataSource hikari = new HikariDataSource()) {
      hikari.setConnectionTimeout(3_000);
      DataSource wrapped = new DelegatingDataSource(hikari);

      // When / Then
      assertThat(DeliveryTimingInvariants.connectionTimeout(wrapped))
          .isEqualTo(Duration.ofSeconds(3));
      assertThat(logs.list).isEmpty();
    }
  }

  @Test
  void givenOtherDataSource_whenConnectionTimeout_thenZeroSoTheFloorAppliesWithAWarning() {
    // Given
    DataSource other = mock(DataSource.class);

    // When
    Duration timeout = DeliveryTimingInvariants.connectionTimeout(other);

    // Then: the 5 s floor applies, and the startup log says so instead of falling back silently
    assertThat(timeout).isZero();
    assertThat(DeliveryTimingInvariants.preparationMargin(Duration.ZERO))
        .isEqualTo(Duration.ofSeconds(5));
    assertThat(logs.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.WARN);
          assertThat(event.getFormattedMessage())
              .contains("not a HikariDataSource")
              .contains("PT5S floor")
              .contains("spring.datasource.hikari.connection-timeout")
              .contains("hookrelay.delivery.dispatcher.lease-duration");
        });
  }

  @Test
  void givenUnwrapFails_whenConnectionTimeout_thenZeroWithOneWarningNamingTheCause()
      throws Exception {
    // Given: a proxy that claims to wrap a Hikari pool but fails to unwrap it (PR #26 review 3)
    DataSource failing = mock(DataSource.class);
    when(failing.isWrapperFor(HikariDataSource.class)).thenReturn(true);
    when(failing.unwrap(HikariDataSource.class)).thenThrow(new SQLException("proxy closed"));

    // When
    Duration timeout = DeliveryTimingInvariants.connectionTimeout(failing);

    // Then: the floor applies and exactly one WARN explains why
    assertThat(timeout).isZero();
    assertThat(logs.list)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.getLevel()).isEqualTo(Level.WARN);
          assertThat(event.getFormattedMessage())
              .contains("could not be unwrapped to a HikariDataSource (SQLException)")
              .contains("PT5S floor")
              .doesNotContain("proxy closed");
        });
  }

  // ==================== HELPERS ====================

  private static DeliveryDispatcherProperties dispatcher(int maxConcurrentClaims, String lease) {
    return new DeliveryDispatcherProperties(
        true, null, maxConcurrentClaims, duration(lease), null, 0, 0, "node-1", 0, 0, null);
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
    return value.endsWith("ms")
        ? Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2)))
        : Duration.parse("PT" + value.toUpperCase());
  }

  private static TaskSchedulingProperties scheduling(int poolSize) {
    TaskSchedulingProperties properties = new TaskSchedulingProperties();
    properties.getPool().setSize(poolSize);
    return properties;
  }
}
