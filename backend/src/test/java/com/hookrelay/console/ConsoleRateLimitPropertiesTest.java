package com.hookrelay.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.console.ConsoleRateLimitProperties.ActionQuota;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Binding of {@code hookrelay.console.rate-limit.*} ({@code docs/AUTH_PLAN.md} step A.8, G and
 * Section 8) through Spring Boot's configuration-properties binder: the approved defaults, the
 * overrides of one action, and start-up failures for an unknown action key, an unknown setting and
 * every non-positive or out-of-range value, each naming the property. The context holds only the
 * binding.
 */
class ConsoleRateLimitPropertiesTest {

  private static final String PREFIX = "hookrelay.console.rate-limit.";

  private final ApplicationContextRunner context =
      new ApplicationContextRunner().withUserConfiguration(BindingConfiguration.class);

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ConsoleProperties.class)
  static class BindingConfiguration {}

  // ==================== DEFAULTS ====================

  @Test
  void givenNoRateLimitSettings_whenBound_thenApprovedRequestWindow() {
    // When
    context.run(bound -> {
      // Then: 600 console requests per user and 60-second window (approved 2026-12-05)
      assertThat(bound).hasNotFailed();
      ConsoleRateLimitProperties limits = bound.getBean(ConsoleProperties.class).rateLimit();
      assertThat(limits.requests()).isEqualTo(600);
      assertThat(limits.windowSeconds()).isEqualTo(60);
      assertThat(limits.actions()).hasSize(ConsoleAction.values().length);
    });
  }

  @ParameterizedTest
  @CsvSource({
    "ORGANIZATION_CREATE, 5, PT24H",
    "INVITATION_CREATE, 30, PT1H",
    "INVITATION_ACCEPT, 20, PT1H",
    "API_KEY_CREATE, 30, PT1H",
    "ENDPOINT_SECRET_ROTATE, 30, PT1H",
    "ACCOUNT_DELETE, 3, PT24H",
    "ORGANIZATION_DEACTIVATE, 3, PT24H",
    "CHECKOUT_START, 10, PT1H"
  })
  void givenNoActionSettings_whenBound_thenPlanQuotaOfEachAction(
      ConsoleAction action, int limit, Duration window) {
    // When
    context.run(bound -> {
      // Then: the table of step A.8 G
      assertThat(bound).hasNotFailed();
      ActionQuota quota = bound.getBean(ConsoleProperties.class).rateLimit().quota(action);
      assertThat(quota.limit()).isEqualTo(limit);
      assertThat(quota.window()).isEqualTo(window);
    });
  }

  @ParameterizedTest
  @EnumSource(ConsoleAction.class)
  void givenAction_whenInspected_thenKeyMatchesTheDatabaseCheckAndIsBoundUnderIt(
      ConsoleAction action) {
    // Then: the key passes console_action_limits' CHECK (V35) and finds the action again
    assertThat(action.key()).matches("^[a-z][a-z-]{2,31}$");
    assertThat(ConsoleAction.ofKey(action.key())).contains(action);
    assertThat(action.chargedOnAttempt())
        .isEqualTo(
            action == ConsoleAction.INVITATION_ACCEPT
                || action == ConsoleAction.ACCOUNT_DELETE
                || action == ConsoleAction.CHECKOUT_START);
  }

  // ==================== OVERRIDES ====================

  @Test
  void givenLimitOverrideOfOneAction_whenBound_thenItsDefaultWindowAndOtherActionsKept() {
    // When
    context
        .withPropertyValues(
            PREFIX + "requests=3",
            PREFIX + "window-seconds=1",
            PREFIX + "actions.invitation-accept.limit=2",
            PREFIX + "actions.account-delete.window=1h")
        .run(bound -> {
          // Then
          assertThat(bound).hasNotFailed();
          ConsoleRateLimitProperties limits = bound.getBean(ConsoleProperties.class).rateLimit();
          assertThat(limits.requests()).isEqualTo(3);
          assertThat(limits.windowSeconds()).isEqualTo(1);
          assertThat(limits.quota(ConsoleAction.INVITATION_ACCEPT))
              .isEqualTo(new ActionQuota(2, Duration.ofHours(1)));
          assertThat(limits.quota(ConsoleAction.ACCOUNT_DELETE))
              .isEqualTo(new ActionQuota(3, Duration.ofHours(1)));
          assertThat(limits.quota(ConsoleAction.ORGANIZATION_CREATE))
              .isEqualTo(new ActionQuota(5, Duration.ofHours(24)));
        });
  }

  // ==================== START-UP FAILURES ====================

  @Test
  void givenUnknownAction_whenBound_thenStartupFails() {
    // When: a quota for an action that does not exist (a typo, or a billing action before its step)
    context
        .withPropertyValues(PREFIX + "actions.organisation-create.limit=5")
        .run(bound -> {
          // Then: start-up fails naming the property and the known actions
          assertThat(bound).hasFailed();
          assertThat(messageChain(bound.getStartupFailure()))
              .contains(
                  "hookrelay.console.rate-limit.actions.organisation-create is not a console"
                      + " action")
              .contains("organization-create")
              .contains("checkout-start");
        });
  }

  @Test
  void givenUnknownSettingOfAnAction_whenBound_thenStartupFails() {
    // When
    context
        .withPropertyValues(PREFIX + "actions.organization-create.limt=5")
        .run(bound -> {
          // Then: hookrelay.console refuses unknown keys, also inside an action
          assertThat(bound).hasFailed();
          assertThat(messageChain(bound.getStartupFailure()))
              .contains("hookrelay.console.rate-limit.actions.organization-create.limt");
        });
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "requests=0 | hookrelay.console.rate-limit.requests must be from 1 to 100000",
        "requests=100001 | hookrelay.console.rate-limit.requests must be from 1 to 100000",
        "window-seconds=0 | hookrelay.console.rate-limit.window-seconds must be from 1 to 3600",
        "window-seconds=3601 | hookrelay.console.rate-limit.window-seconds must be from 1 to 3600",
        "actions.api-key-create.limit=0 | hookrelay.console.rate-limit.actions.api-key-create.limit"
            + " must be from 1 to 1000000",
        "actions.api-key-create.limit=-3 | hookrelay.console.rate-limit.actions.api-key-create.limit"
            + " must be from 1 to 1000000",
        "actions.checkout-start.window=0s | hookrelay.console.rate-limit.actions.checkout-start"
            + ".window must be whole seconds from 1s to 31d",
        "actions.checkout-start.window=-1h | hookrelay.console.rate-limit.actions.checkout-start"
            + ".window must be whole seconds from 1s to 31d",
        "actions.checkout-start.window=1500ms | hookrelay.console.rate-limit.actions.checkout-start"
            + ".window must be whole seconds from 1s to 31d",
        "actions.checkout-start.window=32d | hookrelay.console.rate-limit.actions.checkout-start"
            + ".window must be whole seconds from 1s to 31d"
      })
  void givenRateLimitValueNotPositiveOrOutOfRange_whenBound_thenStartupFailsNamingTheProperty(
      String property, String message) {
    // When
    context
        .withPropertyValues(PREFIX + property)
        .run(bound -> {
          // Then
          assertThat(bound).hasFailed();
          assertThat(messageChain(bound.getStartupFailure())).contains(message);
        });
  }

  // ==================== HELPERS ====================

  private static String messageChain(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.add(String.valueOf(cause.getMessage()));
    }
    return String.join(" | ", messages);
  }
}
