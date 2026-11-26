package com.hookrelay.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * AES-256-GCM implementation of {@link SigningSecretService}.
 *
 * <p>The encryption key is injected through {@code hookrelay.signing.encryption-key}
 * (base64-encoded 256-bit key) and must be provided via external configuration. No default or
 * hardcoded key is ever used. When no key is configured, {@link #isConfigured()} returns false and
 * encrypt/decrypt throw {@link IllegalStateException}.
 *
 * <p>Ciphertexts are written in {@link #FORMAT_BOUND}: the GCM additional authenticated data is
 * {@link #additionalData(SecretBinding)}, which binds the ciphertext to its (project id, endpoint
 * id) row. {@link #FORMAT_UNBOUND} ciphertexts, written before remediation step R2.3, are still
 * decrypted without additional data until the re-encryption job migrates them (ADR-010).
 */
@Service
@EnableConfigurationProperties(SigningProperties.class)
public class AesGcmSigningSecretService implements SigningSecretService, InitializingBean {

  private static final String SECRET_PREFIX = "whsec_";
  private static final int SECRET_ENTROPY_BYTES = 32; // 256 bits
  private static final int GCM_NONCE_BITS = 96;
  private static final int GCM_TAG_BITS = 128;

  /** Domain-separation label at the start of the format-2 additional authenticated data. */
  private static final byte[] AAD_DOMAIN =
      "hookrelay.endpoint.signing-secret".getBytes(StandardCharsets.US_ASCII);

  /** Label (33 bytes), format byte, then two UUIDs of 16 bytes each. */
  static final int AAD_LENGTH = AAD_DOMAIN.length + 1 + 2 * 16;

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private final String encryptionKeyBase64;
  private final String keyVersion;
  private SecretKeySpec secretKey;
  private final Map<String, String> previousKeys;
  private Map<String, SecretKeySpec> decryptionKeys = Map.of();

  public AesGcmSigningSecretService(String key, String version) {
    this(new SigningProperties(key, version, Map.of()));
  }

  @Autowired
  public AesGcmSigningSecretService(SigningProperties properties) {
    this.encryptionKeyBase64 = properties.encryptionKey();
    this.keyVersion = properties.keyVersion();
    this.previousKeys = properties.decryptionKeys();
  }

  @Override
  public void afterPropertiesSet() {
    if (!keyVersion.matches("[A-Za-z0-9_-]{1,32}"))
      throw new IllegalStateException("Invalid signing key version");
    if (encryptionKeyBase64 == null || encryptionKeyBase64.isBlank()) return;
    secretKey = decodeKey(encryptionKeyBase64);
    Map<String, SecretKeySpec> keys = new HashMap<>();
    previousKeys.forEach((version, value) -> {
      if (!version.matches("[A-Za-z0-9_-]{1,32}") || version.equals(keyVersion))
        throw new IllegalStateException("Invalid or duplicate signing key version");
      keys.put(version, decodeKey(value));
    });
    keys.put(keyVersion, secretKey);
    decryptionKeys = Map.copyOf(keys);
  }

  private static SecretKeySpec decodeKey(String value) {
    final byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(value);
    } catch (IllegalArgumentException exception) {
      throw new IllegalStateException("Signing encryption keys must be base64-encoded");
    }
    if (bytes.length != 32)
      throw new IllegalStateException("Signing encryption keys must decode to exactly 32 bytes");
    return new SecretKeySpec(bytes, "AES");
  }

  @Override
  public boolean isConfigured() {
    return secretKey != null;
  }

  @Override
  public String generateSecret() {
    byte[] entropy = new byte[SECRET_ENTROPY_BYTES];
    SECURE_RANDOM.nextBytes(entropy);
    return SECRET_PREFIX + Base64.getEncoder().encodeToString(entropy);
  }

  @Override
  public String currentKeyVersion() {
    return keyVersion;
  }

  @Override
  public int currentFormat() {
    return FORMAT_BOUND;
  }

  @Override
  public EncryptedSecret encrypt(String plaintext, SecretBinding binding) {
    if (!isConfigured()) {
      throw new IllegalStateException("Signing secret encryption is not configured");
    }
    if (plaintext == null || plaintext.isBlank()) {
      throw new IllegalArgumentException("plaintext must not be blank");
    }
    if (binding == null) {
      throw new IllegalArgumentException("binding must not be null");
    }
    byte[] nonce = new byte[GCM_NONCE_BITS / 8];
    SECURE_RANDOM.nextBytes(nonce);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
      cipher.updateAAD(additionalData(binding));
      byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
      return new EncryptedSecret(
          Base64.getEncoder().encodeToString(ciphertext), nonce, keyVersion, FORMAT_BOUND);
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("Failed to encrypt signing secret", exception);
    }
  }

  @Override
  public String decrypt(EncryptedSecret stored, SecretBinding binding) {
    if (!isConfigured()) {
      throw new IllegalStateException("Signing secret encryption is not configured");
    }
    if (stored == null || stored.ciphertext() == null || stored.ciphertext().isBlank()) {
      throw new IllegalArgumentException("ciphertext must not be blank");
    }
    if (stored.nonce() == null || stored.nonce().length != 12) {
      throw new IllegalArgumentException("nonce must contain 12 bytes");
    }
    if (binding == null) {
      throw new IllegalArgumentException("binding must not be null");
    }
    int format = stored.format();
    if (format != FORMAT_UNBOUND && format != FORMAT_BOUND) {
      throw new IllegalStateException("Unsupported ciphertext format");
    }
    // A disabled legacy row may have a nonce but no key version (V6); the immutable keyring map
    // rejects a null lookup key, so a missing version is handled like an unknown one.
    String version = stored.keyVersion();
    SecretKeySpec key = version == null ? null : decryptionKeys.get(version);
    if (key == null) {
      throw new IllegalStateException("Unsupported key version: " + version);
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, stored.nonce()));
      // FORMAT_UNBOUND (legacy) ciphertexts were written without additional data.
      if (format == FORMAT_BOUND) {
        cipher.updateAAD(additionalData(binding));
      }
      byte[] plaintext = cipher.doFinal(Base64.getDecoder().decode(stored.ciphertext()));
      return new String(plaintext, StandardCharsets.UTF_8);
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("Failed to decrypt signing secret", exception);
    }
  }

  /**
   * The format-2 additional authenticated data, 66 bytes: the ASCII label {@code
   * hookrelay.endpoint.signing-secret} (33 bytes), the format byte {@code 0x02}, then the project
   * id and the endpoint id, each as its most significant and then least significant 64 bits,
   * big-endian (16 bytes per UUID).
   */
  static byte[] additionalData(SecretBinding binding) {
    return ByteBuffer.allocate(AAD_LENGTH)
        .put(AAD_DOMAIN)
        .put((byte) FORMAT_BOUND)
        .putLong(binding.projectId().getMostSignificantBits())
        .putLong(binding.projectId().getLeastSignificantBits())
        .putLong(binding.endpointId().getMostSignificantBits())
        .putLong(binding.endpointId().getLeastSignificantBits())
        .array();
  }
}
