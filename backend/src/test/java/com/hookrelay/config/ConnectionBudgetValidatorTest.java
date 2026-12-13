package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.FanoutProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Instant;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;

/**
 * Pure unit tests for {@link ConnectionBudgetValidator}: the budget arithmetic on plain values and
 * the mapping of the configuration beans onto it. That an application context refuses to start on a
 * violation is proven by {@code ConnectionBudgetIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class ConnectionBudgetValidatorTest {

  @Mock private ObjectProvider<DeliveryDispatcherProperties> dispatcherProvider;
  @Mock private ObjectProvider<TomcatServerProperties> tomcatProvider;
  @Mock private DataSource plainDataSource;

  private HikariDataSource hikari;
  private TaskSchedulingProperties scheduling;

  @BeforeEach
  void setUp() {
    hikari = new HikariDataSource();
    scheduling = new TaskSchedulingProperties();
    scheduling.getPool().setSize(4);
  }

  @AfterEach
  void closePool() {
    hikari.close();
  }

  // ==================== BUDGET ARITHMETIC TESTS ====================

  @ParameterizedTest(name = "pool {0} < {5}: scheduler {1}, fan-out {2}, workers {3}")
  @CsvSource({
    // pool, scheduler, fan-out, workers, tomcat, required
    "17, 4, 2, 16, 48, 18",
    "13, 4, 2, 4, 48, 14",
    "7, 4, 0, 0, 0, 8",
    "15, 4, 0, 16, 48, 16",
    "19, 5, 8, 1000, 0, 25",
    // six scheduler threads (step A.7) with every component enabled
    "19, 6, 2, 16, 48, 20",
    // application.yml's seven scheduler threads (the email loop, docs/EMAIL_PLAN.md) with every
    // component enabled
    "20, 7, 2, 16, 48, 21"
  })
  void givenPoolBelowBackgroundDemand_whenValidate_thenThrowsNamingKeys(
      int pool, int scheduler, int fanout, int workers, int tomcat, int required) {
    // Given
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(pool, scheduler, fanout, workers, tomcat);

    // When / Then
    assertThatThrownBy(validator::check)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "spring.datasource.hikari.maximum-pool-size (DB_POOL_MAX_SIZE) is "
                + pool
                + " but must be at least "
                + required)
        .hasMessageContaining("spring.task.scheduling.pool.size (" + scheduler + ")")
        .hasMessageContaining("hookrelay.fanout.concurrency (" + fanout + ";")
        .hasMessageContaining(
            "hookrelay.delivery.dispatcher.max-concurrent-claims (" + workers + ";")
        .hasMessageContaining("web floor (4)");
  }

  @ParameterizedTest(name = "pool {0}: scheduler {1}, fan-out {2}, workers {3}, tomcat {4}")
  @CsvSource({
    // application.yml defaults with every component enabled: 6 + 2 + 8 + 4 = 20 <= 24 (the sixth
    // scheduler thread is step A.7's offboarding loop)
    "24, 6, 2, 16, 48",
    // the same exactly at the budget (the test profile's Hikari maximum)
    "20, 6, 2, 16, 40",
    // four scheduler threads: 4 + 2 + 8 + 4 = 18 <= 24
    "24, 4, 2, 16, 48",
    // exactly at the budget
    "18, 4, 2, 16, 36",
    // test profile with everything off: 4 + 0 + 0 + 4
    "8, 4, 0, 0, 0",
    // the worker reserve is capped at 8
    "18, 4, 2, 1000, 36"
  })
  void givenDefaults_whenValidate_thenPasses(
      int pool, int scheduler, int fanout, int workers, int tomcat) {
    // Given
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(pool, scheduler, fanout, workers, tomcat);

    // When
    Optional<String> warning = validator.check();

    // Then
    assertThat(warning).isEmpty();
  }

  @ParameterizedTest(name = "tomcat {1} > 2 x pool {0}")
  @CsvSource({"24, 49", "24, 200", "18, 37"})
  void givenTomcatThreadsAboveTwicePool_whenValidate_thenWarnsOnly(int pool, int tomcat) {
    // Given
    ConnectionBudgetValidator validator = new ConnectionBudgetValidator(pool, 4, 2, 16, tomcat);

    // When
    Optional<String> warning = validator.check();

    // Then
    assertThat(warning)
        .hasValueSatisfying(message ->
            assertThat(message)
                .contains("server.tomcat.threads.max (HTTP_MAX_THREADS) is " + tomcat)
                .contains("spring.datasource.hikari.maximum-pool-size (DB_POOL_MAX_SIZE) " + pool)
                .contains("503"));
  }

  // ==================== CONFIGURATION MAPPING TESTS ====================

  @Test
  void givenEveryComponentEnabledAndPoolTooSmall_whenStarted_thenFailsWithConfiguredValues() {
    // Given
    hikari.setMaximumPoolSize(17);
    when(dispatcherProvider.getIfAvailable()).thenReturn(dispatcher(true, 16));
    when(tomcatProvider.getIfAvailable()).thenReturn(tomcat(48));
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(
            hikari, scheduling, fanout(true, 2), dispatcherProvider, tomcatProvider);

    // When / Then
    assertThatThrownBy(validator::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("is 17 but must be at least 18")
        .hasMessageContaining("hookrelay.fanout.concurrency (2;")
        .hasMessageContaining("max-concurrent-claims (16;");
  }

  @Test
  void givenFanoutAndDispatcherDisabled_whenStarted_thenTheyReserveNothing() {
    // Given: 4 scheduler threads + 4 web floor = 8
    hikari.setMaximumPoolSize(8);
    when(dispatcherProvider.getIfAvailable()).thenReturn(null);
    when(tomcatProvider.getIfAvailable()).thenReturn(null);
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(
            hikari, scheduling, fanout(false, 8), dispatcherProvider, tomcatProvider);

    // When
    Optional<String> warning = validator.check();

    // Then
    assertThat(warning).isEmpty();
  }

  @Test
  void givenDefaultTomcatThreads_whenStarted_thenWarnsAboutTwoHundredThreads() {
    // Given
    hikari.setMaximumPoolSize(24);
    when(dispatcherProvider.getIfAvailable()).thenReturn(dispatcher(true, 16));
    when(tomcatProvider.getIfAvailable()).thenReturn(new TomcatServerProperties());
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(
            hikari, scheduling, fanout(true, 2), dispatcherProvider, tomcatProvider);

    // When
    Optional<String> warning = validator.check();

    // Then
    assertThat(warning).hasValueSatisfying(message -> assertThat(message).contains("is 200"));
  }

  @Test
  void givenNonHikariDataSource_whenStarted_thenCheckSkipped() {
    // Given
    when(dispatcherProvider.getIfAvailable()).thenReturn(dispatcher(true, 16));
    when(tomcatProvider.getIfAvailable()).thenReturn(tomcat(48));
    ConnectionBudgetValidator validator =
        new ConnectionBudgetValidator(
            plainDataSource, scheduling, fanout(true, 2), dispatcherProvider, tomcatProvider);

    // When / Then: an unknown pool size would fail the budget if it were checked
    assertThatCode(validator::afterPropertiesSet).doesNotThrowAnyException();
  }

  // ==================== HELPERS ====================

  private static FanoutProperties fanout(boolean enabled, int concurrency) {
    return new FanoutProperties(
        enabled,
        enabled,
        enabled ? Instant.parse("2000-01-01T00:00:00Z") : null,
        concurrency,
        10,
        null);
  }

  private static DeliveryDispatcherProperties dispatcher(boolean enabled, int workers) {
    return new DeliveryDispatcherProperties(
        enabled, null, workers, null, null, 0, 0, "test-instance", 0, 0, null);
  }

  private static TomcatServerProperties tomcat(int maxThreads) {
    TomcatServerProperties properties = new TomcatServerProperties();
    properties.getThreads().setMax(maxThreads);
    return properties;
  }
}
