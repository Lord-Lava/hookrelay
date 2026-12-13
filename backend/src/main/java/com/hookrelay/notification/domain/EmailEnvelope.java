package com.hookrelay.notification.domain;

import com.hookrelay.common.DisplayText;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * One rendered message, exactly as it is handed to the provider ({@code docs/EMAIL_PLAN.md}
 * Sections 8.3 and 9.1, decision D-E11). It is built once, when the message is enqueued, and stored
 * only as ciphertext; every attempt sends the same envelope, so every attempt sends the same bytes
 * (decision D-E38). {@link #toString()} never shows any part of it.
 *
 * @param fromAddress the sender address on the sending domain
 * @param fromName the sender's display name: 1 to {@value #MAX_FROM_NAME_LENGTH} displayable
 *     characters without {@code " < > \ , ;}
 * @param replyTo the reply-to address, or null
 * @param to the one recipient
 * @param subject 1 to {@value #MAX_SUBJECT_LENGTH} displayable characters (single line)
 * @param text the plain-text part, never empty
 * @param html the HTML part, never empty
 * @param tags at most {@value #MAX_TAGS} provider tags of fixed vocabulary
 */
public record EmailEnvelope(
    String fromAddress,
    String fromName,
    String replyTo,
    String to,
    String subject,
    String text,
    String html,
    List<EmailTag> tags) {

  /** Longest sender display name, in code points. */
  public static final int MAX_FROM_NAME_LENGTH = 64;

  /** Longest subject, in code points. */
  public static final int MAX_SUBJECT_LENGTH = 200;

  /**
   * Most UTF-8 bytes of the text and HTML parts together, so that the stored ciphertext of the
   * whole envelope stays below the column's 64 KiB bound.
   */
  public static final int MAX_BODY_BYTES = 48 * 1024;

  /** Most provider tags. */
  public static final int MAX_TAGS = 5;

  private static final String FROM_NAME_FORBIDDEN = "\"<>\\,;";

  public EmailEnvelope {
    EmailAddresses.requireValid(fromAddress, "fromAddress");
    if (replyTo != null) {
      EmailAddresses.requireValid(replyTo, "replyTo");
    }
    EmailAddresses.requireValid(to, "to");
    requireFromName(fromName);
    requireSubject(subject);
    if (text == null || text.isBlank() || html == null || html.isBlank()) {
      throw new IllegalArgumentException("An email needs a text part and an HTML part");
    }
    long bodyBytes =
        (long) text.getBytes(StandardCharsets.UTF_8).length
            + html.getBytes(StandardCharsets.UTF_8).length;
    if (bodyBytes > MAX_BODY_BYTES) {
      throw new IllegalArgumentException(
          "The text and HTML parts together exceed " + MAX_BODY_BYTES + " bytes");
    }
    tags = tags == null ? List.of() : List.copyOf(tags);
    if (tags.size() > MAX_TAGS) {
      throw new IllegalArgumentException("An email has at most " + MAX_TAGS + " tags");
    }
  }

  private static void requireFromName(String fromName) {
    if (fromName == null
        || fromName.isBlank()
        || fromName.codePointCount(0, fromName.length()) > MAX_FROM_NAME_LENGTH
        || !DisplayText.displayable(fromName)
        || fromName.chars().anyMatch(character -> FROM_NAME_FORBIDDEN.indexOf(character) >= 0)) {
      throw new IllegalArgumentException(
          "fromName must be 1 to "
              + MAX_FROM_NAME_LENGTH
              + " displayable characters without quotes, angle brackets, backslashes, commas or"
              + " semicolons");
    }
  }

  private static void requireSubject(String subject) {
    if (subject == null
        || subject.isBlank()
        || subject.codePointCount(0, subject.length()) > MAX_SUBJECT_LENGTH
        || !DisplayText.displayable(subject)) {
      throw new IllegalArgumentException(
          "subject must be 1 to " + MAX_SUBJECT_LENGTH + " displayable characters on one line");
    }
  }

  @Override
  public String toString() {
    return "EmailEnvelope[redacted]";
  }
}
