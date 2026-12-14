package com.hookrelay.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts the rendered content of an email message at rest ({@code docs/EMAIL_PLAN.md} Section
 * 9.1, decision D-E11): AES-256-GCM with a fresh 96-bit nonce and a 128-bit tag under the current
 * master key of {@code hookrelay.signing.*} ({@link MasterKeyring}), with additional authenticated
 * data that binds the ciphertext to its message and to this purpose:
 *
 * <pre>
 *   ASCII "hookrelay.notification.email-content" (36 bytes) || 0x01 || message UUID (16 bytes)
 * </pre>
 *
 * <p>The label differs from the signing secrets' {@code hookrelay.endpoint.signing-secret}, which
 * is not changed, so a ciphertext of one purpose never authenticates as the other although both use
 * the same keys; a ciphertext copied onto another message fails the tag check. Decryption uses the
 * key of the stored version, so a retired key keeps queued messages readable (Section 9.4).
 */
public final class EmailContentCipher {

  /** The format byte of this domain's additional data. */
  static final byte FORMAT = 0x01;

  private static final byte[] AAD_DOMAIN =
      "hookrelay.notification.email-content".getBytes(StandardCharsets.US_ASCII);

  /** Label (36 bytes), format byte, then the message UUID (16 bytes). */
  static final int AAD_LENGTH = AAD_DOMAIN.length + 1 + 16;

  private static final int GCM_NONCE_BYTES = 12;
  private static final int GCM_TAG_BITS = 128;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private final MasterKeyring keyring;

  /** The cipher of the master keys of {@code properties}. */
  public EmailContentCipher(SigningProperties properties) {
    Objects.requireNonNull(properties, "properties");
    this.keyring =
        MasterKeyring.load(
            properties.encryptionKey(), properties.keyVersion(), properties.decryptionKeys());
  }

  /** Whether a master key is configured. */
  public boolean isConfigured() {
    return keyring.configured();
  }

  /**
   * Encrypts {@code plaintext} for message {@code messageId}.
   *
   * @throws IllegalStateException when no master key is configured
   */
  public EncryptedContent encrypt(UUID messageId, byte[] plaintext) {
    Objects.requireNonNull(messageId, "messageId");
    Objects.requireNonNull(plaintext, "plaintext");
    byte[] nonce = new byte[GCM_NONCE_BYTES];
    SECURE_RANDOM.nextBytes(nonce);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.ENCRYPT_MODE, keyring.currentKey(), new GCMParameterSpec(GCM_TAG_BITS, nonce));
      cipher.updateAAD(additionalData(messageId));
      return new EncryptedContent(cipher.doFinal(plaintext), nonce, keyring.currentVersion());
    } catch (GeneralSecurityException failed) {
      throw new IllegalStateException("Failed to encrypt email content", failed);
    }
  }

  /**
   * Decrypts the stored content of message {@code messageId}.
   *
   * @throws IllegalStateException when the key version is unknown or the ciphertext does not
   *     authenticate (wrong message, wrong purpose, tampering); never with content in the message
   */
  public byte[] decrypt(UUID messageId, EncryptedContent stored) {
    Objects.requireNonNull(messageId, "messageId");
    Objects.requireNonNull(stored, "stored");
    SecretKeySpec key = keyring.forVersion(stored.keyVersion());
    if (key == null) {
      throw new IllegalStateException("Unsupported key version of email content");
    }
    if (stored.nonce().length != GCM_NONCE_BYTES) {
      throw new IllegalStateException("Email content nonce must contain 12 bytes");
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, stored.nonce()));
      cipher.updateAAD(additionalData(messageId));
      return cipher.doFinal(stored.ciphertext());
    } catch (GeneralSecurityException failed) {
      throw new IllegalStateException("Failed to decrypt email content", failed);
    }
  }

  /** The additional authenticated data of {@code messageId}, 53 bytes. */
  static byte[] additionalData(UUID messageId) {
    return ByteBuffer.allocate(AAD_LENGTH)
        .put(AAD_DOMAIN)
        .put(FORMAT)
        .putLong(messageId.getMostSignificantBits())
        .putLong(messageId.getLeastSignificantBits())
        .array();
  }

  /**
   * Stored content: the ciphertext with its tag, the nonce and the key version.
   *
   * @param ciphertext the ciphertext followed by the 16-byte tag
   * @param nonce the 12-byte nonce
   * @param keyVersion the version of the key it was written with
   */
  public record EncryptedContent(byte[] ciphertext, byte[] nonce, String keyVersion) {

    public EncryptedContent {
      Objects.requireNonNull(ciphertext, "ciphertext");
      Objects.requireNonNull(nonce, "nonce");
      Objects.requireNonNull(keyVersion, "keyVersion");
    }

    @Override
    public String toString() {
      return "EncryptedContent[keyVersion=" + keyVersion + "]";
    }
  }
}
