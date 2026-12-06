package com.hookrelay.auth.apikey.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.auth.apikey.ApiKey.ApiKeyUser;
import java.util.UUID;

/**
 * A user named on an API key ({@code docs/openapi.yaml} schema {@code ApiKeyUser}). Null values are
 * sent as {@code null}.
 *
 * @param userId the user
 * @param email the user's stored email, or null (none, or a user whose account deletion is pending
 *     or done, step A.7)
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApiKeyUserResponse(UUID userId, String email) {

  /** The response for {@code user}, or null when no user is named. */
  static ApiKeyUserResponse of(ApiKeyUser user) {
    return user == null ? null : new ApiKeyUserResponse(user.userId(), user.email());
  }
}
