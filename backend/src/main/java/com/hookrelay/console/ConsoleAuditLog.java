package com.hookrelay.console;

import java.util.UUID;

/**
 * The organization audit log as the console's project and API-key services write it ({@code
 * docs/AUTH_PLAN.md} Section 5.7, step A.5; ADR-031): one row per console mutation, in the
 * mutation's own transaction (it commits or rolls back with it), with the console request's user as
 * the actor and the request ID of the MDC. An interface in this leaf package so that {@code
 * project} and {@code auth.apikey} record their mutations without depending on {@code
 * organization}, which implements it (Section 5.11).
 *
 * <p>Every method requires an active transaction and a console request ({@link
 * IllegalStateException} otherwise), and {@code projectId} must belong to {@code organizationId}
 * (the table's composite foreign key). Details are allowlisted per action: only the API key's
 * public prefix is recorded; names, secrets and hashes never are.
 */
public interface ConsoleAuditLog {

  /** {@code PROJECT_CREATED} for the new project (details empty: a name can be personal data). */
  void projectCreated(UUID organizationId, UUID projectId);

  /** {@code PROJECT_RENAMED} for the project (details empty). */
  void projectRenamed(UUID organizationId, UUID projectId);

  /**
   * {@code API_KEY_CREATED} for the new key, with {@code details {"keyPrefix": "<prefix>"}}: the
   * prefix is not secret, it is shown in key lists and is the key's lookup value.
   */
  void apiKeyCreated(UUID organizationId, UUID projectId, UUID apiKeyId, String keyPrefix);

  /** {@code API_KEY_REVOKED} for the key (details empty). */
  void apiKeyRevoked(UUID organizationId, UUID projectId, UUID apiKeyId);
}
