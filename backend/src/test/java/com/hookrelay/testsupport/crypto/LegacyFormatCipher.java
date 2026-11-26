package com.hookrelay.testsupport.crypto;

import com.hookrelay.security.SigningSecretService;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * TEST-ONLY writer of legacy (format 1) signing-secret ciphertexts: AES-256-GCM with a 96-bit nonce
 * and a 128-bit tag but no additional authenticated data, exactly as the application encrypted
 * before remediation step R2.3. Production code can no longer produce this format; tests use it to
 * seed rows that must keep decrypting and that the re-encryption job must migrate.
 */
public final class LegacyFormatCipher {

  private static final SecureRandom RANDOM = new SecureRandom();

  private LegacyFormatCipher() {}

  /**
   * Encrypts {@code plaintext} under {@code keyBase64} without additional authenticated data.
   *
   * @return a {@link SigningSecretService#FORMAT_UNBOUND} ciphertext labelled {@code keyVersion}
   */
  public static EncryptedSecret encrypt(String keyBase64, String keyVersion, String plaintext) {
    byte[] nonce = new byte[12];
    RANDOM.nextBytes(nonce);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.ENCRYPT_MODE,
          new SecretKeySpec(Base64.getDecoder().decode(keyBase64), "AES"),
          new GCMParameterSpec(128, nonce));
      byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
      return new EncryptedSecret(
          Base64.getEncoder().encodeToString(ciphertext),
          nonce,
          keyVersion,
          SigningSecretService.FORMAT_UNBOUND);
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("Legacy test encryption failed", exception);
    }
  }
}
