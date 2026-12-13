package com.hookrelay.notification.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.notification.template.EmailTemplates.Footer;
import com.hookrelay.notification.template.EmailTemplates.Rendered;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Pure unit tests of {@link EmailTemplates} ({@code docs/EMAIL_PLAN.md} Section 8.3, D-E16). */
class EmailTemplatesTest {

  private static final String TOKEN = "hri_" + "Q".repeat(43);
  private static final Instant EXPIRES = Instant.parse("2026-12-19T08:30:00Z");
  private static final Footer FOOTER = new Footer("HookRelay", false, null);
  private static final DashboardLinks LINKS = new DashboardLinks("https://app.example.com");

  // ==================== RENDER TESTS ====================

  @Test
  void givenInvitationParameters_whenRendered_thenEveryPartCarriesTheValues() {
    // When
    Rendered rendered =
        EmailTemplates.render(TemplateId.INVITATION, invitation("Acme", "Ada"), FOOTER);

    // Then
    assertThat(rendered.subject()).isEqualTo("HookRelay: You're invited to join Acme");
    assertThat(rendered.text())
        .startsWith("Ada invited you to join Acme on HookRelay with the admin role.")
        .contains("https://app.example.com/invitations/accept#token=" + TOKEN)
        .contains("2026-12-19 08:30 UTC")
        .endsWith(
            "-- \nThis is a service email about your HookRelay account; it cannot be"
                + " unsubscribed from.\n"
                + EmailTemplates.REPLIES_NOT_READ
                + "\n");
    assertThat(rendered.html())
        .contains("<bdi>Acme</bdi>", "<bdi>Ada</bdi>")
        .contains("href=\"https://app.example.com/invitations/accept#token=" + TOKEN + "\"");
    assertThat(rendered.toString()).doesNotContain(TOKEN, "Acme");
  }

  @Test
  void givenReminderParameters_whenRendered_thenSubjectNamesTheExpiry() {
    // When
    Rendered rendered =
        EmailTemplates.render(TemplateId.INVITATION_REMINDER, invitation("Acme", "Ada"), FOOTER);

    // Then
    assertThat(rendered.subject())
        .isEqualTo("HookRelay: Reminder: your invitation to Acme expires on 2026-12-19 08:30 UTC");
    assertThat(rendered.text()).contains("The invitation is still open.");
  }

  @ParameterizedTest
  @EnumSource(TemplateId.class)
  void givenEveryTemplate_whenLookedUp_thenDefined(TemplateId id) {
    // When / Then
    assertThat(EmailTemplates.defined(id)).isTrue();
  }

  // ==================== INJECTION TESTS ====================

  @Test
  void givenHostileOrganizationName_whenRendered_thenEscapedIsolatedAndSingleLine() {
    // Given: markup, a header injection and a right-to-left override
    String name = "<img src=x onerror=alert(1)>\r\nBcc: victim@example.com\u202e";

    // When
    Rendered rendered =
        EmailTemplates.render(TemplateId.INVITATION, invitation(name, "Ada"), FOOTER);

    // Then
    assertThat(rendered.subject()).doesNotContain("\r", "\n", "\u202e");
    assertThat(rendered.text()).doesNotContain("\r", "\u202e");
    assertThat(rendered.html())
        .doesNotContain("<img", "\u202e")
        .contains("<bdi>&lt;img src=x onerror=alert(1)&gt; Bcc: victim@example.com</bdi>");
  }

  @Test
  void givenLongOrganizationName_whenRendered_thenSubjectValueTruncatedAndSubjectBounded() {
    // When
    Rendered rendered =
        EmailTemplates.render(TemplateId.INVITATION, invitation("A".repeat(300), "Ada"), FOOTER);

    // Then
    assertThat(rendered.subject().codePointCount(0, rendered.subject().length()))
        .isLessThanOrEqualTo(EmailTemplates.SUBJECT_LENGTH);
    assertThat(rendered.subject()).endsWith(SingleLine.ELLIPSIS);
  }

  @Test
  void givenRenderedHtml_whenInspected_thenNoRemoteResourceScriptOrTracking() {
    // When
    String html =
        EmailTemplates.render(TemplateId.INVITATION, invitation("Acme", "Ada"), FOOTER).html();

    // Then: the only URL is the accept link
    assertThat(html).doesNotContainIgnoringCase("<img").doesNotContainIgnoringCase("<script");
    assertThat(html).doesNotContainIgnoringCase("<link").doesNotContainIgnoringCase("src=");
    assertThat(html).doesNotContain("@import", "url(");
    assertThat(html.split("href=", -1)).hasSize(2);
    assertThat(html.replace("https://app.example.com/invitations/accept#token=" + TOKEN, ""))
        .doesNotContain("http://", "https://");
  }

  // ==================== STRICT SUBSTITUTION TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"organization", "inviter", "role", "expiresAt", "acceptLink"})
  void givenMissingParameter_whenRendered_thenFails(String missing) {
    // Given
    Map<String, EmailParameter> parameters = new HashMap<>(invitation("Acme", "Ada"));
    parameters.remove(missing);

    // When / Then
    assertThatThrownBy(() -> EmailTemplates.render(TemplateId.INVITATION, parameters, FOOTER))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(missing);
  }

  @Test
  void givenUnusedParameter_whenRendered_thenFails() {
    // Given
    Map<String, EmailParameter> parameters = new HashMap<>(invitation("Acme", "Ada"));
    parameters.put("project", EmailParameter.text("Payments"));

    // When / Then
    assertThatThrownBy(() -> EmailTemplates.render(TemplateId.INVITATION, parameters, FOOTER))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("project");
  }

  @Test
  void givenLinkParameter_whenUsedInASubject_thenRefused() {
    // Given
    EmailParameter link = EmailParameter.link(LINKS.accept(TOKEN));

    // When / Then
    assertThatThrownBy(link::subject).isInstanceOf(IllegalStateException.class);
    assertThat(link.secret()).isTrue();
    assertThat(link.toString()).doesNotContain(TOKEN);
  }

  // ==================== FOOTER TESTS ====================

  @Test
  void givenReplyToAndEnvironment_whenRendered_thenFooterSaysSo() {
    // When
    Rendered rendered =
        EmailTemplates.render(
            TemplateId.INVITATION,
            invitation("Acme", "Ada"),
            new Footer("HookRelay", true, "staging"));

    // Then
    assertThat(rendered.text())
        .contains("To reach support, reply to this email.")
        .contains("Sent by the staging environment.")
        .doesNotContain(EmailTemplates.REPLIES_NOT_READ);
    assertThat(rendered.html()).contains("Sent by the staging environment.");
  }

  // ==================== PARAMETER TESTS ====================

  @ParameterizedTest
  @ValueSource(strings = {"abc", "abcdefghijklmnopq", "ab_cd", "ab cd"})
  void givenMalformedKeyPrefix_whenParameterBuilt_thenRefused(String prefix) {
    // When / Then
    assertThatThrownBy(() -> EmailParameter.keyPrefix(prefix))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"hooks.example.com/path", "user@hooks.example.com", "hooks.example.com?x", ""})
  void givenUrlRatherThanHost_whenParameterBuilt_thenRefused(String host) {
    // When / Then
    assertThatThrownBy(() -> EmailParameter.host(host))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenMixedCaseHost_whenParameterBuilt_thenLowerCase() {
    // When / Then
    assertThat(EmailParameter.host("Hooks.Example.COM").text()).isEqualTo("hooks.example.com");
  }

  private static Map<String, EmailParameter> invitation(String organization, String inviter) {
    return Map.of(
        "organization", EmailParameter.text(organization),
        "inviter", EmailParameter.text(inviter),
        "role", EmailParameter.fixed("admin"),
        "expiresAt", EmailParameter.time(EXPIRES),
        "acceptLink", EmailParameter.link(LINKS.accept(TOKEN)));
  }
}
