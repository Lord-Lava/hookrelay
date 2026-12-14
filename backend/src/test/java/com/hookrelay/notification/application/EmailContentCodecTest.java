package com.hookrelay.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests of the stored envelope format ({@code docs/EMAIL_PLAN.md} Section 9.1). */
class EmailContentCodecTest {

  private static final EmailEnvelope ENVELOPE =
      new EmailEnvelope(
          "notifications@notify.example.com",
          "HookRelay",
          "support@example.com",
          "invitee@example.com",
          "HookRelay: You're invited to join Acme",
          "Hello\nOpen: https://app.example.com/invitations/accept#token=hri_x",
          "<p>Hello &amp; welcome</p>",
          List.of(new EmailTag("kind", "invitation"), new EmailTag("environment", "test")));

  @Test
  void givenEnvelope_whenEncodedAndDecoded_thenEveryFieldRoundTrips() {
    // When
    EmailEnvelope decoded = EmailContentCodec.decode(EmailContentCodec.encode(ENVELOPE));

    // Then
    assertThat(decoded).usingRecursiveComparison().isEqualTo(ENVELOPE);
  }

  @Test
  void givenEnvelopeWithoutReplyTo_whenRoundTripped_thenReplyToStaysAbsent() {
    // Given
    EmailEnvelope withoutReplyTo =
        new EmailEnvelope(
            ENVELOPE.fromAddress(),
            ENVELOPE.fromName(),
            null,
            ENVELOPE.to(),
            ENVELOPE.subject(),
            ENVELOPE.text(),
            ENVELOPE.html(),
            List.of());

    // When
    EmailEnvelope decoded = EmailContentCodec.decode(EmailContentCodec.encode(withoutReplyTo));

    // Then
    assertThat(decoded.replyTo()).isNull();
    assertThat(decoded.tags()).isEmpty();
  }

  @Test
  void givenStoredDocument_whenRead_thenItIsFormatOne() {
    // When
    String json = new String(EmailContentCodec.encode(ENVELOPE), StandardCharsets.UTF_8);

    // Then
    assertThat(json).startsWith("{\"format\":1,");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not json",
        "{\"format\":2,\"fromAddress\":\"a@example.com\"}",
        "{\"format\":1,\"fromAddress\":\"no-at-sign\",\"fromName\":\"HookRelay\","
            + "\"to\":\"secret-recipient@example.com\",\"subject\":\"s\",\"text\":\"t\","
            + "\"html\":\"h\"}"
      })
  void givenUnusableDocument_whenDecoded_thenFailsWithoutQuotingContent(String document) {
    // When / Then
    assertThatThrownBy(() -> EmailContentCodec.decode(document.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalStateException.class)
        .hasNoCause()
        .satisfies(failure ->
            assertThat(failure.getMessage())
                .doesNotContain("secret-recipient")
                .doesNotContain("no-at-sign"));
  }

  @Test
  void givenEnvelopeThatEscapesBeyondTheColumn_whenEncoded_thenRefused() {
    // Given: 48,000 quotes, doubled by JSON escaping, exceed the 64 KiB column with the tag
    String quotes = "\"".repeat(24_000);
    EmailEnvelope large =
        new EmailEnvelope(
            ENVELOPE.fromAddress(),
            ENVELOPE.fromName(),
            null,
            ENVELOPE.to(),
            ENVELOPE.subject(),
            quotes,
            quotes,
            List.of());

    // When / Then
    assertThatThrownBy(() -> EmailContentCodec.encode(large))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The stored email exceeds 65520 bytes");
  }
}
