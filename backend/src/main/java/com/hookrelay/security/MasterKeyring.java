package com.hookrelay.security;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;

/**
 * The versioned AES-256 master keys of {@code hookrelay.signing.*} (ADR-010; {@code
 * docs/EMAIL_PLAN.md} Section 9.1): the current key and its version, plus the retired keys that
 * keep older ciphertexts readable. Extracted from {@link AesGcmSigningSecretService} so that the
 * email content cipher uses the same keys under its own additional-data domain; the signing
 * service's behaviour, messages and ciphertext format are unchanged.
 */
final class MasterKeyring {

  private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  private final String currentVersion;
  private final SecretKeySpec currentKey;
  private final Map<String, SecretKeySpec> decryptionKeys;

  private MasterKeyring(
      String currentVersion, SecretKeySpec currentKey, Map<String, SecretKeySpec> decryptionKeys) {
    this.currentVersion = currentVersion;
    this.currentKey = currentKey;
    this.decryptionKeys = decryptionKeys;
  }

  /**
   * The keyring of the settings: unconfigured (no current key) when the encryption key is blank.
   *
   * @throws IllegalStateException for an invalid or duplicate version, or a key that is not
   *     standard base64 of exactly 32 bytes
   */
  static MasterKeyring load(
      String encryptionKeyBase64, String keyVersion, Map<String, String> previousKeys) {
    if (keyVersion == null || !VERSION.matcher(keyVersion).matches()) {
      throw new IllegalStateException("Invalid signing key version");
    }
    if (encryptionKeyBase64 == null || encryptionKeyBase64.isBlank()) {
      return new MasterKeyring(keyVersion, null, Map.of());
    }
    SecretKeySpec current = decodeKey(encryptionKeyBase64);
    Map<String, SecretKeySpec> keys = new HashMap<>();
    previousKeys.forEach((version, value) -> {
      if (!VERSION.matcher(version).matches() || version.equals(keyVersion)) {
        throw new IllegalStateException("Invalid or duplicate signing key version");
      }
      keys.put(version, decodeKey(value));
    });
    keys.put(keyVersion, current);
    return new MasterKeyring(keyVersion, current, Map.copyOf(keys));
  }

  /** Whether a current key is configured. */
  boolean configured() {
    return currentKey != null;
  }

  /** The version {@link #currentKey()} is stored with. */
  String currentVersion() {
    return currentVersion;
  }

  /**
   * The key new ciphertexts are written with.
   *
   * @throws IllegalStateException when no key is configured
   */
  SecretKeySpec currentKey() {
    if (currentKey == null) {
      throw new IllegalStateException("Signing secret encryption is not configured");
    }
    return currentKey;
  }

  /** The key of {@code version}, current or retired, or null for an unknown or null version. */
  SecretKeySpec forVersion(String version) {
    return version == null ? null : decryptionKeys.get(version);
  }

  private static SecretKeySpec decodeKey(String value) {
    final byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(value);
    } catch (IllegalArgumentException exception) {
      throw new IllegalStateException("Signing encryption keys must be base64-encoded");
    }
    if (bytes.length != 32) {
      throw new IllegalStateException("Signing encryption keys must decode to exactly 32 bytes");
    }
    return new SecretKeySpec(bytes, "AES");
  }
}
