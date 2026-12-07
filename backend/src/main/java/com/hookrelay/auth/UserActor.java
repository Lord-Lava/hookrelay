package com.hookrelay.auth;

import java.util.Objects;
import java.util.UUID;

/**
 * A dashboard user acting through the console on a project the membership lookup authorized ({@code
 * docs/AUTH_PLAN.md} Section 5.6, step A.5): audit rows record the user's ID ({@code
 * actor_user_id}).
 *
 * @param userId the acting user ({@code users.id})
 */
public record UserActor(UUID userId) implements Actor {

  public UserActor {
    Objects.requireNonNull(userId, "userId");
  }
}
