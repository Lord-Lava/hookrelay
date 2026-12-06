package com.hookrelay.auth.apikey;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The metadata of a project API key ({@code api_keys}, {@code docs/AUTH_PLAN.md} step A.5): never
 * its secret or hash, which no read of this package selects.
 *
 * @param id the key ID
 * @param name its name, 1 to 80 characters
 * @param keyPrefix its public prefix (the part after {@code hr_live_} up to the next underscore)
 * @param createdAt when it was created
 * @param createdBy the user who created it through the console, or null (an operator's SQL)
 * @param lastUsedAt when it last authenticated, to within the sampling window of {@code
 *     hookrelay.auth.last-used-sampling-seconds}, or null
 * @param revokedAt when it was revoked, or null while it is active
 * @param revokedBy the user who revoked it through the console, or null (active, or revoked by an
 *     operator's SQL or an organization's deactivation)
 */
public record ApiKey(
    UUID id,
    String name,
    String keyPrefix,
    Instant createdAt,
    ApiKeyUser createdBy,
    Instant lastUsedAt,
    Instant revokedAt,
    ApiKeyUser revokedBy) {

  /** Longest key name, in characters ({@code api_keys.name VARCHAR(80)}). */
  public static final int MAX_NAME_LENGTH = 80;

  public ApiKey {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(keyPrefix, "keyPrefix");
    Objects.requireNonNull(createdAt, "createdAt");
  }

  /**
   * A user named on a key.
   *
   * @param userId the user
   * @param email the user's stored email, or null (none, or a deleted user)
   */
  public record ApiKeyUser(UUID userId, String email) {

    public ApiKeyUser {
      Objects.requireNonNull(userId, "userId");
    }
  }
}
