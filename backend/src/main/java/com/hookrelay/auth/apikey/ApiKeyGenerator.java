package com.hookrelay.auth.apikey;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.auth.ApiKeyFormat;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

/**
 * New project API keys for the console ({@code docs/AUTH_PLAN.md} step A.5, H.2): {@value
 * ApiKeyFormat#LIVE_PREFIX}, a prefix of {@value #PREFIX_LENGTH} characters drawn uniformly from
 * {@code [A-Za-z0-9]}, an underscore and the unpadded base64url form of {@value #SECRET_BYTES}
 * random bytes ({@value #SECRET_LENGTH} characters, 256 bits). Every key matches {@link
 * ApiKeyFormat#KEY_PATTERN}, so it authenticates exactly like an operator-created key; only its
 * {@link ApiKeyAuthService#sha256} is stored.
 *
 * <p>One {@link SecureRandom} per generator, from {@code new SecureRandom()}: the platform's
 * default CSPRNG, which never blocks. {@code SecureRandom.getInstanceStrong()} is deliberately not
 * used, because it may block on entropy. The prefix is drawn by rejection sampling: a random byte
 * below {@value #ACCEPTED_BYTES} (the largest multiple of 62 that fits a byte) selects {@code
 * ALPHABET[b % 62]}, any other byte is discarded, so every character is equally likely.
 */
public class ApiKeyGenerator {

  /** Characters of a generated prefix. */
  public static final int PREFIX_LENGTH = 12;

  /** Random bytes of the secret. */
  public static final int SECRET_BYTES = 32;

  /** Characters of the encoded secret: unpadded base64url of {@value #SECRET_BYTES} bytes. */
  public static final int SECRET_LENGTH = 43;

  private static final String ALPHABET =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

  /** Bytes below this value are used for the prefix: 4 × 62 = 248. */
  static final int ACCEPTED_BYTES = 256 - 256 % ALPHABET.length();

  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

  private final SecureRandom random;

  /** Keys from the platform's default {@link SecureRandom}. */
  public ApiKeyGenerator() {
    this(new SecureRandom());
  }

  /** Keys from {@code random} (tests pass a deterministic source). */
  ApiKeyGenerator(SecureRandom random) {
    this.random = Objects.requireNonNull(random, "random");
  }

  /**
   * A new key.
   *
   * @throws IllegalStateException if the key does not match {@link ApiKeyFormat#KEY_PATTERN}, which
   *     would be a defect of this class
   */
  public GeneratedApiKey generate() {
    String prefix = prefix();
    byte[] secret = new byte[SECRET_BYTES];
    random.nextBytes(secret);
    String rawKey = ApiKeyFormat.LIVE_PREFIX + prefix + "_" + ENCODER.encodeToString(secret);
    if (!ApiKeyFormat.KEY_PATTERN.matcher(rawKey).matches()) {
      throw new IllegalStateException("A generated API key does not have the API key format");
    }
    return new GeneratedApiKey(prefix, rawKey, ApiKeyAuthService.sha256(rawKey));
  }

  private String prefix() {
    StringBuilder prefix = new StringBuilder(PREFIX_LENGTH);
    byte[] batch = new byte[PREFIX_LENGTH * 2];
    while (prefix.length() < PREFIX_LENGTH) {
      random.nextBytes(batch);
      for (byte value : batch) {
        int unsigned = Byte.toUnsignedInt(value);
        if (unsigned < ACCEPTED_BYTES && prefix.length() < PREFIX_LENGTH) {
          prefix.append(ALPHABET.charAt(unsigned % ALPHABET.length()));
        }
      }
    }
    return prefix.toString();
  }

  /**
   * A generated key. {@link #toString()} never shows the key or its hash.
   *
   * @param prefix the public prefix ({@code api_keys.key_prefix}, the lookup value)
   * @param rawKey the whole key, returned once to the caller and never stored or logged
   * @param hash the lowercase hex SHA-256 of the whole key ({@code api_keys.key_hash})
   */
  public record GeneratedApiKey(String prefix, String rawKey, String hash) {

    public GeneratedApiKey {
      Objects.requireNonNull(prefix, "prefix");
      Objects.requireNonNull(rawKey, "rawKey");
      Objects.requireNonNull(hash, "hash");
    }

    @Override
    public String toString() {
      return "GeneratedApiKey[prefix=" + prefix + ", rawKey=<redacted>, hash=<redacted>]";
    }
  }
}
