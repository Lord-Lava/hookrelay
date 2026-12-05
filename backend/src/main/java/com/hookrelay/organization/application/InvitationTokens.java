package com.hookrelay.organization.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Invitation tokens ({@code docs/AUTH_PLAN.md} step A.4, D and I): {@value #PREFIX} followed by the
 * unpadded base64url form of {@value #SECRET_BYTES} bytes from {@link SecureRandom} (256 bits, 43
 * characters). Only {@link #hash} of a token is stored ({@code organization_invitations
 * .token_hash}, unique): the lowercase hex SHA-256 of the whole token, so a token is found by an
 * equality lookup on the hash of a 256-bit secret and the database never holds the token.
 *
 * <p>A token is returned once, in the response that created the invitation, inside the accept
 * link's fragment. It is never logged, stored in plain text or returned by another call.
 */
public class InvitationTokens {

  /** The prefix that marks an invitation token. */
  public static final String PREFIX = "hri_";

  /** Random bytes per token. */
  public static final int SECRET_BYTES = 32;

  /** Characters of the encoded random part: unpadded base64url of {@value #SECRET_BYTES} bytes. */
  public static final int SECRET_LENGTH = 43;

  /** The shape an accepted token must have; anything else is refused before any lookup. */
  public static final Pattern FORMAT =
      Pattern.compile(PREFIX + "[A-Za-z0-9_-]{" + SECRET_LENGTH + "}");

  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

  private final SecureRandom random;

  /** Tokens from the platform's default {@link SecureRandom}. */
  public InvitationTokens() {
    this(new SecureRandom());
  }

  /** Tokens from {@code random} (tests pass a deterministic source). */
  InvitationTokens(SecureRandom random) {
    this.random = Objects.requireNonNull(random, "random");
  }

  /** A new token: {@value #PREFIX} and 43 base64url characters of 32 random bytes. */
  public String generate() {
    byte[] secret = new byte[SECRET_BYTES];
    random.nextBytes(secret);
    return PREFIX + ENCODER.encodeToString(secret);
  }

  /** The stored form of {@code token}: the lowercase hex SHA-256 of its UTF-8 bytes. */
  public static String hash(String token) {
    Objects.requireNonNull(token, "token");
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException missing) {
      throw new IllegalStateException("SHA-256 is not available", missing);
    }
  }
}
