package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.hookrelay.config.NotificationConfiguration;
import com.hookrelay.notification.application.NotificationEmailProperties.Provider;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.SigningProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Binding of {@code hookrelay.notification.email.*} ({@code docs/EMAIL_PLAN.md} Section 11,
 * decision D-E34, requirement R1): every limit has a range, values at and next to each bound are
 * accepted, values beyond it fail startup naming the property, and the startup rules of Section 7.2
 * hold. Uses Spring Boot's binder and a context of the configuration class only; no database.
 */
class NotificationEmailPropertiesTest {

  private static final String PREFIX = "hookrelay.notification.email.";

  /** A synthetic master key: 32 bytes of 0x01, base64. It protects nothing. */
  private static final String SYNTHETIC_MASTER_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";

  /** Settings that shorten the batch time to batch-size x 1 s, for the cross-rule boundaries. */
  private static final String FAST_BATCH =
      "resend.response-timeout=1s,resend.total-timeout=1s,worker.min-send-interval=0s";

  /** The notification wiring without the organization module's send-time policy. */
  private final ApplicationContextRunner withoutPolicy =
      new ApplicationContextRunner()
          .withUserConfiguration(NotificationConfiguration.class)
          .withBean(
              SigningProperties.class,
              () -> new SigningProperties(SYNTHETIC_MASTER_KEY, "v1", Map.of()))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withBean(EmailMessageRepository.class, () -> mock(EmailMessageRepository.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withPropertyValues(PREFIX + "worker.scheduling-enabled=false");

  /** The same with a send-time policy, as EmailPolicyConfiguration provides it. */
  private final ApplicationContextRunner emailContext =
      withoutPolicy.withBean(EmailSendPolicy.class, EmailSendPolicy::securityKindsOnly);

  // ==================== DEFAULT TESTS ====================

  @Test
  void givenNoSettings_whenBound_thenDisabledWithTheApprovedDefaults() {
    // When
    NotificationEmailProperties properties = bind(Map.of());

    // Then
    assertThat(properties.enabled()).isFalse();
    assertThat(properties.provider()).isEqualTo(Provider.RESEND);
    assertThat(properties.fromName()).isEqualTo("HookRelay");
    assertThat(properties.productName()).isEqualTo("HookRelay");
    assertThat(properties.environmentTag()).isEqualTo("local");
    assertThat(properties.worker().pollInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(properties.worker().batchSize()).isEqualTo(3);
    assertThat(properties.worker().maxBatchesPerTick()).isEqualTo(4);
    assertThat(properties.worker().tickBudget()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.worker().lease()).isEqualTo(Duration.ofSeconds(120));
    assertThat(properties.worker().minSendInterval()).isEqualTo(Duration.ofSeconds(1));
    assertThat(properties.worker().instanceId()).matches("[A-Za-z0-9._:-]{1,80}");
    assertThat(properties.retry().maxAge()).isEqualTo(Duration.ofHours(23));
    assertThat(properties.retry().maxAttempts()).isEqualTo(40);
    assertThat(properties.retry().base()).isEqualTo(Duration.ofSeconds(30));
    assertThat(properties.retry().cap()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.retry().maxRetryAfter()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.holds().authPause()).isEqualTo(Duration.ofMinutes(5));
    assertThat(properties.holds().authPauseMax()).isEqualTo(Duration.ofMinutes(30));
    assertThat(properties.holds().quotaRecheck()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.budget().dailyLimit()).isEqualTo(20);
    assertThat(properties.budget().monthlyLimit()).isEqualTo(500);
    assertThat(properties.invitations().reminderAfter()).isEqualTo(Duration.ofHours(72));
    assertThat(properties.invitations().reminderMinRemaining()).isEqualTo(Duration.ofHours(24));
    assertThat(properties.invitations().remindersEnabled()).isTrue();
    assertThat(properties.limits().recipientsPerEvent()).isEqualTo(25);
    assertThat(properties.limits().invitationEmailsPerOrganizationAddress()).isEqualTo(3);
    assertThat(properties.limits().invitationEmailsPerAddress()).isEqualTo(10);
    assertThat(properties.limits().recipientWindow()).isEqualTo(Duration.ofHours(24));
    assertThat(properties.limits().securityEmailsPerOrganization()).isEqualTo(100);
    assertThat(properties.limits().securityWindow()).isEqualTo(Duration.ofHours(1));
    assertThat(properties.capture().directory()).isNull();
    assertThat(properties.capture().maxFiles()).isEqualTo(200);
    assertThat(properties.resend().configured()).isFalse();
  }

  @Test
  void givenDefaults_whenStepsFittedIntoMaxAge_thenBelowMaxAttempts() {
    // Given
    NotificationEmailProperties.Retry retry = bind(Map.of()).retry();

    // When
    int attempts = retry.attemptsWithinMaxAge();

    // Then: 30 s, 1, 2, 4, 8, 16 and 32 min, then hourly until 23 h (docs/EMAIL_PLAN.md 7.3)
    assertThat(attempts).isEqualTo(29);
    assertThat(retry.maxAttempts()).isGreaterThan(attempts);
    assertThat(retry.step(1)).isEqualTo(Duration.ofSeconds(30));
    assertThat(retry.step(7)).isEqualTo(Duration.ofMinutes(32));
    assertThat(retry.step(8)).isEqualTo(Duration.ofHours(1));
    assertThat(retry.step(1000)).isEqualTo(Duration.ofHours(1));
  }

  @Test
  void givenZeroReminderDelay_whenBound_thenRemindersDisabled() {
    // When
    NotificationEmailProperties properties = bind(settings("invitations.reminder-after=0s"));

    // Then
    assertThat(properties.invitations().remindersEnabled()).isFalse();
  }

  // ==================== BOUNDARY TESTS (R1) ====================

  /**
   * Each row sets one limit to its lower or upper bound or next to it, inside the range, with
   * companion settings where a startup rule of Section 7.2 ties limits together.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "worker.poll-interval=1s",
        "worker.poll-interval=1001ms",
        "worker.poll-interval=59s",
        "worker.poll-interval=1m",
        "worker.batch-size=1",
        "worker.batch-size=2",
        "worker.batch-size=19,worker.tick-budget=1s," + FAST_BATCH,
        "worker.batch-size=20,worker.tick-budget=1s," + FAST_BATCH,
        "worker.max-batches-per-tick=1",
        "worker.max-batches-per-tick=2",
        "worker.max-batches-per-tick=19",
        "worker.max-batches-per-tick=20",
        "worker.tick-budget=1s",
        "worker.tick-budget=1001ms",
        "worker.tick-budget=99s,worker.batch-size=1," + FAST_BATCH,
        "worker.tick-budget=100s,worker.batch-size=1," + FAST_BATCH,
        "worker.lease=30s,worker.batch-size=1," + FAST_BATCH,
        "worker.lease=31s,worker.batch-size=1," + FAST_BATCH,
        "worker.lease=599s",
        "worker.lease=10m",
        "worker.min-send-interval=0s",
        "worker.min-send-interval=1ms",
        "worker.min-send-interval=9999ms,worker.tick-budget=35s",
        "worker.min-send-interval=10s,worker.tick-budget=35s",
        "worker.instance-id=abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghij",
        "retry.max-age=1h",
        "retry.max-age=3601s",
        "retry.max-age=82799s",
        "retry.max-age=23h",
        "retry.max-attempts=4,retry.base=10m,retry.cap=6h,retry.max-age=1h",
        "retry.max-attempts=99",
        "retry.max-attempts=100",
        "retry.base=1s",
        "retry.base=1001ms",
        "retry.base=599s",
        "retry.base=10m",
        "retry.cap=10m,retry.base=10m,retry.max-age=1h",
        "retry.cap=601s,retry.base=10m,retry.max-age=1h",
        "retry.cap=21599s",
        "retry.cap=6h",
        "retry.max-retry-after=0s",
        "retry.max-retry-after=1s",
        "retry.max-retry-after=21599s",
        "retry.max-retry-after=6h",
        "holds.auth-pause=1m",
        "holds.auth-pause=61s",
        "holds.auth-pause=3599s,holds.auth-pause-max=1h",
        "holds.auth-pause=1h,holds.auth-pause-max=1h",
        "holds.auth-pause-max=5m",
        "holds.auth-pause-max=301s",
        "holds.auth-pause-max=21599s",
        "holds.auth-pause-max=6h",
        "holds.quota-recheck=1m",
        "holds.quota-recheck=61s",
        "holds.quota-recheck=21599s",
        "holds.quota-recheck=6h",
        "budget.daily-limit=0",
        "budget.daily-limit=1",
        "budget.daily-limit=59",
        "budget.daily-limit=61",
        "budget.daily-limit=999999,budget.monthly-limit=0",
        "budget.daily-limit=1000000,budget.monthly-limit=0",
        "budget.daily-limit=1000000,budget.monthly-limit=1000000",
        "budget.monthly-limit=0",
        "budget.monthly-limit=20",
        "budget.monthly-limit=60",
        "budget.monthly-limit=61",
        "budget.monthly-limit=99999999",
        "budget.monthly-limit=100000000",
        "invitations.reminder-after=0s",
        "invitations.reminder-after=1h",
        "invitations.reminder-after=3601s",
        "invitations.reminder-after=2505599s",
        "invitations.reminder-after=29d",
        "invitations.reminder-min-remaining=1h",
        "invitations.reminder-min-remaining=3601s",
        "invitations.reminder-min-remaining=604799s",
        "invitations.reminder-min-remaining=7d",
        "limits.recipients-per-event=1",
        "limits.recipients-per-event=2",
        "limits.recipients-per-event=24",
        "limits.recipients-per-event=26",
        "limits.recipients-per-event=99",
        "limits.recipients-per-event=100",
        "limits.invitation-emails-per-organization-address=1",
        "limits.invitation-emails-per-organization-address=2",
        "limits.invitation-emails-per-organization-address=4",
        "limits.invitation-emails-per-organization-address=99,limits.invitation-emails-per-address=99",
        "limits.invitation-emails-per-organization-address=100,limits.invitation-emails-per-address=100",
        "limits.invitation-emails-per-address=3",
        "limits.invitation-emails-per-address=4",
        "limits.invitation-emails-per-address=9",
        "limits.invitation-emails-per-address=11",
        "limits.invitation-emails-per-address=999",
        "limits.invitation-emails-per-address=1000",
        "limits.recipient-window=1h",
        "limits.recipient-window=3601s",
        "limits.recipient-window=604799s",
        "limits.recipient-window=7d",
        "limits.security-emails-per-organization=1",
        "limits.security-emails-per-organization=2",
        "limits.security-emails-per-organization=99",
        "limits.security-emails-per-organization=101",
        "limits.security-emails-per-organization=9999",
        "limits.security-emails-per-organization=10000",
        "limits.security-window=1m",
        "limits.security-window=61s",
        "limits.security-window=86399s",
        "limits.security-window=24h",
        "limits.rotation-emails-per-organization=1",
        "limits.rotation-emails-per-organization=2",
        "limits.rotation-emails-per-organization=19",
        "limits.rotation-emails-per-organization=21",
        "limits.rotation-emails-per-organization=9999",
        "limits.rotation-emails-per-organization=10000",
        "capture.max-files=1",
        "capture.max-files=2",
        "capture.max-files=9999",
        "capture.max-files=10000",
        "from-name=abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcd",
        "product-name=abcdefghijabcdefghijabcdefghijabcdefghij",
        "environment-tag=abcdefghijabcdefghijabcdefghij_-",
        "environment-tag=Beta"
      })
  void givenLimitAtBound_whenBound_thenAccepted(String row) {
    // When
    NotificationEmailProperties properties = bind(settings(row));

    // Then
    assertThat(properties).isNotNull();
  }

  /**
   * Each row sets one limit just beyond a bound of its range (or breaks a startup rule); the
   * failure names the property, never its value.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "worker.poll-interval=999ms|worker.poll-interval",
        "worker.poll-interval=61s|worker.poll-interval",
        "worker.batch-size=0|worker.batch-size",
        "worker.batch-size=21|worker.batch-size",
        "worker.max-batches-per-tick=0|worker.max-batches-per-tick",
        "worker.max-batches-per-tick=21|worker.max-batches-per-tick",
        "worker.tick-budget=999ms|worker.tick-budget",
        "worker.tick-budget=101s|worker.tick-budget",
        "worker.lease=29s|worker.lease",
        "worker.lease=601s|worker.lease",
        "worker.min-send-interval=-1ms|worker.min-send-interval",
        "worker.min-send-interval=10001ms|worker.min-send-interval",
        "worker.instance-id=has space|worker.instance-id",
        "worker.instance-id=abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijk|worker.instance-id",
        "retry.max-age=59m|retry.max-age",
        "retry.max-attempts=0|retry.max-attempts",
        "retry.max-attempts=101|retry.max-attempts",
        "retry.max-attempts=3,retry.base=10m,retry.cap=6h,retry.max-age=1h|retry.max-attempts",
        "retry.base=999ms|retry.base",
        "retry.base=601s|retry.base",
        "retry.cap=29s|retry.cap",
        "retry.cap=21601s|retry.cap",
        "retry.max-retry-after=-1s|retry.max-retry-after",
        "retry.max-retry-after=21601s|retry.max-retry-after",
        "holds.auth-pause=59s|holds.auth-pause",
        "holds.auth-pause=3601s,holds.auth-pause-max=6h|holds.auth-pause",
        "holds.auth-pause-max=299s|holds.auth-pause-max",
        "holds.auth-pause-max=21601s|holds.auth-pause-max",
        "holds.quota-recheck=59s|holds.quota-recheck",
        "holds.quota-recheck=21601s|holds.quota-recheck",
        "budget.daily-limit=-1|budget.daily-limit",
        "budget.daily-limit=1000001,budget.monthly-limit=0|budget.daily-limit",
        "budget.monthly-limit=-1|budget.monthly-limit",
        "budget.monthly-limit=100000001|budget.monthly-limit",
        "budget.monthly-limit=19|budget.daily-limit must not exceed budget.monthly-limit",
        "invitations.reminder-after=59m|invitations.reminder-after",
        "invitations.reminder-after=2505601s|invitations.reminder-after",
        "invitations.reminder-min-remaining=59m|invitations.reminder-min-remaining",
        "invitations.reminder-min-remaining=604801s|invitations.reminder-min-remaining",
        "limits.recipients-per-event=0|limits.recipients-per-event",
        "limits.recipients-per-event=101|limits.recipients-per-event",
        "limits.invitation-emails-per-organization-address=0|limits.invitation-emails-per-organization-address",
        "limits.invitation-emails-per-organization-address=101,limits.invitation-emails-per-address=1000|limits.invitation-emails-per-organization-address",
        "limits.invitation-emails-per-address=2|limits.invitation-emails-per-address",
        "limits.invitation-emails-per-address=1001|limits.invitation-emails-per-address",
        "limits.recipient-window=59m|limits.recipient-window",
        "limits.recipient-window=604801s|limits.recipient-window",
        "limits.security-emails-per-organization=0|limits.security-emails-per-organization",
        "limits.security-emails-per-organization=10001|limits.security-emails-per-organization",
        "limits.security-window=59s|limits.security-window",
        "limits.security-window=86401s|limits.security-window",
        "limits.rotation-emails-per-organization=0|limits.rotation-emails-per-organization",
        "limits.rotation-emails-per-organization=10001|limits.rotation-emails-per-organization",
        "capture.max-files=0|capture.max-files",
        "capture.max-files=10001|capture.max-files",
        "capture.directory=relative/capture|capture.directory",
        "from-name=abcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcdefghijabcde|from-name",
        "from-name=Hook<Relay>|from-name",
        "product-name=abcdefghijabcdefghijabcdefghijabcdefghijk|product-name",
        "environment-tag=abcdefghijabcdefghijabcdefghij_-x|environment-tag",
        "environment-tag=has space|environment-tag",
        "from-address=not-an-address|from-address",
        "reply-to=support@example.com<x>|reply-to"
      })
  void givenLimitBeyondBound_whenBound_thenStartupFails(String row) {
    // Given
    String[] parts = row.split("\\|", 2);

    // When & Then
    assertThatThrownBy(() -> bind(settings(parts[0])))
        .satisfies(failure -> assertThat(messageChain(failure)).contains(PREFIX + parts[1]));
  }

  // ==================== STARTUP RULE TESTS (Section 7.2) ====================

  @Test
  void givenLeaseShorterThanBatchBudget_whenBound_thenStartupFails() {
    // Given: 3 x (15 s + 1 s) + 10 s = 58 s
    Map<String, String> settings = settings("worker.lease=57s");

    // When & Then
    assertThatThrownBy(() -> bind(settings))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(
                    PREFIX
                        + "worker.lease must be at least worker.batch-size x (resend.total-timeout"
                        + " + worker.min-send-interval) + 10s"));
    assertThat(bind(settings("worker.lease=58s")).worker().lease())
        .isEqualTo(Duration.ofSeconds(58));
  }

  @Test
  void givenTickBudgetPlusBatchAbove110Seconds_whenBound_thenStartupFails() {
    // Given: 63 s + 3 x 16 s = 111 s
    Map<String, String> settings = settings("worker.tick-budget=63s");

    // When & Then
    assertThatThrownBy(() -> bind(settings))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(PREFIX + "worker.tick-budget + worker.batch-size x")
                .contains("must be at most 110s"));
    assertThat(bind(settings("worker.tick-budget=62s")).worker().tickBudget())
        .isEqualTo(Duration.ofSeconds(62));
  }

  @Test
  void givenMaxAttemptsBelowMaxAgeReach_whenBound_thenStartupFails() {
    // Given: 29 requests fit into 23 h with the default backoff
    Map<String, String> settings = settings("retry.max-attempts=29");

    // When & Then
    assertThatThrownBy(() -> bind(settings))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(
                    PREFIX
                        + "retry.max-attempts must exceed the counted failures the nominal"
                        + " backoff fits into retry.max-age (29)"));
    assertThat(bind(settings("retry.max-attempts=30")).retry().maxAttempts()).isEqualTo(30);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT23H1S", "24h", "P2D"})
  void givenMaxAgeAbove23Hours_whenBound_thenStartupFails(String maxAge) {
    // When & Then: beyond 23 h a retry could leave Resend's 24-hour idempotency window (D-E08)
    assertThatThrownBy(() -> bind(settings("retry.max-age=" + maxAge)))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(PREFIX + "retry.max-age must be from PT1H to PT23H"));
  }

  @Test
  void givenCaptureWithoutDirectory_whenBound_thenStartupFails() {
    // Given
    Map<String, String> settings =
        settings("enabled=true,provider=capture,from-address=notifications@notify.example.com");

    // When & Then
    assertThatThrownBy(() -> bind(settings))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(
                    PREFIX + "capture.directory must be set when the capture provider is enabled"));
  }

  @Test
  void givenEnabledWithoutFromAddress_whenBound_thenStartupFails() {
    // When & Then
    assertThatThrownBy(() -> bind(settings("enabled=true,provider=capture,capture.directory=/tmp")))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(PREFIX + "from-address must be set when email is enabled"));
  }

  @Test
  void givenResendEnabledWithoutApiKey_whenBound_thenStartupFails() {
    // When & Then
    assertThatThrownBy(
            () -> bind(settings("enabled=true,from-address=notifications@notify.example.com")))
        .satisfies(failure ->
            assertThat(messageChain(failure))
                .contains(
                    PREFIX
                        + "resend.api-key must be set when email is enabled with the resend"
                        + " provider"));
  }

  // ==================== CONTEXT TESTS ====================

  @Test
  void givenUnknownKey_whenBound_thenStartupFails() {
    // When
    emailContext
        .withPropertyValues(PREFIX + "retry.max-ages=23h")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure())).contains(PREFIX + "retry");
        });
  }

  @Test
  void givenEmailDisabled_whenContextStarts_thenPropertiesAndCipherButNoSender() {
    // When
    emailContext.run(context -> {
      // Then
      assertThat(context)
          .hasNotFailed()
          .hasSingleBean(NotificationEmailProperties.class)
          .hasSingleBean(EmailContentCipher.class)
          .hasSingleBean(EmailNotificationService.class)
          .doesNotHaveBean(EmailSender.class)
          .doesNotHaveBean(EmailDispatchJob.class);
    });
  }

  @Test
  void givenResendEnabled_whenContextStarts_thenResendSenderWithoutKeyInProperties() {
    // When
    emailContext
        .withPropertyValues(
            PREFIX + "enabled=true",
            PREFIX + "from-address=notifications@notify.example.com",
            PREFIX + "resend.api-key=re_synthetic_context_test_key_not_a_secret")
        .run(context -> {
          // Then
          assertThat(context)
              .hasNotFailed()
              .hasSingleBean(EmailSender.class)
              .hasSingleBean(EmailDispatchJob.class)
              .hasSingleBean(EmailNotificationService.class);
          assertThat(context.getBean(EmailSender.class).provider()).isEqualTo("resend");
          assertThat(context.getBean(NotificationEmailProperties.class).toString())
              .doesNotContain("re_synthetic_context_test_key_not_a_secret");
        });
  }

  @Test
  void givenEmailEnabledWithoutOrganizationPolicy_whenContextStarts_thenFails() {
    // When: email on, but no EmailSendPolicy bean (decision D-E64 as changed by the maintainer)
    withoutPolicy
        .withPropertyValues(
            PREFIX + "enabled=true",
            PREFIX + "from-address=notifications@notify.example.com",
            PREFIX + "resend.api-key=re_synthetic_context_test_key_not_a_secret")
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains(
                  "hookrelay.notification.email.enabled=true requires the organization module's"
                      + " EmailSendPolicy");
        });
  }

  @Test
  void givenEmailDisabledWithoutOrganizationPolicy_whenContextStarts_thenStarts() {
    // When
    withoutPolicy.run(context -> {
      // Then: no loop runs, so no policy is needed
      assertThat(context).hasNotFailed().doesNotHaveBean(EmailDispatchJob.class);
    });
  }

  @Test
  void givenCaptureEnabled_whenContextStarts_thenCaptureSender() {
    // When
    emailContext
        .withPropertyValues(
            PREFIX + "enabled=true",
            PREFIX + "provider=capture",
            PREFIX + "from-address=notifications@notify.example.com",
            PREFIX + "capture.directory=" + System.getProperty("java.io.tmpdir"))
        .run(context -> {
          // Then
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(EmailSender.class).provider()).isEqualTo("capture");
        });
  }

  @Test
  void givenCaptureEnabledUnderProd_whenContextStarts_thenRefused() {
    // When
    emailContext
        .withPropertyValues(
            "spring.profiles.active=prod",
            PREFIX + "enabled=true",
            PREFIX + "provider=capture",
            PREFIX + "from-address=notifications@notify.example.com",
            PREFIX + "capture.directory=" + System.getProperty("java.io.tmpdir"))
        .run(context -> {
          // Then
          assertThat(context).hasFailed();
          assertThat(messageChain(context.getStartupFailure()))
              .contains("The capture email sender must not run under the prod profile");
        });
  }

  @Test
  void givenPackagedApplicationYml_whenBound_thenEveryEmailKeyDeclaredAndDisabled() {
    // Given
    List<PropertySource<?>> packaged = load(new ClassPathResource("application.yml"));
    for (String key :
        List.of(
            "enabled",
            "provider",
            "from-address",
            "from-name",
            "reply-to",
            "product-name",
            "environment-tag",
            "worker.instance-id",
            "worker.poll-interval",
            "worker.batch-size",
            "worker.max-batches-per-tick",
            "worker.tick-budget",
            "worker.lease",
            "worker.min-send-interval",
            "worker.scheduling-enabled",
            "retry.max-age",
            "retry.max-attempts",
            "retry.base",
            "retry.cap",
            "retry.max-retry-after",
            "holds.auth-pause",
            "holds.auth-pause-max",
            "holds.quota-recheck",
            "budget.daily-limit",
            "budget.monthly-limit",
            "invitations.reminder-after",
            "invitations.reminder-min-remaining",
            "limits.recipients-per-event",
            "limits.invitation-emails-per-organization-address",
            "limits.invitation-emails-per-address",
            "limits.recipient-window",
            "limits.security-emails-per-organization",
            "limits.security-window",
            "limits.rotation-emails-per-organization",
            "capture.directory",
            "capture.max-files",
            "resend.base-url",
            "resend.connect-timeout",
            "resend.response-timeout",
            "resend.total-timeout",
            "resend.max-response-bytes",
            "resend.max-connections")) {
      assertThat(packaged)
          .as("application.yml declares %s%s", PREFIX, key)
          .anySatisfy(source -> assertThat(source.containsProperty(PREFIX + key)).isTrue());
    }
    assertThat(packaged)
        .as("application.yml never holds the API key")
        .noneSatisfy(
            source -> assertThat(source.containsProperty(PREFIX + "resend.api-key")).isTrue());

    // When: only the packaged file is visible, so an inherited HOOKRELAY_EMAIL_* variable cannot
    // hide the file's own fallbacks
    emailContext
        .withInitializer(context -> {
          MutablePropertySources sources = context.getEnvironment().getPropertySources();
          sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
          sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
          packaged.forEach(sources::addFirst);
        })
        .run(context -> {
          // Then: disabled, and every value the record default
          assertThat(context).hasNotFailed().doesNotHaveBean(EmailSender.class);
          NotificationEmailProperties bound = context.getBean(NotificationEmailProperties.class);
          NotificationEmailProperties defaults = bind(Map.of());
          assertThat(bound)
              .usingRecursiveComparison()
              .ignoringFields("worker.instanceId", "worker.schedulingEnabled")
              .isEqualTo(defaults);
        });
  }

  // ==================== HELPERS ====================

  /** Binds the settings as Spring Boot's constructor binding does, below the email prefix. */
  private static NotificationEmailProperties bind(Map<String, String> settings) {
    Map<String, String> prefixed = new HashMap<>();
    settings.forEach((key, value) -> prefixed.put(PREFIX + key, value));
    return new Binder(new MapConfigurationPropertySource(prefixed))
        .bindOrCreate(
            "hookrelay.notification.email", Bindable.of(NotificationEmailProperties.class));
  }

  /** {@code key=value} pairs separated by commas. */
  private static Map<String, String> settings(String row) {
    Map<String, String> settings = new HashMap<>();
    Arrays.stream(row.split(","))
        .map(pair -> pair.split("=", 2))
        .forEach(pair -> settings.put(pair[0].trim(), pair[1]));
    return settings;
  }

  private static List<PropertySource<?>> load(ClassPathResource resource) {
    try {
      return new YamlPropertySourceLoader().load("packaged-application-yml", resource);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  private static String messageChain(Throwable failure) {
    List<String> messages = new ArrayList<>();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      messages.add(String.valueOf(cause.getMessage()));
    }
    return String.join(" | ", messages);
  }
}
