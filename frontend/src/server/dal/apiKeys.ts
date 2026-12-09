import 'server-only';

import { consolePath, withKeysetPage } from '#server/backend/client.ts';
import type { BackendResult, KeysetPage } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import { apiKeyListSchema, createdApiKeySchema } from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * A project's API keys (docs/AUTH_PLAN.md A.5): a keyset list of their metadata, creation (the only
 * answer that ever holds the secret, shown once) and revocation. The secret is never logged, never
 * part of a URL and never kept by the BFF: it passes from the 201 to the Server Action's result.
 */

/** Who created or revoked a key through the console; `email` is null for a deleted account. */
export interface ApiKeyUserView {
  readonly email: string | null;
}

export interface ApiKeyView {
  readonly id: string;
  readonly name: string;
  /** The public part between `hr_live_` and the next underscore; the list shows only this. */
  readonly keyPrefix: string;
  readonly createdAt: string;
  /** Null for a key an operator created (shown as "Operator"). */
  readonly createdBy: ApiKeyUserView | null;
  /** Accurate to the backend's sampling window (about a minute); null when never used. */
  readonly lastUsedAt: string | null;
  readonly revokedAt: string | null;
  /** Null while active, and when an operator or an organization's deactivation revoked it. */
  readonly revokedBy: ApiKeyUserView | null;
}

export interface ApiKeyPage {
  readonly apiKeys: readonly ApiKeyView[];
  readonly nextCursor: string | null;
}

export interface CreatedApiKeyView {
  readonly apiKey: ApiKeyView;
  /** `hr_live_<prefix>_<secret>`: for the Server Action's result only. */
  readonly secret: string;
}

/** The API keys page of docs/FRONTEND_PLAN.md section 6 sends `limit=50`. */
export const API_KEY_PAGE_LIMIT = 50;

interface ApiKeyRecord {
  readonly id: string;
  readonly name: string;
  readonly keyPrefix: string;
  readonly createdAt: string;
  readonly createdBy: { readonly email: string | null } | null;
  readonly lastUsedAt: string | null;
  readonly revokedAt: string | null;
  readonly revokedBy: { readonly email: string | null } | null;
}

function userView(user: { readonly email: string | null } | null): ApiKeyUserView | null {
  return user === null ? null : { email: user.email };
}

function toView(key: ApiKeyRecord): ApiKeyView {
  return {
    id: key.id,
    name: key.name,
    keyPrefix: key.keyPrefix,
    createdAt: key.createdAt,
    createdBy: userView(key.createdBy),
    lastUsedAt: key.lastUsedAt,
    revokedAt: key.revokedAt,
    revokedBy: userView(key.revokedBy),
  };
}

/** `GET …/api-keys?limit&cursor&includeRevoked`: one keyset page, newest first; the cursor is bound to the filter. */
export async function listApiKeys(
  call: ConsoleCaller,
  projectId: string,
  page: KeysetPage & { readonly includeRevoked: boolean },
): Promise<BackendResult<ApiKeyPage>> {
  const result = await call({
    method: 'GET',
    path: withKeysetPage(consolePath`/v1/console/projects/${projectId}/api-keys`, page, { includeRevoked: page.includeRevoked }),
    schema: apiKeyListSchema,
  });
  return mapResult(result, (list) => ({ apiKeys: list.apiKeys.map(toView), nextCursor: list.nextCursor }));
}

/**
 * `POST …/api-keys` (API_KEY_MANAGE) with the name. The secret must be the new key's own
 * (`hr_live_<its prefix>_…`); any other value is a broken contract, never a value to show.
 */
export async function createApiKey(call: ConsoleCaller, projectId: string, name: string): Promise<BackendResult<CreatedApiKeyView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/projects/${projectId}/api-keys`,
    body: { name },
    schema: createdApiKeySchema,
  });
  if (result.ok && !result.value.secret.startsWith(`hr_live_${result.value.apiKey.keyPrefix}_`)) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (created) => ({ apiKey: toView(created.apiKey), secret: created.secret }));
}

/** `DELETE …/api-keys/{id}` (API_KEY_MANAGE): the key is refused from its next request on; 204 also when already revoked. */
export function revokeApiKey(call: ConsoleCaller, projectId: string, apiKeyId: string): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'DELETE',
    path: consolePath`/v1/console/projects/${projectId}/api-keys/${apiKeyId}`,
    schema: null,
  });
}
