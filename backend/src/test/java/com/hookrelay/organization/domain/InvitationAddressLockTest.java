package com.hookrelay.organization.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link InvitationAddressLock} ({@code docs/AUTH_PLAN.md} step A.4, H.1
 * "Address serialization"). The expected keys are the first eight bytes, big-endian, of SHA-256
 * digests computed outside Java, as a signed 64-bit value: step A.7's account deletion must derive
 * the same key for the same normalized address. Tests follow BDD naming convention:
 * givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class InvitationAddressLockTest {

  // ==================== KEY DERIVATION TESTS ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    // SHA-256("abc") = ba7816bf8f01cfea...: 0xba7816bf8f01cfea as a signed long
    "abc, -5010229573455851542",
    // SHA-256("invitee@example.com") = edae53d24792c2c2...
    "invitee@example.com, -1320025478163938622"
  })
  void givenNormalizedEmail_whenKeyDerived_thenFirstEightDigestBytesBigEndian(
      String normalizedEmail, long expected) {
    // When
    long key = InvitationAddressLock.key(normalizedEmail);

    // Then
    assertThat(key).isEqualTo(expected);
  }

  @Test
  void givenAddressesOfOtherLetterCase_whenKeyDerived_thenKeysDiffer() {
    // Given: the key is derived from the normalized address only; callers lower-case first
    String normalized = "invitee@example.com";

    // When
    long lower = InvitationAddressLock.key(normalized);
    long upper = InvitationAddressLock.key("Invitee@Example.com");

    // Then
    assertThat(upper).isNotEqualTo(lower);
  }
}
