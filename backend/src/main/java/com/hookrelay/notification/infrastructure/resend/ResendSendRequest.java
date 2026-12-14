package com.hookrelay.notification.infrastructure.resend;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/**
 * The body of {@code POST /emails} ({@code docs/EMAIL_PLAN.md} Section 17): built from the frozen
 * envelope and serialized by a mapper of its own with a fixed field order, so one envelope always
 * gives the same bytes, whatever the application's JSON settings are (decision D-E38; pinned by a
 * golden test). {@code reply_to} is left out when there is none.
 *
 * @param from {@code "Name" <address>}: the display name as an RFC 5322 quoted string, so a name
 *     with {@code :}, {@code @} or {@code (} cannot be read as an address (the envelope already
 *     refuses {@code "}, {@code \}, {@code <}, {@code >}, {@code ,} and {@code ;} in it)
 * @param to the one recipient, as Resend's array form
 * @param subject the subject
 * @param html the HTML part
 * @param text the plain-text part
 * @param replyTo the reply-to address, or null
 * @param tags the provider tags
 */
@JsonPropertyOrder({"from", "to", "subject", "html", "text", "reply_to", "tags"})
record ResendSendRequest(
    String from,
    List<String> to,
    String subject,
    String html,
    String text,
    @JsonProperty("reply_to") @JsonInclude(JsonInclude.Include.NON_NULL) String replyTo,
    List<Tag> tags) {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  /** The request of {@code envelope}. */
  static ResendSendRequest of(EmailEnvelope envelope) {
    return new ResendSendRequest(
        "\"" + envelope.fromName() + "\" <" + envelope.fromAddress() + ">",
        List.of(envelope.to()),
        envelope.subject(),
        envelope.html(),
        envelope.text(),
        envelope.replyTo(),
        envelope.tags().stream().map(Tag::of).toList());
  }

  /** The exact bytes sent. */
  byte[] bytes() {
    return MAPPER.writeValueAsBytes(this);
  }

  @Override
  public String toString() {
    return "ResendSendRequest[redacted]";
  }

  /**
   * One Resend tag.
   *
   * @param name its name
   * @param value its value
   */
  @JsonPropertyOrder({"name", "value"})
  record Tag(String name, String value) {

    static Tag of(EmailTag tag) {
      return new Tag(tag.name(), tag.value());
    }
  }
}
