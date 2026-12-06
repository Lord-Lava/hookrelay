package com.hookrelay.auth.apikey;

import com.hookrelay.auth.apikey.ApiKeyGenerator.GeneratedApiKey;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.common.pagination.KeysetCursor;
import com.hookrelay.common.pagination.KeysetCursor.TimeIdPosition;
import com.hookrelay.common.pagination.Page;
import com.hookrelay.common.pagination.PageLimits;
import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleAuditLog;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.ConsoleProperties;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Project API keys managed by dashboard users ({@code docs/AUTH_PLAN.md} step A.5, H.3 and H.4;
 * ADR-031 amendment): create (the secret returned once), list (metadata only) and revoke the keys
 * of the project the permission interceptor authorized. Keys live in the same {@code api_keys}
 * table, with the same hash, as operator-created ones, so the machine API authenticates them
 * unchanged ({@code ApiKeyAuthService}, ADR-011) and a revocation is effective on the key's next
 * request ({@code revoked_at IS NULL} per request).
 *
 * <p>Both mutations first lock the project's organization while it is active and re-check the
 * caller ({@link ConsoleMutationGuard#lockActiveOrganizationOfProject}): {@code ApiKeyAuthService}
 * does not read {@code organizations}, so without this re-check a deactivation that committed after
 * the interceptor's check would leave a new active key. Each writes exactly one audit row ({@link
 * ConsoleAuditLog}) in its transaction; a repeated revocation writes none.
 */
public class ApiKeyManagementService {

  /** Fresh keys tried when a prefix is taken: a collision is astronomically unlikely. */
  static final int MAX_ATTEMPTS = 3;

  private static final String CURSOR_KIND = "api-keys";

  private final ApiKeyRepository keys;
  private final ApiKeyGenerator generator;
  private final ConsoleMutationGuard guard;
  private final ConsoleAuditLog audit;
  private final ConsoleProperties properties;
  private final ConsoleActionLimiter actionLimiter;

  public ApiKeyManagementService(
      ApiKeyRepository keys,
      ApiKeyGenerator generator,
      ConsoleMutationGuard guard,
      ConsoleAuditLog audit,
      ConsoleProperties properties,
      ConsoleActionLimiter actionLimiter) {
    this.keys = keys;
    this.generator = generator;
    this.guard = guard;
    this.audit = audit;
    this.properties = properties;
    this.actionLimiter = actionLimiter;
  }

  /**
   * Creates a key of the authorized project for the console user (H.3). One transaction: the
   * project's {@code api-key-create} quota first (step A.8, charge-on-success: a creation that
   * fails rolls the charge back), then the organization lock with the caller's re-checked {@code
   * API_KEY_MANAGE}, then the project row {@code FOR NO KEY UPDATE}, then the count of active keys
   * against {@code hookrelay.console.api-keys.max-active-per-project}, then up to {@value
   * #MAX_ATTEMPTS} inserts {@code ON CONFLICT (key_prefix) DO NOTHING}, each with a fresh key, then
   * {@code API_KEY_CREATED} with the prefix. The raw key exists only in the returned value.
   *
   * @param name the validated name (trimmed, 1 to 80 characters, no control characters)
   * @throws ConsoleRateLimitedException when the project's creation quota is used
   * @throws ApiKeyLimitReachedException when the project holds the most active keys allowed
   * @throws IllegalStateException when every attempt met a taken prefix (500), or the authorized
   *     project is not in its organization (a wiring fault)
   */
  @Transactional
  public CreatedApiKey create(UUID organizationId, UUID projectId, String name) {
    Objects.requireNonNull(name, "name");
    actionLimiter.acquire(ConsoleAction.API_KEY_CREATE, projectId);
    guard.lockActiveOrganizationOfProject(projectId);
    if (!keys.lockProject(organizationId, projectId)) {
      throw new IllegalStateException("The authorized project is not in its organization");
    }
    if (keys.countActive(projectId) >= properties.apiKeys().maxActivePerProject()) {
      throw new ApiKeyLimitReachedException();
    }
    UUID creator = ConsoleContext.require().userId();
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      GeneratedApiKey key = generator.generate();
      Optional<UUID> id =
          keys.insert(UUID.randomUUID(), projectId, name, key.prefix(), key.hash(), creator);
      if (id.isPresent()) {
        audit.apiKeyCreated(organizationId, projectId, id.get(), key.prefix());
        ApiKey created =
            keys.find(projectId, id.get())
                .orElseThrow(() -> new IllegalStateException("The new API key is not readable"));
        return new CreatedApiKey(created, key.rawKey());
      }
    }
    throw new IllegalStateException(
        "No unused API key prefix after " + MAX_ATTEMPTS + " generated keys");
  }

  /**
   * One page of the project's keys, newest first by {@code (created_at, id)}; revoked keys only
   * when {@code includeRevoked}. The cursor is bound to the project and the filter.
   *
   * @throws com.hookrelay.common.InvalidRequestException for a limit outside 1 to 100
   * @throws com.hookrelay.common.pagination.InvalidCursorException for a cursor of another project,
   *     filter or list, or a malformed one
   */
  public Page<ApiKey> list(UUID projectId, boolean includeRevoked, Integer limit, String cursor) {
    int size = PageLimits.limit(limit);
    String scope = KeysetCursor.scope(CURSOR_KIND, projectId, includeRevoked);
    TimeIdPosition before = cursor == null ? null : KeysetCursor.decodeTimeId(cursor, scope);
    List<ApiKey> rows = keys.page(projectId, includeRevoked, before, size + 1);
    if (rows.size() <= size) {
      return new Page<>(rows, null);
    }
    List<ApiKey> items = rows.subList(0, size);
    ApiKey last = items.getLast();
    return new Page<>(
        items, KeysetCursor.encode(new TimeIdPosition(last.createdAt(), last.id()), scope));
  }

  /**
   * Revokes a key of the authorized project for the console user (H.4). One transaction: the
   * organization lock with the caller's re-checked {@code API_KEY_MANAGE}, then the update of the
   * project's active key with the revoker; one updated row writes {@code API_KEY_REVOKED}. A key of
   * the project that is revoked already is answered the same, without a write or an audit row.
   *
   * @throws ApiKeyNotFoundException when {@code apiKeyId} is not a key of the project
   */
  @Transactional
  public void revoke(UUID organizationId, UUID projectId, UUID apiKeyId) {
    Objects.requireNonNull(apiKeyId, "apiKeyId");
    guard.lockActiveOrganizationOfProject(projectId);
    if (keys.revoke(projectId, apiKeyId, ConsoleContext.require().userId())) {
      audit.apiKeyRevoked(organizationId, projectId, apiKeyId);
      return;
    }
    if (!keys.exists(projectId, apiKeyId)) {
      throw new ApiKeyNotFoundException();
    }
  }

  /**
   * A created key and its secret, the raw key, which exists nowhere else. {@link #toString()} never
   * shows the secret.
   *
   * @param apiKey the key's metadata
   * @param secret the raw key, {@code hr_live_<prefix>_<secret>}
   */
  public record CreatedApiKey(ApiKey apiKey, String secret) {

    public CreatedApiKey {
      Objects.requireNonNull(apiKey, "apiKey");
      Objects.requireNonNull(secret, "secret");
    }

    @Override
    public String toString() {
      return "CreatedApiKey[apiKey=" + apiKey.id() + ", secret=<redacted>]";
    }
  }
}
