package com.hookrelay.security;

public interface SigningSecretService {

  /**
   * Generates a new signing secret: {@code whsec_} followed by the standard base64 encoding (RFC
   * 4648 section 4, with {@code =} padding) of 32 bytes from a cryptographically secure random
   * generator, 44 characters after the prefix. This is the Standard Webhooks secret convention;
   * receivers decode the material after the prefix with the standard alphabet to obtain the
   * HMAC-SHA256 key. Secrets issued before this format (URL-safe alphabet, no padding) remain
   * verifiable through the signer's dual-alphabet decoder.
   */
  String generateSecret();

  /** Encrypts a plaintext signing secret using AES-256-GCM with a unique nonce. */
  EncryptedSecret encrypt(String plaintext);

  /** Decrypts an encrypted signing secret back to plaintext. */
  String decrypt(String ciphertext, byte[] nonce, String keyVersion);

  /** Returns whether the service is configured with a valid encryption key. */
  boolean isConfigured();

  /** Holds the result of an encryption operation. */
  record EncryptedSecret(String ciphertext, byte[] nonce, String keyVersion) {}
}
