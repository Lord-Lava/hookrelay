package com.hookrelay.security;

import java.util.Objects;
import java.util.UUID;

/**
 * Encrypts endpoint signing secrets at rest.
 *
 * <p>Every ciphertext is AES-256-GCM under a versioned master key. Its stored format says how it is
 * authenticated: {@link #FORMAT_UNBOUND} ciphertexts (written before remediation step R2.3) carry
 * no additional authenticated data; {@link #FORMAT_BOUND} ciphertexts are bound to their endpoint
 * row through the GCM additional authenticated data, so a ciphertext copied onto another row fails
 * the tag check (audit M-20). New ciphertexts are always {@link #FORMAT_BOUND}. See ADR-010.
 */
public interface SigningSecretService {

  /** Legacy ciphertext format: AES-256-GCM without additional authenticated data. */
  int FORMAT_UNBOUND = 1;

  /** AES-256-GCM whose additional authenticated data binds it to (project id, endpoint id). */
  int FORMAT_BOUND = 2;

  /**
   * Generates a new signing secret: {@code whsec_} followed by the standard base64 encoding (RFC
   * 4648 section 4, with {@code =} padding) of 32 bytes from a cryptographically secure random
   * generator, 44 characters after the prefix. This is the Standard Webhooks secret convention;
   * receivers decode the material after the prefix with the standard alphabet to obtain the
   * HMAC-SHA256 key. Secrets issued before this format (URL-safe alphabet, no padding) remain
   * verifiable through the signer's dual-alphabet decoder.
   */
  String generateSecret();

  /**
   * Encrypts a plaintext signing secret with the current key under a fresh 96-bit nonce, bound to
   * {@code binding}. The result is always {@link #FORMAT_BOUND} with {@link #currentKeyVersion()}.
   */
  EncryptedSecret encrypt(String plaintext, SecretBinding binding);

  /**
   * Decrypts a stored signing secret with the key of its stored version. A {@link #FORMAT_BOUND}
   * ciphertext decrypts only with the binding it was encrypted for; a {@link #FORMAT_UNBOUND}
   * ciphertext ignores the binding.
   *
   * @throws IllegalStateException when the format or key version is unsupported or the ciphertext
   *     does not authenticate (wrong key, wrong binding, tampering)
   */
  String decrypt(EncryptedSecret stored, SecretBinding binding);

  /** Returns the key version that {@link #encrypt} writes. */
  String currentKeyVersion();

  /** Returns the ciphertext format that {@link #encrypt} writes ({@link #FORMAT_BOUND}). */
  int currentFormat();

  /** Returns whether the service is configured with a valid encryption key. */
  boolean isConfigured();

  /** The endpoint row a ciphertext belongs to; part of the format-2 additional data. */
  record SecretBinding(UUID projectId, UUID endpointId) {
    public SecretBinding {
      Objects.requireNonNull(projectId, "projectId");
      Objects.requireNonNull(endpointId, "endpointId");
    }
  }

  /**
   * A stored ciphertext: base64 ciphertext with its GCM tag, the 12-byte nonce, the key version and
   * the format ({@link #FORMAT_UNBOUND} or {@link #FORMAT_BOUND}).
   */
  record EncryptedSecret(String ciphertext, byte[] nonce, String keyVersion, int format) {
    @Override
    public String toString() {
      return "EncryptedSecret[keyVersion=" + keyVersion + ", format=" + format + "]";
    }
  }
}
