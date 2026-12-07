package com.hookrelay.auth;

import java.util.Objects;
import java.util.UUID;

/**
 * The tenant of one request and who acts in it (ADR-005; {@code docs/AUTH_PLAN.md} step A.5,
 * ADR-031 amendment): the project and its organization, derived from the credential and never from
 * the request, and the {@link Actor}. A machine request's identity comes from its API key ({@link
 * ApiKeyActor}); a console project route's from the membership lookup of the signed-in user ({@link
 * UserActor}).
 *
 * @param organizationId the project's organization
 * @param projectId the project every statement of the request binds
 * @param actor who acts: the API key or the user, recorded by audit rows
 */
public record ProjectIdentity(UUID organizationId, UUID projectId, Actor actor) {

  public ProjectIdentity {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(projectId, "projectId");
    Objects.requireNonNull(actor, "actor");
  }
}
