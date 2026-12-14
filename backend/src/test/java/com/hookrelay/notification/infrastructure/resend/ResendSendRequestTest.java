package com.hookrelay.notification.infrastructure.resend;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Golden tests of {@link ResendSendRequest} (decision D-E38, requirement R5): one envelope always
 * gives exactly these bytes, so every retry of a message sends the body of its first attempt. A
 * change here changes the bytes of messages already queued; make it only deliberately.
 */
class ResendSendRequestTest {

  @Test
  void givenFixedEnvelope_whenSerialized_thenBytesEqualGoldenText() {
    // Given
    EmailEnvelope envelope =
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            "support@example.com",
            "invitee@example.com",
            "HookRelay: You're invited to join Acme",
            "Hello\nOpen: https://app.example.com/invitations/accept#token=hri_x",
            "<p>Hello &amp; welcome</p>",
            List.of(new EmailTag("kind", "invitation"), new EmailTag("environment", "test")));

    // When
    byte[] bytes = ResendSendRequest.of(envelope).bytes();

    // Then
    assertThat(new String(bytes, StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"from\":\"\\\"HookRelay\\\" <notifications@notify.example.com>\","
                + "\"to\":[\"invitee@example.com\"],"
                + "\"subject\":\"HookRelay: You're invited to join Acme\","
                + "\"html\":\"<p>Hello &amp; welcome</p>\","
                + "\"text\":\"Hello\\nOpen: https://app.example.com/invitations/accept#token=hri_x\","
                + "\"reply_to\":\"support@example.com\","
                + "\"tags\":[{\"name\":\"kind\",\"value\":\"invitation\"},"
                + "{\"name\":\"environment\",\"value\":\"test\"}]}");
  }

  @Test
  void givenNoReplyTo_whenSerialized_thenFieldLeftOut() {
    // Given
    EmailEnvelope envelope =
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            null,
            "invitee@example.com",
            "Subject",
            "text",
            "<p>html</p>",
            List.of());

    // When
    String json = new String(ResendSendRequest.of(envelope).bytes(), StandardCharsets.UTF_8);

    // Then
    assertThat(json).doesNotContain("reply_to").endsWith("\"tags\":[]}");
  }

  @Test
  void givenSameEnvelope_whenSerializedRepeatedly_thenIdenticalBytes() {
    // Given
    EmailEnvelope envelope =
        new EmailEnvelope(
            "notifications@notify.example.com",
            "HookRelay",
            null,
            "invitee@example.com",
            "Subject ü",
            "text",
            "<p>html</p>",
            List.of(new EmailTag("kind", "api_key_created")));

    // When / Then
    assertThat(ResendSendRequest.of(envelope).bytes())
        .isEqualTo(ResendSendRequest.of(envelope).bytes());
  }
}
