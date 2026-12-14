package com.hookrelay.notification.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Pure unit tests of {@link DashboardLinks} ({@code docs/EMAIL_PLAN.md} Section 8.3, D-E16). */
class DashboardLinksTest {

  private static final String TOKEN = "hri_" + "A".repeat(43);
  private static final UUID ORGANIZATION = UUID.fromString("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d");

  private final DashboardLinks links = new DashboardLinks("https://app.example.com/");

  @Test
  void givenToken_whenAcceptLinkBuilt_thenTokenInTheFragmentOfTheDashboardOrigin() {
    // When
    DashboardLinks.Link link = links.accept(TOKEN);

    // Then
    assertThat(link.url()).isEqualTo("https://app.example.com/invitations/accept#token=" + TOKEN);
    assertThat(link.secret()).isTrue();
    assertThat(link.toString()).doesNotContain(TOKEN);
  }

  @Test
  void givenRouteShape_whenLinked_thenAbsoluteOnTheOrigin() {
    // When
    DashboardLinks.Link link = links.organization(ORGANIZATION, "members");

    // Then
    assertThat(link.url())
        .isEqualTo("https://app.example.com/organizations/" + ORGANIZATION + "/members");
    assertThat(link.secret()).isFalse();
  }

  @Test
  void givenBaseUrlWithAPath_whenLinked_thenThePathIsKept() {
    // When
    DashboardLinks.Link link =
        new DashboardLinks("https://example.com/dashboard").route("/account");

    // Then
    assertThat(link.url()).isEqualTo("https://example.com/dashboard/account");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "//evil.example.com/organizations",
        "/organizations/../../evil",
        "/organizations/not-a-uuid/members",
        "/invitations/accept",
        "https://evil.example.com/account",
        "/account?next=https://evil.example.com",
        ""
      })
  void givenPathOutsideAllowlist_whenLinked_thenRefused(String path) {
    // When / Then
    assertThatThrownBy(() -> links.route(path)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ftp://app.example.com",
        "https://user@app.example.com",
        "https://app.example.com?x=1",
        "https://app.example.com#x",
        "/relative"
      })
  void givenOtherOrigin_whenLinked_thenRefused(String baseUrl) {
    // When / Then
    assertThatThrownBy(() -> new DashboardLinks(baseUrl))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"hri_short", "hri_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA!", "token", ""})
  void givenMalformedToken_whenAcceptLinkBuilt_thenRefused(String token) {
    // When / Then
    assertThatThrownBy(() -> links.accept(token)).isInstanceOf(IllegalArgumentException.class);
  }
}
