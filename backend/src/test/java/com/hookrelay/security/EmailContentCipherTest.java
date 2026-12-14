package com.hookrelay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.security.EmailContentCipher.EncryptedContent;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests of {@link EmailContentCipher} ({@code docs/EMAIL_PLAN.md} Section 9.1): AES-256-GCM
 * under the master keyring with the additional data {@code hookrelay.notification.email-content} ||
 * 0x01 || message UUID. All keys are synthetic.
 */
class EmailContentCipherTest {

  private static final byte[] KEY_BYTES = sequence(0x01, 32);
  private static final String KEY = Base64.getEncoder().encodeToString(KEY_BYTES);
  private static final String RETIRED_KEY = Base64.getEncoder().encodeToString(sequence(0x41, 32));

  /** Its first byte is 0x8f, so a sign-handling mistake in the most significant bits shows. */
  private static final UUID KNOWN_MESSAGE_ID =
      UUID.fromString("8f0c6a52-3b1d-4e7a-9c25-d4e3f2a1b0c9");

  /**
   * The 53-byte AAD of the known message, generated outside Java with {@code printf '%s'
   * 'hookrelay.notification.email-content' | xxd -p}, the format byte {@code 01} and the UUID's hex
   * digits.
   */
  private static final String KNOWN_AAD_HEX =
      "686f6f6b72656c61792e6e6f74696669636174696f6e2e656d61696c2d636f6e74656e74"
          + "01"
          + "8f0c6a523b1d4e7a9c25d4e3f2a1b0c9";

  /**
   * A known answer computed once with plain JCE (not this class): AES-256-GCM, the key bytes 0x01
   * to 0x20, the nonce 0xb0 to 0xbb, {@link #KNOWN_AAD_HEX} and the plaintext {@code
   * {"kind":"pinned"}}. A change of the format breaks every queued message, so it must be
   * deliberate.
   */
  private static final String KNOWN_CIPHERTEXT_HEX =
      "fbe144bdf28fd0a525dadabe49d9972c7c03e64a37a78ba2f73feef92cab86a864";

  private static final UUID MESSAGE_A = UUID.fromString("aaaaaaaa-2222-4222-8222-000000000001");
  private static final UUID MESSAGE_B = UUID.fromString("bbbbbbbb-2222-4222-8222-000000000002");
  private static final byte[] ENVELOPE =
      "{\"to\":\"invitee@example.com\",\"subject\":\"HookRelay: invited\"}"
          .getBytes(StandardCharsets.UTF_8);

  private final EmailContentCipher cipher = cipher(KEY, "v2", Map.of());

  // ==================== ROUND TRIP TESTS ====================

  @Test
  void givenEnvelope_whenEncryptedAndDecrypted_thenRoundTrips() {
    // When
    EncryptedContent encrypted = cipher.encrypt(MESSAGE_A, ENVELOPE);

    // Then
    assertThat(encrypted.keyVersion()).isEqualTo("v2");
    assertThat(encrypted.nonce()).hasSize(12);
    assertThat(encrypted.ciphertext()).hasSize(ENVELOPE.length + 16);
    assertThat(cipher.decrypt(MESSAGE_A, encrypted)).isEqualTo(ENVELOPE);
  }

  @Test
  void givenSamePlaintext_whenEncryptedTwice_thenNoncesAndCiphertextsDiffer() {
    // When
    EncryptedContent first = cipher.encrypt(MESSAGE_A, ENVELOPE);
    EncryptedContent second = cipher.encrypt(MESSAGE_A, ENVELOPE);

    // Then
    assertThat(first.nonce()).isNotEqualTo(second.nonce());
    assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
  }

  @Test
  void givenPinnedKnownAnswer_whenDecrypted_thenPlaintextRecovered() {
    // Given
    EncryptedContent stored =
        new EncryptedContent(
            HexFormat.of().parseHex(KNOWN_CIPHERTEXT_HEX), sequence(0xb0, 12), "v2");

    // When
    byte[] plaintext = cipher.decrypt(KNOWN_MESSAGE_ID, stored);

    // Then
    assertThat(new String(plaintext, StandardCharsets.UTF_8)).isEqualTo("{\"kind\":\"pinned\"}");
  }

  @Test
  void givenAad_whenBuilt_thenFiftyThreePinnedBytes() {
    // When
    byte[] aad = EmailContentCipher.additionalData(KNOWN_MESSAGE_ID);

    // Then
    assertThat(aad).hasSize(53);
    assertThat(EmailContentCipher.AAD_LENGTH).isEqualTo(53);
    assertThat(HexFormat.of().formatHex(aad)).isEqualTo(KNOWN_AAD_HEX);
  }

  // ==================== BINDING TESTS ====================

  @Test
  void givenCiphertextOfOtherMessage_whenDecrypted_thenTagFails() {
    // Given
    EncryptedContent ofMessageA = cipher.encrypt(MESSAGE_A, ENVELOPE);

    // When & Then
    assertThatThrownBy(() -> cipher.decrypt(MESSAGE_B, ofMessageA))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Failed to decrypt email content");
  }

  @Test
  void givenSigningSecretCiphertext_whenDecryptedAsEmailContent_thenTagFails() {
    // Given: a signing secret encrypted with the same key, for a project and endpoint whose ids
    // put the same 16 bytes after the label as a message id would
    AesGcmSigningSecretService signing = new AesGcmSigningSecretService(KEY, "v2");
    signing.afterPropertiesSet();
    EncryptedSecret secret =
        signing.encrypt("whsec_domain_separation", new SecretBinding(MESSAGE_A, MESSAGE_A));
    EncryptedContent asEmail =
        new EncryptedContent(
            Base64.getDecoder().decode(secret.ciphertext()), secret.nonce(), secret.keyVersion());

    // When & Then
    assertThatThrownBy(() -> cipher.decrypt(MESSAGE_A, asEmail))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Failed to decrypt email content");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ciphertext", "tag", "nonce"})
  void givenTamperedContent_whenDecrypted_thenFails(String position) {
    // Given
    EncryptedContent encrypted = cipher.encrypt(MESSAGE_A, ENVELOPE);
    byte[] ciphertext = encrypted.ciphertext().clone();
    byte[] nonce = encrypted.nonce().clone();
    switch (position) {
      case "ciphertext" -> ciphertext[0] ^= 0x01;
      case "tag" -> ciphertext[ciphertext.length - 1] ^= 0x01;
      default -> nonce[0] ^= 0x01;
    }
    EncryptedContent tampered = new EncryptedContent(ciphertext, nonce, encrypted.keyVersion());

    // When & Then
    assertThatThrownBy(() -> cipher.decrypt(MESSAGE_A, tampered))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Failed to decrypt email content");
  }

  // ==================== KEYRING TESTS ====================

  @Test
  void givenRetiredKeyVersion_whenDecrypted_thenUsesKeyring() {
    // Given: content written under v1, then v1 retired and v2 made current
    EncryptedContent underV1 = cipher(RETIRED_KEY, "v1", Map.of()).encrypt(MESSAGE_A, ENVELOPE);
    EmailContentCipher rotated = cipher(KEY, "v2", Map.of("v1", RETIRED_KEY));

    // When
    byte[] plaintext = rotated.decrypt(MESSAGE_A, underV1);

    // Then
    assertThat(plaintext).isEqualTo(ENVELOPE);
    assertThat(rotated.encrypt(MESSAGE_A, ENVELOPE).keyVersion()).isEqualTo("v2");
  }

  @Test
  void givenRemovedKeyVersion_whenDecrypted_thenFailsWithoutContentInMessage() {
    // Given: written under v1, which the keyring no longer holds
    EncryptedContent underV1 = cipher(RETIRED_KEY, "v1", Map.of()).encrypt(MESSAGE_A, ENVELOPE);

    // When & Then
    assertThatThrownBy(() -> cipher.decrypt(MESSAGE_A, underV1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Unsupported key version of email content");
  }

  @Test
  void givenNoMasterKey_whenEncrypted_thenNotConfiguredAndRefused() {
    // Given
    EmailContentCipher unconfigured = cipher(null, "v1", Map.of());

    // When & Then
    assertThat(unconfigured.isConfigured()).isFalse();
    assertThatThrownBy(() -> unconfigured.encrypt(MESSAGE_A, ENVELOPE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Signing secret encryption is not configured");
  }

  @Test
  void givenWrongNonceLength_whenDecrypted_thenRefused() {
    // Given
    EncryptedContent encrypted = cipher.encrypt(MESSAGE_A, ENVELOPE);
    EncryptedContent shortNonce = new EncryptedContent(encrypted.ciphertext(), new byte[8], "v2");

    // When & Then
    assertThatThrownBy(() -> cipher.decrypt(MESSAGE_A, shortNonce))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Email content nonce must contain 12 bytes");
  }

  @Test
  void givenEncryptedContent_whenToString_thenOnlyKeyVersion() {
    // When
    String text = cipher.encrypt(MESSAGE_A, ENVELOPE).toString();

    // Then
    assertThat(text).isEqualTo("EncryptedContent[keyVersion=v2]");
  }

  // ==================== HELPERS ====================

  private static EmailContentCipher cipher(
      String key, String version, Map<String, String> retired) {
    return new EmailContentCipher(new SigningProperties(key, version, retired));
  }

  private static byte[] sequence(int first, int length) {
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) {
      bytes[i] = (byte) (first + i);
    }
    return bytes;
  }
}
