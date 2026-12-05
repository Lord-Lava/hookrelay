package com.hookrelay.auth;

import java.util.Objects;
import java.util.UUID;

/**
 * A machine client authenticated by a project API key (ADR-005, ADR-011): audit rows record the
 * key's ID ({@code actor_api_key_id}).
 *
 * @param apiKeyId the authenticated key ({@code api_keys.id})
 */
public record ApiKeyActor(UUID apiKeyId) implements Actor {

  public ApiKeyActor {
    Objects.requireNonNull(apiKeyId, "apiKeyId");
  }
}
