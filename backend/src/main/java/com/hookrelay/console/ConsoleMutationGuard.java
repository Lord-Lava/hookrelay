package com.hookrelay.console;

import java.util.UUID;

/**
 * The first lock of every console mutation ({@code docs/AUTH_PLAN.md} Section 5.6 "Re-check under
 * the lock", step A.3; ADR-030). The permission interceptor checks the caller's membership before
 * the mutation's transaction starts, so a deactivation or a membership change can commit in
 * between; a mutation therefore calls one of these methods first inside its transaction. Each locks
 * the organization row with {@code SELECT 1 FROM organizations WHERE id = ? AND deactivated_at IS
 * NULL FOR NO KEY UPDATE} (no active row is a 404), then re-reads the caller's membership and role
 * and applies the route's permission again (no membership is a 404, a role without it a 403).
 *
 * <p>An interface in this leaf package so that the feature packages ({@code project}, {@code
 * endpoint}, {@code delivery}) can call it without depending on {@code organization}, which
 * implements it (Section 5.11).
 */
public interface ConsoleMutationGuard {

  /**
   * Locks the active organization the console request acts on and re-checks the caller.
   *
   * @throws IllegalStateException outside a transaction, or outside a console request
   */
  void lockActiveOrganization(UUID organizationId);

  /**
   * Locks the active organization of {@code projectId} and re-checks the caller.
   *
   * @throws IllegalStateException outside a transaction, or outside a console request
   */
  void lockActiveOrganizationOfProject(UUID projectId);
}
