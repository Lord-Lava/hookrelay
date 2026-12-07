package com.hookrelay.auth.apikey.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.auth.apikey.ApiKey;
import java.time.Instant;
import java.util.UUID;

/**
 * An API key's metadata ({@code docs/openapi.yaml} schema {@code ApiKey}): never its secret or
 * hash. Null values are sent as {@code null}.
 *
 * @param id the key ID
 * @param name its name
 * @param keyPrefix its public prefix
 * @param createdAt when it was created
 * @param createdBy who created it through the console, or null (an operator)
 * @param lastUsedAt when it last authenticated, to within the sampling window, or null
 * @param revokedAt when it was revoked, or null
 * @param revokedBy who revoked it through the console, or null
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApiKeyResponse(
    UUID id,
    String name,
    String keyPrefix,
    Instant createdAt,
    ApiKeyUserResponse createdBy,
    Instant lastUsedAt,
    Instant revokedAt,
    ApiKeyUserResponse revokedBy) {

  static ApiKeyResponse of(ApiKey key) {
    return new ApiKeyResponse(
        key.id(),
        key.name(),
        key.keyPrefix(),
        key.createdAt(),
        ApiKeyUserResponse.of(key.createdBy()),
        key.lastUsedAt(),
        key.revokedAt(),
        ApiKeyUserResponse.of(key.revokedBy()));
  }
}
