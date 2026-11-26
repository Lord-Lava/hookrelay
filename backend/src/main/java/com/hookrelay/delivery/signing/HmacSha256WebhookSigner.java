package com.hookrelay.delivery.signing;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC-SHA256 implementation of {@link WebhookSigner}.
 *
 * <p>The signed message is: {@code webhook-id.webhook-timestamp.rawBodyBytes} The signature is
 * formatted as: {@code v1,<base64(HMAC-SHA256(key, message))>}
 *
 * <p>The signing key is derived from the webhook signing secret by stripping the {@code whsec_}
 * prefix (if present) and base64-decoding the remainder. HookRelay issues secrets in the standard
 * base64 alphabet with padding, as Standard Webhooks libraries expect. Secrets issued before
 * remediation step R1.3b use the URL-safe alphabet without padding and are still accepted: material
 * containing {@code -} or {@code _} is decoded with the URL-safe alphabet, any other material with
 * the standard alphabet, and material mixing both alphabets is rejected. The two alphabets differ
 * only in the characters for values 62 and 63, so this choice is unambiguous. The resulting key
 * must be 32 bytes (256 bits). See {@code docs/receiving-webhooks.md} and ADR-015.
 *
 * <p>The key is derived on every call and never cached: a cache keyed by plaintext secrets would
 * keep every secret the process ever signed with on the heap (audit L-02). One base64 decode per
 * attempt is negligible next to the HTTPS round trip.
 */
public class HmacSha256WebhookSigner implements WebhookSigner {

  private static final String SIGNATURE_PREFIX = "v1,";
  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final String SECRET_PREFIX = "whsec_";
  private static final byte[] DOT = ".".getBytes(StandardCharsets.UTF_8);
  private static final int KEY_SIZE_BYTES = 32;

  private final ThreadLocal<Mac> macThreadLocal =
      ThreadLocal.withInitial(() -> {
        try {
          return Mac.getInstance(HMAC_ALGORITHM);
        } catch (NoSuchAlgorithmException e) {
          throw new ExceptionInInitializerError(e);
        }
      });

  @Override
  public String sign(
      UUID deliveryId, long timestampSeconds, byte[] bodyBytes, String secretPlaintext) {
    if (deliveryId == null) {
      throw new IllegalArgumentException("deliveryId must not be null");
    }
    if (bodyBytes == null) {
      throw new IllegalArgumentException("bodyBytes must not be null");
    }
    if (secretPlaintext == null || secretPlaintext.isBlank()) {
      throw new IllegalArgumentException("secretPlaintext must not be blank");
    }

    SecretKeySpec key = decodeKey(secretPlaintext);

    Mac mac = macThreadLocal.get();
    mac.reset();
    try {
      mac.init(key);
    } catch (InvalidKeyException e) {
      throw new IllegalStateException("Failed to initialize HMAC-SHA256", e);
    }

    byte[] deliveryIdBytes = deliveryId.toString().getBytes(StandardCharsets.UTF_8);
    byte[] timestampBytes = Long.toString(timestampSeconds).getBytes(StandardCharsets.UTF_8);

    mac.update(deliveryIdBytes);
    mac.update(DOT);
    mac.update(timestampBytes);
    mac.update(DOT);
    mac.update(bodyBytes);
    byte[] signature = mac.doFinal();

    return SIGNATURE_PREFIX + Base64.getEncoder().encodeToString(signature);
  }

  private static SecretKeySpec decodeKey(String secretPlaintext) {
    String keyMaterial = secretPlaintext;
    if (keyMaterial.startsWith(SECRET_PREFIX)) {
      keyMaterial = keyMaterial.substring(SECRET_PREFIX.length());
    }
    boolean hasUrlSafeCharacters = keyMaterial.indexOf('-') >= 0 || keyMaterial.indexOf('_') >= 0;
    boolean hasStandardOnlyCharacters =
        keyMaterial.indexOf('+') >= 0 || keyMaterial.indexOf('/') >= 0;
    if (hasUrlSafeCharacters && hasStandardOnlyCharacters) {
      throw new IllegalArgumentException("Signing secret mixes base64 alphabets");
    }
    Base64.Decoder decoder = hasUrlSafeCharacters ? Base64.getUrlDecoder() : Base64.getDecoder();
    byte[] key;
    try {
      key = decoder.decode(keyMaterial);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "Signing secret must be base64-encoded (standard or URL-safe alphabet)", e);
    }
    try {
      if (key.length != KEY_SIZE_BYTES) {
        throw new IllegalArgumentException("Signing key must decode to exactly 32 bytes");
      }
      // SecretKeySpec keeps its own copy of the key bytes.
      return new SecretKeySpec(key, HMAC_ALGORITHM);
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }
}
