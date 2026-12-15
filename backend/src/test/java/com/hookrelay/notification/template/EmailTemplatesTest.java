package com.hookrelay.notification.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.common.Brand;
import com.hookrelay.notification.template.EmailTemplates.Footer;
import com.hookrelay.notification.template.EmailTemplates.Rendered;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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

  @ParameterizedTest
  @EnumSource(TemplateId.class)
  void givenEveryKind_whenRenderedWithSampleValues_thenTextAndHtmlHaveNoUnresolvedPlaceholders(
      TemplateId id) {
    // When
    Rendered rendered = EmailTemplates.render(id, sample(id), FOOTER);

    // Then
    assertThat(rendered.subject()).startsWith("HookRelay: ").doesNotContain("${", "\n");
    assertThat(rendered.text()).doesNotContain("${").contains(EmailTemplates.REPLIES_NOT_READ);
    assertThat(rendered.html()).doesNotContain("${", "<script", "<img").contains("lang=\"en\"");
    assertThat(rendered.subject().codePointCount(0, rendered.subject().length()))
        .isLessThanOrEqualTo(EmailTemplates.SUBJECT_LENGTH);
  }

  @Test
  void givenRemovedUserVariant_whenRendered_thenNoRemoverAddress() {
    // When
    Rendered self =
        EmailTemplates.render(
            TemplateId.MEMBER_REMOVED_SELF, sample(TemplateId.MEMBER_REMOVED_SELF), FOOTER);
    Rendered group =
        EmailTemplates.render(TemplateId.MEMBER_REMOVED, sample(TemplateId.MEMBER_REMOVED), FOOTER);

    // Then: the security group sees who removed the member, the removed user does not (review L9)
    assertThat(group.text()).contains("remover@example.com");
    assertThat(self.text() + self.html() + self.subject()).doesNotContain("remover@example.com");
    assertThat(self.subject()).isEqualTo("HookRelay: You were removed from Acme");
  }

  @Test
  void givenKeyMail_whenRendered_thenPrefixOnly() {
    // When
    Rendered created =
        EmailTemplates.render(
            TemplateId.API_KEY_CREATED, sample(TemplateId.API_KEY_CREATED), FOOTER);

    // Then
    assertThat(created.text()).contains("(prefix Q7mZx2Lk9pTb)").doesNotContain("hr_live_");
    assertThat(created.subject()).isEqualTo("HookRelay: New API key in Acme / Payments");
  }

  @Test
  void givenRotationMail_whenRendered_thenHostOnly() {
    // When
    Rendered rotated =
        EmailTemplates.render(
            TemplateId.ENDPOINT_SIGNING_SECRET_ROTATED,
            sample(TemplateId.ENDPOINT_SIGNING_SECRET_ROTATED),
            FOOTER);

    // Then
    assertThat(rotated.text()).contains("(hooks.example.com)").doesNotContain("/hook", "whsec_");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<script>alert(1)</script>",
        "\"><img src=x>",
        "Acme\r\nBcc: victim@example.com",
        "Acme\u202eevil",
        "Acme\u2066evil",
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      })
  void givenHostileName_whenSecurityMailRendered_thenEscapedIsolatedAndSubjectSanitized(
      String name) {
    // Given
    Map<String, EmailParameter> parameters = new HashMap<>(sample(TemplateId.MEMBER_JOINED));
    parameters.put("organization", EmailParameter.text(name));

    // When
    Rendered rendered = EmailTemplates.render(TemplateId.MEMBER_JOINED, parameters, FOOTER);

    // Then
    assertThat(rendered.subject()).doesNotContain("\r", "\n", "\u202e", "\u2066");
    assertThat(rendered.html()).doesNotContain("<script", "<img", "\u202e", "\u2066");
    assertThat(rendered.subject().codePointCount(0, rendered.subject().length()))
        .isLessThanOrEqualTo(EmailTemplates.SUBJECT_LENGTH);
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

  // ==================== REBRAND TESTS ====================

  /** The rebrand rehearsal's sentinel name ({@code scripts/build-brand.py}). */
  private static final String SENTINEL = "Sentinelbrand";

  /**
   * The current product name in any letter case, its words joined by nothing or by separators, as
   * the brand check spells it ({@code scripts/brand_registry.py}).
   */
  private static final Pattern CURRENT_BRAND =
      Pattern.compile(
          Arrays.stream(Brand.PRODUCT_NAME.split("[\\s-]+|(?<=[a-z0-9])(?=[A-Z])"))
              .map(Pattern::quote)
              .collect(Collectors.joining("[\\W_]*")),
          Pattern.CASE_INSENSITIVE);

  @ParameterizedTest
  @EnumSource(TemplateId.class)
  void givenSentinelProductName_whenRendered_thenNoCurrentBrandInAnyPart(TemplateId id) {
    // Given: the email product-name of a rebranded deployment
    Footer sentinel = new Footer(SENTINEL, false, null);

    // When
    Rendered rendered = EmailTemplates.render(id, sample(id), sentinel);

    // Then
    assertThat(rendered.subject()).startsWith(SENTINEL + ": ");
    assertThat(rendered.text()).contains(SENTINEL);
    for (String part : List.of(rendered.subject(), rendered.text(), rendered.html())) {
      assertThat(part).doesNotContainPattern(CURRENT_BRAND);
    }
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

  /** Sample values of every parameter of {@code id}. */
  private static Map<String, EmailParameter> sample(TemplateId id) {
    EmailParameter time = EmailParameter.time(EXPIRES);
    EmailParameter organization = EmailParameter.text("Acme");
    EmailParameter members =
        EmailParameter.link(
            LINKS.organization(UUID.fromString("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"), "members"));
    return switch (id) {
      case INVITATION, INVITATION_REMINDER -> invitation("Acme", "Ada");
      case MEMBER_JOINED ->
          Map.of(
              "organization", organization,
              "member", EmailParameter.text("new@example.com"),
              "role", EmailParameter.fixed("developer"),
              "time", time,
              "link", members);
      case MEMBER_ROLE_CHANGED ->
          Map.of(
              "organization", organization,
              "member", EmailParameter.text("member@example.com"),
              "fromRole", EmailParameter.fixed("developer"),
              "role", EmailParameter.fixed("admin"),
              "actor", EmailParameter.text("owner@example.com"),
              "time", time,
              "link", members);
      case MEMBER_REMOVED ->
          Map.of(
              "organization",
              organization,
              "member",
              EmailParameter.text("member@example.com"),
              "role",
              EmailParameter.fixed("viewer"),
              "actor",
              EmailParameter.text("remover@example.com"),
              "time",
              time,
              "link",
              members);
      case MEMBER_REMOVED_SELF ->
          Map.of(
              "organization",
              organization,
              "role",
              EmailParameter.fixed("viewer"),
              "time",
              time,
              "link",
              EmailParameter.link(LINKS.route("/organizations")));
      case MEMBER_LEFT ->
          Map.of(
              "organization", organization,
              "member", EmailParameter.text("member@example.com"),
              "role", EmailParameter.fixed("viewer"),
              "time", time,
              "link", members);
      case ORGANIZATION_DEACTIVATED ->
          Map.of(
              "organization", organization,
              "actor", EmailParameter.text("owner@example.com"),
              "time", time,
              "apiKeys", EmailParameter.count(2),
              "invitations", EmailParameter.count(1),
              "link", EmailParameter.link(LINKS.route("/organizations")));
      case API_KEY_CREATED, API_KEY_REVOKED ->
          Map.of(
              "organization", organization,
              "project", EmailParameter.text("Payments"),
              "keyName", EmailParameter.text("CI key"),
              "keyPrefix", EmailParameter.keyPrefix("Q7mZx2Lk9pTb"),
              "actor", EmailParameter.text("developer@example.com"),
              "time", time,
              "link", members);
      case ENDPOINT_SIGNING_SECRET_ROTATED ->
          Map.of(
              "organization", organization,
              "project", EmailParameter.text("Payments"),
              "endpointId", EmailParameter.fixed("9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d"),
              "host", EmailParameter.host("hooks.example.com"),
              "actor", EmailParameter.fixed("API key hr_live_Q7mZx2Lk9pTb"),
              "time", time,
              "link", members);
      case ACCOUNT_DELETION_REQUESTED -> Map.of("time", time);
    };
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
