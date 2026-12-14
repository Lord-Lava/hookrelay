package com.hookrelay.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests of {@link EmailEnvelope}, {@link EmailAddresses} and {@link EmailTag}. */
class EmailEnvelopeTest {

  private static final String FROM = "notifications@notify.example.com";
  private static final String TO = "invitee@example.com";

  // ==================== ADDRESSES ====================

  @ParameterizedTest
  @ValueSource(strings = {"a@b", "invitee@example.com", "first.last+tag@sub.example.co"})
  void givenWellFormedAddress_whenValidated_thenAccepted(String address) {
    // When / Then
    assertThat(EmailAddresses.isValid(address)).isTrue();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "ab",
        "no-at-sign",
        "@example.com",
        "user@",
        "two@at@example.com",
        "space here@example.com",
        "tab\t@example.com",
        "comma,list@example.com",
        "semi;colon@example.com",
        "angle<bracket@example.com",
        "quote\"d@example.com",
        "paren(s)@example.com",
        "colon:group@example.com",
        "back\\slash@example.com",
        "\u00FCser@example.com",
        "line\nbreak@example.com"
      })
  void givenMalformedAddress_whenValidated_thenRefused(String address) {
    // When / Then
    assertThat(EmailAddresses.isValid(address)).isFalse();
  }

  @Test
  void givenAddressOf321Characters_whenValidated_thenRefused() {
    // Given
    String local = "a".repeat(64);
    String address = local + "@" + "b".repeat(320 - 65) + "c";

    // When / Then
    assertThat(address).hasSize(321);
    assertThat(EmailAddresses.isValid(address)).isFalse();
    assertThat(EmailAddresses.isValid(address.substring(1))).isTrue();
  }

  @Test
  void givenMalformedAddress_whenRequired_thenMessageNamesTheFieldNotTheValue() {
    // When / Then
    assertThatThrownBy(() -> EmailAddresses.requireValid("secret,value@example.com", "to"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("to must be a valid email address");
  }

  // ==================== ENVELOPE ====================

  @Test
  void givenValidParts_whenCreated_thenToStringRevealsNothing() {
    // When
    EmailEnvelope envelope = envelope("HookRelay", "Subject line", "text", "<p>html</p>");

    // Then
    assertThat(envelope.toString()).isEqualTo("EmailEnvelope[redacted]");
    assertThat(envelope.tags()).containsExactly(new EmailTag("kind", "invitation"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", "  ", "Name \"Quoted\"", "A <b>", "Back\\slash", "Comma, Inc", "Semi;colon"})
  void givenUnsafeFromName_whenCreated_thenRefused(String fromName) {
    // When / Then
    assertThatThrownBy(() -> envelope(fromName, "Subject", "text", "<p>html</p>"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("fromName must be");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Line one\nline two", "Carriage\rreturn", "Bidi \u202E override"})
  void givenUnsafeSubject_whenCreated_thenRefused(String subject) {
    // When / Then
    assertThatThrownBy(() -> envelope("HookRelay", subject, "text", "<p>html</p>"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("subject must be");
  }

  @Test
  void givenSubjectAtAndBeyondItsLimit_whenCreated_thenOnlyTheLimitAccepted() {
    // Given
    String atLimit = "s".repeat(EmailEnvelope.MAX_SUBJECT_LENGTH);

    // When / Then
    assertThat(envelope("HookRelay", atLimit, "text", "<p>html</p>").subject()).hasSize(200);
    assertThatThrownBy(() -> envelope("HookRelay", atLimit + "s", "text", "<p>html</p>"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenBodiesAtAndBeyondTheirLimit_whenCreated_thenOnlyTheLimitAccepted() {
    // Given
    String half = "x".repeat(EmailEnvelope.MAX_BODY_BYTES / 2);

    // When / Then
    assertThat(envelope("HookRelay", "Subject", half, half).text()).hasSize(half.length());
    assertThatThrownBy(() -> envelope("HookRelay", "Subject", half, half + "x"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("exceed");
  }

  @Test
  void givenMissingPart_whenCreated_thenRefused() {
    // When / Then
    assertThatThrownBy(() -> envelope("HookRelay", "Subject", " ", "<p>html</p>"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> envelope("HookRelay", "Subject", "text", null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenSixTags_whenCreated_thenRefused() {
    // Given
    List<EmailTag> tags =
        List.of(
            new EmailTag("a", "1"),
            new EmailTag("b", "2"),
            new EmailTag("c", "3"),
            new EmailTag("d", "4"),
            new EmailTag("e", "5"),
            new EmailTag("f", "6"));

    // When / Then
    assertThatThrownBy(
            () -> new EmailEnvelope(FROM, "HookRelay", null, TO, "Subject", "t", "<p>h</p>", tags))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "has space", "dot.ted", "ümlaut"})
  void givenTagOutsideTheTokenAlphabet_whenCreated_thenRefused(String value) {
    // When / Then
    assertThatThrownBy(() -> new EmailTag("kind", value))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new EmailTag(value, "invitation"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static EmailEnvelope envelope(String fromName, String subject, String text, String html) {
    return new EmailEnvelope(
        FROM, fromName, null, TO, subject, text, html, List.of(new EmailTag("kind", "invitation")));
  }
}
