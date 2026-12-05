package com.hookrelay.auth;

import java.util.regex.Pattern;

/**
 * The form of a project API key (ADR-011; {@code docs/AUTH_PLAN.md} step A.5, H.2), shared by the
 * authentication, the console's key generator and the local development seed: {@value
 * #LIVE_PREFIX}, a prefix of 4 to 16 letters and digits, an underscore, and a secret of 16 to 200
 * characters of {@code A-Za-z0-9_-}. Only the SHA-256 of the whole key is stored ({@code
 * api_keys.key_hash}, {@link ApiKeyAuthService#sha256}); the prefix is stored as given ({@code
 * api_keys.key_prefix}, unique), is not secret and is the lookup key of an authentication.
 */
public final class ApiKeyFormat {

  /** The marker every project API key starts with. */
  public static final String LIVE_PREFIX = "hr_live_";

  /** Longest raw key an authentication looks at; anything longer is refused unread. */
  public static final int MAX_LENGTH = 256;

  /** A key prefix: 4 to 16 letters and digits. */
  public static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9]{4,16}");

  /** A whole key; group 1 is the prefix, group 2 the secret. */
  public static final Pattern KEY_PATTERN =
      Pattern.compile("^" + LIVE_PREFIX + "(" + PREFIX.pattern() + ")_([A-Za-z0-9_-]{16,200})$");

  private ApiKeyFormat() {}
}
