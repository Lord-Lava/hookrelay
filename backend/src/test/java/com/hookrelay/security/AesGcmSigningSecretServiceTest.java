package com.hookrelay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.signing.HmacSha256WebhookSigner;
import com.hookrelay.delivery.signing.WebhookSigner;
import com.hookrelay.security.SigningSecretService.EncryptedSecret;
import com.hookrelay.security.SigningSecretService.SecretBinding;
import com.hookrelay.testsupport.crypto.LegacyFormatCipher;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.InitializingBean;

class AesGcmSigningSecretServiceTest {

  private static final String TEST_KEY_BASE64 =
      Base64.getEncoder()
          .encodeToString(
              new byte[] {
                0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f, 0x10,
                0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18,
                0x19, 0x1a, 0x1b, 0x1c, 0x1d, 0x1e, 0x1f, 0x20
              });

  /** {@code whsec_} material: standard alphabet, 43 data characters and one padding character. */
  private static final String STANDARD_SECRET_MATERIAL = "^[A-Za-z0-9+/]{43}=$";

  /**
   * About one generated secret in four has no {@code +} or {@code /}; 64 samples make a sample
   * without either character practically impossible (about 1e-38).
   */
  private static final int GENERATED_SECRET_SAMPLES = 64;

  /**
   * Fixed binding of the AAD known-answer test. The project id's first byte is 0x8f, so its most
   * significant 64 bits are negative as a Java long and a sign-handling mistake changes the bytes.
   */
  private static final UUID KNOWN_PROJECT_ID =
      UUID.fromString("8f0c6a52-3b1d-4e7a-9c25-d4e3f2a1b0c9");

  private static final UUID KNOWN_ENDPOINT_ID =
      UUID.fromString("01234567-89ab-4cde-8f01-23456789abcd");

  /**
   * The 66-byte format-2 AAD of the known binding, generated once outside Java with
   *
   * <pre>
   * printf '%s' 'hookrelay.endpoint.signing-secret' | xxd -p   # 33-byte label
   * printf '02'                                                 # format byte
   * printf '%s' 8f0c6a52-3b1d-4e7a-9c25-d4e3f2a1b0c9 | tr -d -  # project id
   * printf '%s' 01234567-89ab-4cde-8f01-23456789abcd | tr -d -  # endpoint id
   * </pre>
   */
  private static final String KNOWN_AAD_HEX =
      "686f6f6b72656c61792e656e64706f696e742e7369676e696e672d736563726574"
          + "02"
          + "8f0c6a523b1d4e7a9c25d4e3f2a1b0c9"
          + "0123456789ab4cde8f0123456789abcd";

  private static final UUID PROJECT_A = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
  private static final UUID PROJECT_B = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
  private static final UUID ENDPOINT_A = UUID.fromString("aaaaaaaa-1111-4111-8111-000000000001");
  private static final UUID ENDPOINT_B = UUID.fromString("bbbbbbbb-1111-4111-8111-000000000002");
  private static final SecretBinding BINDING_A = new SecretBinding(PROJECT_A, ENDPOINT_A);

  private SigningSecretService service;

  @BeforeEach
  void setUp() throws Exception {
    service = new AesGcmSigningSecretService(TEST_KEY_BASE64, "v1");
    ((InitializingBean) service).afterPropertiesSet();
  }

  private SigningSecretService newService(String keyBase64) {
    return new AesGcmSigningSecretService(keyBase64, "v1");
  }

  // ==================== SECRET GENERATION TESTS ====================

  @Test
  void givenSigningService_whenGeneratingSecret_thenHasWhsecPrefix() {
    String secret = service.generateSecret();
    assertThat(secret).startsWith("whsec_");
  }

  @Test
  void givenSigningService_whenGeneratingSecret_thenIsStandardBase64WithPaddingDecodingTo32Bytes() {
    // Given
    SigningSecretService generator = service;

    // When
    String secret = generator.generateSecret();

    // Then
    String material = secret.substring("whsec_".length());
    assertThat(material).hasSize(44).endsWith("=").matches(STANDARD_SECRET_MATERIAL);
    assertThat(Base64.getDecoder().decode(material)).hasSize(32);
  }

  /**
   * Standard Webhooks libraries strip {@code whsec_} and decode the rest with the standard base64
   * alphabet only. Every generated secret must verify that way, including those whose encoding
   * contains {@code +} or {@code /} (the characters that differ from the URL-safe alphabet).
   */
  @Test
  void
      givenGeneratedSecret_whenSignedWithProductionSigner_thenSignatureVerifiableByIndependentHmac()
          throws GeneralSecurityException {
    // Given
    WebhookSigner signer = new HmacSha256WebhookSigner();
    UUID deliveryId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    long timestamp = 1735689600L;
    byte[] body = "{\"eventType\":\"test.created\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
    boolean sawAlphabetSpecificCharacter = false;

    for (int i = 0; i < GENERATED_SECRET_SAMPLES; i++) {
      String secret = service.generateSecret();
      String material = secret.substring("whsec_".length());
      sawAlphabetSpecificCharacter |= material.indexOf('+') >= 0 || material.indexOf('/') >= 0;

      // When
      String signature = signer.sign(deliveryId, timestamp, body, secret);

      // Then
      assertThat(signature).isEqualTo(independentSignature(material, deliveryId, timestamp, body));
    }
    assertThat(sawAlphabetSpecificCharacter)
        .as("the sample contains secrets with '+' or '/'")
        .isTrue();
  }

  private static String independentSignature(
      String material, UUID deliveryId, long timestamp, byte[] body)
      throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(Base64.getDecoder().decode(material), "HmacSHA256"));
    mac.update((deliveryId + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
    return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
  }

  @Test
  void givenSigningService_whenGeneratingTwoSecrets_thenProducesUniqueValues() {
    String secret1 = service.generateSecret();
    String secret2 = service.generateSecret();
    assertThat(secret1).isNotEqualTo(secret2);
  }

  // ==================== ENCRYPTION TESTS ====================

  @Test
  void givenPlaintext_whenEncryptThenDecrypt_thenReturnsOriginalPlaintext() {
    String plaintext = "whsec_test_secret_plaintext_value";
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);

    assertThat(encrypted.ciphertext()).isNotBlank();
    assertThat(encrypted.nonce()).isNotNull();
    assertThat(encrypted.nonce()).hasSize(12);
    assertThat(encrypted.keyVersion()).isEqualTo("v1");

    String decrypted = service.decrypt(encrypted, BINDING_A);
    assertThat(decrypted).isEqualTo(plaintext);
  }

  @Test
  void givenSamePlaintext_whenEncryptingTwice_thenProducesUniqueNonces() {
    String plaintext = "whsec_same_plaintext_twice";
    EncryptedSecret e1 = service.encrypt(plaintext, BINDING_A);
    EncryptedSecret e2 = service.encrypt(plaintext, BINDING_A);

    assertThat(e1.nonce()).isNotEqualTo(e2.nonce());
    assertThat(e1.ciphertext()).isNotEqualTo(e2.ciphertext());
  }

  @Test
  void givenTamperedCiphertext_whenDecrypting_thenFails() {
    String plaintext = "whsec_tamper_me";
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);

    byte[] ciphertextBytes = Base64.getDecoder().decode(encrypted.ciphertext());
    ciphertextBytes[0] ^= 0x01;
    String tamperedCiphertext = Base64.getEncoder().encodeToString(ciphertextBytes);
    EncryptedSecret tampered =
        new EncryptedSecret(
            tamperedCiphertext, encrypted.nonce(), encrypted.keyVersion(), encrypted.format());

    assertThatThrownBy(() -> service.decrypt(tampered, BINDING_A))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenTamperedNonce_whenDecrypting_thenFails() {
    String plaintext = "whsec_tamper_nonce";
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);

    byte[] tamperedNonce = encrypted.nonce().clone();
    tamperedNonce[0] ^= 0x01;
    EncryptedSecret tampered =
        new EncryptedSecret(
            encrypted.ciphertext(), tamperedNonce, encrypted.keyVersion(), encrypted.format());

    assertThatThrownBy(() -> service.decrypt(tampered, BINDING_A))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenWrongKey_whenDecrypting_thenFails() throws Exception {
    String plaintext = "whsec_wrong_key_test";
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);

    byte[] differentKey = new byte[32];
    for (int i = 0; i < 32; i++) {
      differentKey[i] = (byte) (0xFF);
    }
    String differentKeyBase64 = Base64.getEncoder().encodeToString(differentKey);
    SigningSecretService otherService = newService(differentKeyBase64);
    ((InitializingBean) otherService).afterPropertiesSet();

    assertThatThrownBy(() -> otherService.decrypt(encrypted, BINDING_A))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void givenUnsupportedKeyVersion_whenDecrypting_thenFails() {
    String plaintext = "whsec_version_test";
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);
    EncryptedSecret relabelled =
        new EncryptedSecret(encrypted.ciphertext(), encrypted.nonce(), "v2", encrypted.format());

    assertThatThrownBy(() -> service.decrypt(relabelled, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unsupported key version");
  }

  /**
   * V6 allows a disabled endpoint row with a nonce but no key version. Decrypting it fails like any
   * other unknown key version, never with a NullPointerException from the keyring lookup.
   */
  @ParameterizedTest
  @ValueSource(ints = {SigningSecretService.FORMAT_UNBOUND, SigningSecretService.FORMAT_BOUND})
  void givenMissingKeyVersion_whenDecrypting_thenFailsAsUnsupportedKeyVersion(int format) {
    // Given
    EncryptedSecret encrypted = service.encrypt("whsec_missing_key_version", BINDING_A);
    EncryptedSecret unlabelled =
        new EncryptedSecret(encrypted.ciphertext(), encrypted.nonce(), null, format);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(unlabelled, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Unsupported key version: null");
  }

  @Test
  void givenMissingEncryptionKey_whenServiceInitialized_thenReportsNotConfigured()
      throws Exception {
    SigningSecretService service = new AesGcmSigningSecretService("", "v1");
    ((InitializingBean) service).afterPropertiesSet();
    // Service initializes but reports not configured
    assertThat(service.isConfigured()).isFalse();
    // Cannot encrypt/decrypt without a valid key
    assertThatThrownBy(() -> service.encrypt("whsec_test", BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not configured");
    assertThatThrownBy(() ->
            service.decrypt(
                new EncryptedSecret("whsec_ciphertext", new byte[12], "v1", 2), BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not configured");
  }

  @Test
  void givenInvalidBase64Key_whenInitializing_thenFails() {
    SigningSecretService service = new AesGcmSigningSecretService("not-valid-base64!!!", "v1");
    assertThatThrownBy(InitializingBean.class.cast(service)::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("base64-encoded");
  }

  @Test
  void givenWrongKeySize_whenInitializing_thenFails() {
    byte[] shortKey = new byte[16];
    String shortKeyBase64 = Base64.getEncoder().encodeToString(shortKey);
    SigningSecretService service = new AesGcmSigningSecretService(shortKeyBase64, "v1");
    assertThatThrownBy(InitializingBean.class.cast(service)::afterPropertiesSet)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("exactly 32 bytes");
  }

  @Test
  void givenBlankPlaintext_whenEncrypting_thenThrows() {
    assertThatThrownBy(() -> service.encrypt("", BINDING_A))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.encrypt("   ", BINDING_A))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenBlankCiphertext_whenDecrypting_thenThrows() {
    assertThatThrownBy(
            () -> service.decrypt(new EncryptedSecret("", new byte[12], "v1", 2), BINDING_A))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenEmptyNonce_whenDecrypting_thenThrows() {
    assertThatThrownBy(() ->
            service.decrypt(
                new EncryptedSecret("whsec_ciphertext", new byte[0], "v1", 2), BINDING_A))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void givenOldKeyVersion_whenDecryptingAfterRotation_thenReturnsOriginalPlaintext()
      throws Exception {
    var old = service.encrypt("whsec_retained", BINDING_A);
    String newKey = Base64.getEncoder().encodeToString(new byte[32]);
    var rotated =
        new AesGcmSigningSecretService(
            new SigningProperties(newKey, "v2", Map.of("v1", TEST_KEY_BASE64)));
    rotated.afterPropertiesSet();
    assertThat(rotated.decrypt(old, BINDING_A)).isEqualTo("whsec_retained");
    var current = rotated.encrypt("whsec_current", BINDING_A);
    assertThat(current.keyVersion()).isEqualTo("v2");
    assertThat(rotated.decrypt(current, BINDING_A)).isEqualTo("whsec_current");
  }

  // ==================== FORMAT AND BINDING TESTS ====================

  @Test
  void givenEncrypt_whenInspected_thenFormatIsTwoAndKeyVersionCurrent() {
    // Given
    String plaintext = "whsec_format_inspection";

    // When
    EncryptedSecret encrypted = service.encrypt(plaintext, BINDING_A);

    // Then
    assertThat(encrypted.format()).isEqualTo(SigningSecretService.FORMAT_BOUND).isEqualTo(2);
    assertThat(encrypted.keyVersion()).isEqualTo(service.currentKeyVersion()).isEqualTo("v1");
    assertThat(service.currentFormat()).isEqualTo(2);
  }

  @Test
  void givenKnownBinding_whenAadComputed_thenMatchesPinnedHex() {
    // Given
    SecretBinding binding = new SecretBinding(KNOWN_PROJECT_ID, KNOWN_ENDPOINT_ID);

    // When
    byte[] aad = AesGcmSigningSecretService.additionalData(binding);

    // Then
    assertThat(KNOWN_AAD_HEX).hasSize(132);
    assertThat(aad).hasSize(66);
    assertThat(HexFormat.of().formatHex(aad)).isEqualTo(KNOWN_AAD_HEX);
  }

  /**
   * Ties the encryption path to the pinned bytes: a plain JCE decryption that supplies exactly the
   * pinned AAD recovers the plaintext, and the same decryption without AAD fails the tag check.
   */
  @Test
  void givenFormatTwoCiphertext_whenDecryptedIndependentlyWithPinnedAad_thenReturnsPlaintext()
      throws GeneralSecurityException {
    // Given
    SecretBinding binding = new SecretBinding(KNOWN_PROJECT_ID, KNOWN_ENDPOINT_ID);
    EncryptedSecret encrypted = service.encrypt("whsec_independent_aad_check", binding);
    byte[] ciphertext = Base64.getDecoder().decode(encrypted.ciphertext());

    // When
    Cipher withPinnedAad = independentDecryptCipher(encrypted.nonce());
    withPinnedAad.updateAAD(HexFormat.of().parseHex(KNOWN_AAD_HEX));
    byte[] plaintext = withPinnedAad.doFinal(ciphertext);

    // Then
    assertThat(new String(plaintext, StandardCharsets.UTF_8))
        .isEqualTo("whsec_independent_aad_check");
    Cipher withoutAad = independentDecryptCipher(encrypted.nonce());
    assertThatThrownBy(() -> withoutAad.doFinal(ciphertext))
        .isInstanceOf(AEADBadTagException.class);
  }

  /**
   * A known answer computed once with plain JCE, not with the service: AES-256-GCM, the key bytes
   * 0x01 to 0x20 ({@link #TEST_KEY_BASE64}), the nonce 0xa0 to 0xab, {@link #KNOWN_AAD_HEX} and the
   * plaintext {@code whsec_pinned_known_answer_vector}. It pins that the keyring extraction of the
   * email plan (docs/EMAIL_PLAN.md Section 9.1) left the stored format readable.
   */
  @Test
  void givenPinnedVectors_whenDecryptedAfterKeyringExtraction_thenPlaintextUnchanged() {
    // Given
    byte[] nonce = new byte[12];
    for (int i = 0; i < nonce.length; i++) {
      nonce[i] = (byte) (0xa0 + i);
    }
    String ciphertext =
        Base64.getEncoder()
            .encodeToString(
                HexFormat.of()
                    .parseHex(
                        "ceb94e039eea2a6d1160c70faeee4eeb20b9ef78361b17e15504a398313ab747"
                            + "28924e590dfdf19bbb297e45518a61e1"));
    EncryptedSecret stored =
        new EncryptedSecret(ciphertext, nonce, "v1", SigningSecretService.FORMAT_BOUND);

    // When
    String plaintext =
        service.decrypt(stored, new SecretBinding(KNOWN_PROJECT_ID, KNOWN_ENDPOINT_ID));

    // Then
    assertThat(plaintext).isEqualTo("whsec_pinned_known_answer_vector");
  }

  @Test
  void givenFormatTwoCiphertextOfEndpointA_whenDecryptedWithEndpointBBinding_thenFails() {
    // Given
    EncryptedSecret ofEndpointA = service.encrypt("whsec_endpoint_a", BINDING_A);
    SecretBinding endpointB = new SecretBinding(PROJECT_A, ENDPOINT_B);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(ofEndpointA, endpointB))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Failed to decrypt signing secret")
        .hasCauseInstanceOf(AEADBadTagException.class);
  }

  @Test
  void givenFormatTwoCiphertext_whenDecryptedWithOtherProjectBinding_thenFails() {
    // Given
    EncryptedSecret ofProjectA = service.encrypt("whsec_project_a", BINDING_A);
    SecretBinding sameEndpointOtherProject = new SecretBinding(PROJECT_B, ENDPOINT_A);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(ofProjectA, sameEndpointOtherProject))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(AEADBadTagException.class);
  }

  /**
   * Documents the legacy weakness that format 2 removes: a format-1 ciphertext authenticates no row
   * identity, so it decrypts under every binding until the re-encryption job migrates it.
   */
  @Test
  void givenLegacyFormatOneCiphertext_whenDecryptedWithAnyBinding_thenReturnsPlaintext() {
    // Given
    EncryptedSecret legacy = LegacyFormatCipher.encrypt(TEST_KEY_BASE64, "v1", "whsec_legacy");

    // When
    String forA = service.decrypt(legacy, BINDING_A);
    String forOther = service.decrypt(legacy, new SecretBinding(PROJECT_B, ENDPOINT_B));

    // Then
    assertThat(legacy.format()).isEqualTo(SigningSecretService.FORMAT_UNBOUND);
    assertThat(forA).isEqualTo("whsec_legacy");
    assertThat(forOther).isEqualTo("whsec_legacy");
  }

  /** A database writer cannot strip the binding by relabelling a format-2 row as format 1. */
  @Test
  void givenFormatTwoCiphertextRelabelledAsFormatOne_whenDecrypt_thenFails() {
    // Given
    EncryptedSecret bound = service.encrypt("whsec_downgrade", BINDING_A);
    EncryptedSecret relabelled =
        new EncryptedSecret(bound.ciphertext(), bound.nonce(), bound.keyVersion(), 1);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(relabelled, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(AEADBadTagException.class);
  }

  @Test
  void givenLegacyCiphertextRelabelledAsFormatTwo_whenDecrypt_thenFails() {
    // Given
    EncryptedSecret legacy = LegacyFormatCipher.encrypt(TEST_KEY_BASE64, "v1", "whsec_relabel");
    EncryptedSecret relabelled =
        new EncryptedSecret(legacy.ciphertext(), legacy.nonce(), legacy.keyVersion(), 2);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(relabelled, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(AEADBadTagException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 3, -1, 255})
  void givenUnsupportedFormat_whenDecrypt_thenFails(int format) {
    // Given
    EncryptedSecret encrypted = service.encrypt("whsec_unsupported_format", BINDING_A);
    EncryptedSecret unknown =
        new EncryptedSecret(encrypted.ciphertext(), encrypted.nonce(), "v1", format);

    // When / Then
    assertThatThrownBy(() -> service.decrypt(unknown, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Unsupported ciphertext format");
  }

  /** Flips one bit at the start, in the middle and in the last byte (the GCM tag). */
  @ParameterizedTest
  @ValueSource(strings = {"first", "middle", "last"})
  void givenTamperedCiphertextFormatTwo_whenDecrypt_thenFails(String position) {
    // Given
    EncryptedSecret encrypted = service.encrypt("whsec_tampered_format_two", BINDING_A);
    byte[] bytes = Base64.getDecoder().decode(encrypted.ciphertext());
    int index =
        switch (position) {
          case "first" -> 0;
          case "middle" -> bytes.length / 2;
          default -> bytes.length - 1;
        };
    bytes[index] ^= 0x01;
    EncryptedSecret tampered =
        new EncryptedSecret(
            Base64.getEncoder().encodeToString(bytes),
            encrypted.nonce(),
            encrypted.keyVersion(),
            encrypted.format());

    // When / Then
    assertThat(encrypted.format()).isEqualTo(2);
    assertThatThrownBy(() -> service.decrypt(tampered, BINDING_A))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(AEADBadTagException.class);
  }

  @Test
  void givenNullBinding_whenEncryptOrDecrypt_thenRejects() {
    // Given
    EncryptedSecret encrypted = service.encrypt("whsec_null_binding", BINDING_A);

    // When / Then
    assertThatThrownBy(() -> service.encrypt("whsec_null_binding", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.decrypt(encrypted, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SecretBinding(null, ENDPOINT_A))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  void givenEncryptedSecret_whenToString_thenOmitsCiphertextAndNonce() {
    // Given
    EncryptedSecret encrypted = service.encrypt("whsec_to_string", BINDING_A);

    // When
    String text = encrypted.toString();

    // Then
    assertThat(text).isEqualTo("EncryptedSecret[keyVersion=v1, format=2]");
    assertThat(text).doesNotContain(encrypted.ciphertext());
  }

  private static Cipher independentDecryptCipher(byte[] nonce) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(Base64.getDecoder().decode(TEST_KEY_BASE64), "AES"),
        new GCMParameterSpec(128, nonce));
    return cipher;
  }
}
