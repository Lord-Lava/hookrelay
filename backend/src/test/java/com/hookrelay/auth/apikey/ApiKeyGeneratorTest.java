package com.hookrelay.auth.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.hookrelay.auth.ApiKeyFormat;
import com.hookrelay.auth.apikey.ApiKeyGenerator.GeneratedApiKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link ApiKeyGenerator} ({@code docs/AUTH_PLAN.md} step A.5, H.2 and J). The
 * key form is restated here from the plan text, independently of the production constants: {@code
 * hr_live_}, 12 characters from {@code [A-Za-z0-9]}, an underscore and the unpadded base64url form
 * of 32 random bytes (43 characters); the hash is the lowercase hex SHA-256 of the whole key. Tests
 * follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ApiKeyGeneratorTest {

  /** H.2: "hr_live_<prefix>_<secret>", prefix 12 alphanumeric, secret 43 base64url. */
  private static final Pattern PLAN_KEY =
      Pattern.compile("hr_live_([A-Za-z0-9]{12})_([A-Za-z0-9_-]{43})");

  private static final String ALPHABET =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

  @Mock private SecureRandom random;

  // ==================== FORMAT TESTS ====================

  @Test
  void givenGeneratedKey_whenMatchedAgainstAuthPattern_thenMatches() {
    // Given
    ApiKeyGenerator generator = new ApiKeyGenerator();

    // When
    GeneratedApiKey key = generator.generate();

    // Then: the authentication's pattern and the plan's form both accept it, with its prefix
    var auth = ApiKeyFormat.KEY_PATTERN.matcher(key.rawKey());
    assertThat(auth.matches()).as(key.rawKey()).isTrue();
    assertThat(auth.group(1)).isEqualTo(key.prefix());
    var plan = PLAN_KEY.matcher(key.rawKey());
    assertThat(plan.matches()).isTrue();
    assertThat(plan.group(1)).isEqualTo(key.prefix());
    assertThat(key.rawKey()).hasSize(64);
  }

  @Test
  void givenGeneratedPrefix_whenInspected_thenOnlyAlphanumericOfLength12() {
    // Given
    ApiKeyGenerator generator = new ApiKeyGenerator();

    // When / Then: every prefix of many keys
    for (int index = 0; index < 1000; index++) {
      String prefix = generator.generate().prefix();
      assertThat(prefix).hasSize(12).matches("[A-Za-z0-9]{12}");
    }
  }

  @Test
  void givenTenThousandKeys_whenGenerated_thenPrefixesAndSecretsDistinct() {
    // Given
    ApiKeyGenerator generator = new ApiKeyGenerator();
    Set<String> prefixes = new HashSet<>();
    Set<String> secrets = new HashSet<>();
    Set<String> hashes = new HashSet<>();

    // When
    for (int index = 0; index < 10_000; index++) {
      GeneratedApiKey key = generator.generate();
      var parts = PLAN_KEY.matcher(key.rawKey());
      assertThat(parts.matches()).isTrue();
      prefixes.add(parts.group(1));
      secrets.add(parts.group(2));
      hashes.add(key.hash());
    }

    // Then: 62^12 prefixes and 2^256 secrets make a repeat in 10,000 draws a defect, not luck
    assertThat(prefixes).hasSize(10_000);
    assertThat(secrets).hasSize(10_000);
    assertThat(hashes).hasSize(10_000);
  }

  // ==================== RANDOMNESS AND HASH TESTS ====================

  @Test
  void givenKnownRandomBytes_whenGenerated_thenPrefixByRejectionSamplingAndSecretIsTheirBase64Url()
      throws Exception {
    // Given: the first prefix batch holds only rejected bytes (248 and above), the second the
    // accepted values 0, 61, 62, 123, 124, 185, 186, 247 and then 0 to 3; the secret is 32 known
    // bytes
    byte[] rejected = new byte[24];
    for (int index = 0; index < rejected.length; index++) {
      rejected[index] = (byte) (248 + index % 8);
    }
    byte[] accepted = new byte[24];
    int[] values = {0, 61, 62, 123, 124, 185, 186, 247, 0, 1, 2, 3};
    for (int index = 0; index < values.length; index++) {
      accepted[index] = (byte) values[index];
    }
    byte[] secret = new byte[32];
    IntStream.range(0, secret.length).forEach(index -> secret[index] = (byte) (index * 9 + 5));
    Deque<byte[]> draws = new ArrayDeque<>();
    draws.add(rejected);
    draws.add(accepted);
    draws.add(secret);
    doAnswer(
            invocation -> {
              byte[] buffer = invocation.getArgument(0);
              byte[] next = draws.removeFirst();
              System.arraycopy(next, 0, buffer, 0, buffer.length);
              return null;
            })
        .when(random)
        .nextBytes(any(byte[].class));

    // When
    GeneratedApiKey key = new ApiKeyGenerator(random).generate();

    // Then: bytes from 248 up are discarded; byte b selects ALPHABET[b mod 62], each character
    // having exactly four of the 248 accepted bytes
    StringBuilder expectedPrefix = new StringBuilder();
    for (int value : values) {
      expectedPrefix.append(ALPHABET.charAt(value % 62));
    }
    assertThat(key.prefix()).isEqualTo(expectedPrefix.toString()).isEqualTo("A9A9A9A9ABCD");
    String expectedSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    assertThat(expectedSecret).hasSize(43);
    assertThat(key.rawKey()).isEqualTo("hr_live_" + expectedPrefix + "_" + expectedSecret);
    // Then: the stored hash is the lowercase hex SHA-256 of the whole key, computed here
    String hash =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(key.rawKey().getBytes(StandardCharsets.UTF_8)));
    assertThat(key.hash()).isEqualTo(hash).matches("[0-9a-f]{64}");
    assertThat(draws).isEmpty();
  }

  @Test
  void givenGeneratedKey_whenPrinted_thenNeitherKeyNorHashShown() {
    // Given
    GeneratedApiKey key = new ApiKeyGenerator().generate();

    // When
    String printed = key.toString();

    // Then: only the public prefix is shown
    assertThat(printed)
        .contains(key.prefix())
        .doesNotContain(key.rawKey())
        .doesNotContain(key.rawKey().substring(21))
        .doesNotContain(key.hash());
  }
}
