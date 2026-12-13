package com.hookrelay.notification.application;

import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import java.util.List;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The plaintext form of a stored envelope ({@code docs/EMAIL_PLAN.md} Section 9.1): UTF-8 JSON of a
 * format-1 document that names every field of the envelope, encrypted by {@code EmailContentCipher}
 * before it is written. It is a storage format of its own, independent of {@link EmailEnvelope}'s
 * Java names, and decoding validates the envelope again. A private mapper keeps it independent of
 * Boot's JSON settings (decision D-E54).
 */
final class EmailContentCodec {

  /** The format of the stored document. */
  static final int FORMAT = 1;

  /** Most plaintext bytes: the ciphertext adds a 16-byte tag and the column holds 64 KiB. */
  static final int MAX_PLAINTEXT_BYTES = 65_536 - 16;

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private EmailContentCodec() {}

  /**
   * The stored form of {@code envelope}.
   *
   * @throws IllegalArgumentException when it would exceed {@value #MAX_PLAINTEXT_BYTES} bytes
   */
  static byte[] encode(EmailEnvelope envelope) {
    Stored stored =
        new Stored(
            FORMAT,
            envelope.fromAddress(),
            envelope.fromName(),
            envelope.replyTo(),
            envelope.to(),
            envelope.subject(),
            envelope.text(),
            envelope.html(),
            envelope.tags().stream().map(tag -> new Tag(tag.name(), tag.value())).toList());
    byte[] bytes = MAPPER.writeValueAsBytes(stored);
    if (bytes.length > MAX_PLAINTEXT_BYTES) {
      throw new IllegalArgumentException(
          "The stored email exceeds " + MAX_PLAINTEXT_BYTES + " bytes");
    }
    return bytes;
  }

  /**
   * The envelope of a stored document.
   *
   * @throws IllegalStateException when the document is not a valid format-1 envelope; neither its
   *     message nor a cause quotes content
   */
  static EmailEnvelope decode(byte[] bytes) {
    try {
      Stored stored = MAPPER.readValue(bytes, Stored.class);
      if (stored.format() != FORMAT) {
        throw new IllegalStateException("Unsupported stored email format");
      }
      return new EmailEnvelope(
          stored.fromAddress(),
          stored.fromName(),
          stored.replyTo(),
          stored.to(),
          stored.subject(),
          stored.text(),
          stored.html(),
          stored.tags() == null
              ? List.of()
              : stored.tags().stream().map(tag -> new EmailTag(tag.name(), tag.value())).toList());
    } catch (JacksonException | IllegalArgumentException invalid) {
      // The cause is dropped on purpose: a parser or validation message can quote the stored
      // content (a subject, an address), which must never reach a log line.
      throw new IllegalStateException("The stored email is not a valid envelope");
    }
  }

  /** The stored document, format {@value #FORMAT}. */
  record Stored(
      int format,
      String fromAddress,
      String fromName,
      String replyTo,
      String to,
      String subject,
      String text,
      String html,
      List<Tag> tags) {}

  /** A stored provider tag. */
  record Tag(String name, String value) {}
}
