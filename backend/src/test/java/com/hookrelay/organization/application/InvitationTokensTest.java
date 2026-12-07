package com.hookrelay.organization.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link InvitationTokens} ({@code docs/AUTH_PLAN.md} step A.4, D and J). The
 * token shape and the hash are restated here from the plan text, independently of the production
 * constants: {@code hri_} and the unpadded base64url form of 32 random bytes (43 characters), and
 * the lowercase hex SHA-256 of the whole token, checked against digests computed outside Java.
 * Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class InvitationTokensTest {

  /** D: "32 bytes SecureRandom → base64url without padding, 43 characters, prefixed hri_". */
  private static final Pattern PLAN_FORMAT = Pattern.compile("hri_[A-Za-z0-9_-]{43}");

  @Mock private SecureRandom random;

  // ==================== GENERATION TESTS ====================

  @Test
  void givenGeneratedToken_whenInspected_thenMatchesFormatAnd256BitsOfEntropy() {
    // Given: a random source that fills the requested buffer with known bytes
    byte[] secret = new byte[32];
    IntStream.range(0, secret.length).forEach(index -> secret[index] = (byte) (index * 7 + 1));
    doAnswer(
            invocation -> {
              byte[] buffer = invocation.getArgument(0);
              System.arraycopy(secret, 0, buffer, 0, buffer.length);
              return null;
            })
        .when(random)
        .nextBytes(any(byte[].class));

    // When
    String token = new InvitationTokens(random).generate();

    // Then: one draw of 32 bytes (256 bits) from the random source, encoded without padding
    ArgumentCaptor<byte[]> drawn = ArgumentCaptor.forClass(byte[].class);
    verify(random).nextBytes(drawn.capture());
    assertThat(drawn.getValue()).hasSize(32);
    assertThat(token).matches(PLAN_FORMAT).hasSize(47).doesNotContain("=");
    assertThat(Base64.getUrlDecoder().decode(token.substring("hri_".length()))).isEqualTo(secret);
    assertThat(InvitationTokens.FORMAT.matcher(token).matches()).isTrue();
  }

  @Test
  void givenPlatformRandom_whenManyTokensGenerated_thenAllDistinctAndOfTheFormat() {
    // Given
    InvitationTokens tokens = new InvitationTokens();
    Set<String> seen = new HashSet<>();

    // When
    for (int index = 0; index < 1_000; index++) {
      seen.add(tokens.generate());
    }

    // Then: no repeat, and every token decodes to 32 bytes
    assertThat(seen).hasSize(1_000);
    assertThat(seen)
        .allSatisfy(token -> {
          assertThat(token).matches(PLAN_FORMAT);
          assertThat(Base64.getUrlDecoder().decode(token.substring(4))).hasSize(32);
        });
  }

  // ==================== HASH TESTS ====================

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "abc, ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
    "hri_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA,"
        + " c4a85a080e45514431bba44413b2b2ed2ada8748758b085db4f490636062e086"
  })
  void givenToken_whenHashed_thenLowercaseHexSha256(String token, String expected) {
    // When
    String hash = InvitationTokens.hash(token);

    // Then: 64 lowercase hex characters, the digest of the whole token including its prefix
    assertThat(hash).isEqualTo(expected).matches("[a-f0-9]{64}");
  }

  @Test
  void givenTokenWithOtherLetterCase_whenHashed_thenDifferentHash() {
    // Given: base64url is case-sensitive, so a token is never normalized before hashing
    String token = "hri_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    // When
    String upper = InvitationTokens.hash(token);
    String lower = InvitationTokens.hash(token.toLowerCase(Locale.ROOT));

    // Then
    assertThat(lower).isNotEqualTo(upper);
  }
}
