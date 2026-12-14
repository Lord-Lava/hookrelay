package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.notification.template.EmailParameter;
import com.hookrelay.notification.template.TemplateId;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pure unit tests of {@link EmailComposer} ({@code docs/EMAIL_PLAN.md} Section 8.3). */
class EmailComposerTest {

  private static final Map<String, EmailParameter> PARAMETERS =
      Map.of(
          "organization", EmailParameter.text("Acme"),
          "inviter", EmailParameter.text("Ada"),
          "role", EmailParameter.fixed("viewer"),
          "expiresAt", EmailParameter.time(Instant.parse("2026-12-19T08:30:00Z")),
          "acceptLink",
              EmailParameter.link(
                  new DashboardLinks("https://app.example.com").accept("hri_" + "Z".repeat(43))));

  @Test
  void givenConfiguredSender_whenComposed_thenEnvelopeUsesItAndBoundedTags() {
    // Given
    EmailComposer composer =
        new EmailComposer(EmailTestProperties.enabled("https://127.0.0.1:1", "a"));

    // When
    EmailEnvelope envelope =
        composer.compose(TemplateId.INVITATION, "invitee@example.com", PARAMETERS);

    // Then
    assertThat(envelope.fromAddress()).isEqualTo("notifications@notify.example.com");
    assertThat(envelope.replyTo()).isEqualTo("support@example.com");
    assertThat(envelope.to()).isEqualTo("invitee@example.com");
    assertThat(envelope.tags())
        .containsExactly(new EmailTag("kind", "invitation"), new EmailTag("environment", "test"));
    assertThat(envelope.text())
        .contains("Sent by the test environment.")
        .contains("To reach support, reply to this email.");
  }

  @ParameterizedTest
  @ValueSource(strings = {"production", "PROD"})
  void givenProductionEnvironment_whenComposed_thenNoEnvironmentFooter(String environment) {
    // Given
    EmailComposer composer = new EmailComposer(properties(environment, "n@notify.example.com"));

    // When
    EmailEnvelope envelope = composer.compose(TemplateId.INVITATION, "i@example.com", PARAMETERS);

    // Then
    assertThat(envelope.text()).doesNotContain("environment.");
  }

  @Test
  void givenNoSender_whenComposed_thenDisabledPlaceholderSender() {
    // Given
    EmailComposer composer = new EmailComposer(properties("local", null));

    // When
    EmailEnvelope envelope = composer.compose(TemplateId.INVITATION, "i@example.com", PARAMETERS);

    // Then
    assertThat(envelope.fromAddress()).isEqualTo(EmailComposer.DISABLED_SENDER);
  }

  private static NotificationEmailProperties properties(String environment, String from) {
    return new NotificationEmailProperties(
        false,
        null,
        from,
        null,
        null,
        null,
        environment,
        null,
        null,
        null,
        new Budget(0, 0),
        null,
        null,
        null,
        new ResendProperties(null, null, null, null, null, null, null));
  }
}
