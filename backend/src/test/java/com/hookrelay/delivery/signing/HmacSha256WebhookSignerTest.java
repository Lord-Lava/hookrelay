package com.hookrelay.delivery.signing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link HmacSha256WebhookSigner}.
 *
 * <p>The known-answer vectors pin the canonical string ({@code id.timestamp.body}), the key
 * decoding and the output encoding. They are shared with {@code docs/receiving-webhooks.md} and
 * were re-computed on 2026-11-23 with OpenSSL 3.6.2 (7 Apr 2026) and cross-checked with Python's
 * {@code hmac} module:
 *
 * <pre>
 * $ printf '%s' 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.1735689600.{"eventType":"test.created","data":{}}' \
 *     | openssl dgst -sha256 -mac HMAC \
 *       -macopt hexkey:0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20 \
 *       -binary | openssl base64 -A
 * 16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=
 * </pre>
 *
 * <p>Vector B uses the same command with the documented envelope body and yields {@code
 * 2p98YlZF9tFBn6BvFh/QzxANxb+pXs80YrQfw+U01L0=}. Vector A with key K2 ({@code
 * hexkey:e0e1e2...feff}) yields {@code Gf6U1FvVzbMA7ckOwY1nL5R1N5kZG/MlPrbA1EM8YQE=}.
 */
class HmacSha256WebhookSignerTest {

  /** K1 = bytes 0x01..0x20 as a standard-base64 (padded) secret. */
  private static final String K1_STANDARD_SECRET =
      "whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=";

  /** K2 = bytes 0xe0..0xff; its encoding uses both alphabet-specific characters (62 and 63). */
  private static final String K2_STANDARD_SECRET =
      "whsec_4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8=";

  private static final String K2_LEGACY_URL_SAFE_SECRET =
      "whsec_4OHi4-Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6-_z9_v8";

  /** K2's standard spelling without padding: Java's decoders accept missing padding. */
  private static final String K2_STANDARD_UNPADDED_SECRET =
      "whsec_4OHi4+Tl5ufo6err7O3u7/Dx8vP09fb3+Pn6+/z9/v8";

  private static final String VECTOR_A_SIGNATURE =
      "v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=";
  private static final String VECTOR_B_SIGNATURE =
      "v1,2p98YlZF9tFBn6BvFh/QzxANxb+pXs80YrQfw+U01L0=";
  private static final String VECTOR_A_K2_SIGNATURE =
      "v1,Gf6U1FvVzbMA7ckOwY1nL5R1N5kZG/MlPrbA1EM8YQE=";

  private static final byte[] VECTOR_B_BODY =
      ("{\"eventId\":\"0f8fad5b-d9cb-469f-a165-70867728950e\",\"eventType\":\"order.created\","
              + "\"createdAt\":\"2024-12-31T00:00:00Z\",\"data\":{\"amount\":\"10.00\","
              + "\"currency\":\"EUR\"}}")
          .getBytes(StandardCharsets.UTF_8);

  private static final String TEST_SECRET = "whsec_" + base64Standard(key32Bytes());

  private static byte[] key32Bytes() {
    byte[] bytes = new byte[32];
    for (int i = 0; i < 32; i++) {
      bytes[i] = (byte) (i + 1);
    }
    return bytes;
  }

  private static String base64Standard(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  private final WebhookSigner signer = new HmacSha256WebhookSigner();

  private final UUID deliveryId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
  private final long timestamp = 1735689600L; // 2025-01-01T00:00:00Z
  private final byte[] body =
      "{\"eventType\":\"test.created\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);

  // ==================== KNOWN-ANSWER VECTOR TESTS ====================

  @Test
  void givenStandardWebhooksKnownAnswerVector_whenSigning_thenMatchesOpensslDigest() {
    // Given
    String secret = K1_STANDARD_SECRET;

    // When
    String signature = signer.sign(deliveryId, timestamp, body, secret);

    // Then
    assertThat(signature).isEqualTo(VECTOR_A_SIGNATURE);
  }

  @Test
  void givenDocumentedEnvelopeVector_whenSigning_thenMatchesReceiverDocumentation() {
    // Given
    String secret = K1_STANDARD_SECRET;

    // When
    String signature = signer.sign(deliveryId, timestamp, VECTOR_B_BODY, secret);

    // Then
    assertThat(signature).isEqualTo(VECTOR_B_SIGNATURE);
  }

  // ==================== SECRET DECODING TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {K2_STANDARD_SECRET, K2_LEGACY_URL_SAFE_SECRET, K2_STANDARD_UNPADDED_SECRET})
  void givenLegacyUrlSafeAndStandardSpellingsOfSameKey_whenSigning_thenSignaturesAreIdentical(
      String secret) {
    // Given
    UUID vectorDeliveryId = deliveryId;

    // When
    String signature = signer.sign(vectorDeliveryId, timestamp, body, secret);

    // Then
    assertThat(signature).isEqualTo(VECTOR_A_K2_SIGNATURE);
  }

  @Test
  void givenSecretMixingBase64Alphabets_whenSigning_thenRejected() {
    // Given: K2's standard spelling with its first '+' replaced by the URL-safe '-'
    String mixedSecret = K2_STANDARD_SECRET.replaceFirst("\\+", "-");

    // When / Then
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, body, mixedSecret))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("alphabet");
  }

  @Test
  void givenNonBase64Secret_whenSigning_thenRejectedWithStandardMessage() {
    // Given
    String secret = "whsec_!!!not-base64!!!";

    // When / Then
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, body, secret))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Signing secret must be base64-encoded (standard or URL-safe alphabet)");
  }

  @Test
  void givenSecretDecodingToFourBytes_whenSigning_thenRejectedForKeyLength() {
    // Given
    String shortSecret = "whsec_dGVzdA==";

    // When / Then
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, body, shortSecret))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Signing key must decode to exactly 32 bytes");
  }

  // ==================== SIGNATURE FORMAT AND DETERMINISM TESTS ====================

  @Test
  void givenSecretWithWhsecPrefix_whenSigning_thenProducesValidV1Signature() {
    String signature = signer.sign(deliveryId, timestamp, body, TEST_SECRET);

    assertThat(signature).startsWith("v1,");
    String signatureBase64 = signature.substring("v1,".length());
    byte[] decoded = Base64.getDecoder().decode(signatureBase64);
    assertThat(decoded).hasSize(32); // HMAC-SHA256 produces 32-byte digest
  }

  @Test
  void givenSecretWithoutWhsecPrefix_whenSigning_thenProducesValidV1Signature() {
    String secretWithoutPrefix = TEST_SECRET.substring("whsec_".length());
    String signature = signer.sign(deliveryId, timestamp, body, secretWithoutPrefix);

    assertThat(signature).startsWith("v1,");
    String signatureBase64 = signature.substring("v1,".length());
    byte[] decoded = Base64.getDecoder().decode(signatureBase64);
    assertThat(decoded).hasSize(32);
  }

  @Test
  void givenSameInputs_whenSigningTwice_thenProducesSameSignature() {
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);

    assertThat(sig1).isEqualTo(sig2);
  }

  @Test
  void givenDifferentDeliveryIds_whenSigningSameBody_thenProducesDifferentSignatures() {
    UUID otherId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(otherId, timestamp, body, TEST_SECRET);

    assertThat(sig1).isNotEqualTo(sig2);
  }

  @Test
  void givenDifferentTimestamps_whenSigningSameDelivery_thenProducesDifferentSignatures() {
    long otherTime = timestamp + 3600;
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(deliveryId, otherTime, body, TEST_SECRET);

    assertThat(sig1).isNotEqualTo(sig2);
  }

  @Test
  void givenDifferentBodies_whenSigningSameDelivery_thenProducesDifferentSignatures() {
    byte[] otherBody =
        "{\"eventType\":\"test.other\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(deliveryId, timestamp, otherBody, TEST_SECRET);

    assertThat(sig1).isNotEqualTo(sig2);
  }

  @Test
  void givenDifferentSecrets_whenSigningSameDelivery_thenProducesDifferentSignatures() {
    byte[] otherKeyBytes = new byte[32];
    for (int i = 0; i < 32; i++) {
      otherKeyBytes[i] = (byte) (255 - i);
    }
    String otherSecret = "whsec_" + base64Standard(otherKeyBytes);
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(deliveryId, timestamp, body, otherSecret);

    assertThat(sig1).isNotEqualTo(sig2);
  }

  @Test
  void givenNullDeliveryId_whenSigning_thenThrowsIllegalArgumentException() {
    assertThatThrownBy(() -> signer.sign(null, timestamp, body, TEST_SECRET))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("deliveryId");
  }

  @Test
  void givenNullBody_whenSigning_thenThrowsIllegalArgumentException() {
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, null, TEST_SECRET))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bodyBytes");
  }

  @Test
  void givenNullSecret_whenSigning_thenThrowsIllegalArgumentException() {
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, body, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("secretPlaintext");
  }

  @Test
  void givenBlankSecret_whenSigning_thenThrowsIllegalArgumentException() {
    assertThatThrownBy(() -> signer.sign(deliveryId, timestamp, body, "   "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("secretPlaintext");
  }

  @Test
  void givenValidSignature_whenInspected_thenMatchesV1Base64Format() {
    String signature = signer.sign(deliveryId, timestamp, body, TEST_SECRET);

    assertThat(signature).matches("^v1,[A-Za-z0-9+/=]+$");
  }

  @Test
  void givenSameInputs_whenSigningThreeTimes_thenProducesIdenticalSignatures() {
    String sig1 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig2 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);
    String sig3 = signer.sign(deliveryId, timestamp, body, TEST_SECRET);

    assertThat(sig1).isEqualTo(sig2);
    assertThat(sig2).isEqualTo(sig3);
  }
}
