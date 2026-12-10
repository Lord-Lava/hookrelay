import 'server-only';

import { ACCOUNT_DELETION_CONFIRMATION, consolePath } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { accountDeletionPendingSchema } from '#server/backend/schemas.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * The signed-in user's account (docs/AUTH_PLAN.md A.7; docs/FRONTEND_PLAN.md section 6, F.7). The
 * profile is `GET /v1/console/me` (`getCurrentUser`); this module holds the deletion.
 */

/**
 * The outcome of a deletion the backend accepted: `deleted` (204, the Keycloak user and its SSO
 * sessions are gone) or `pending` (202 `DELETION_PENDING`, Keycloak's deletion is retried, so its
 * SSO session may still exist).
 */
export type AccountDeletion = 'deleted' | 'pending';

const pending = accountDeletionPendingSchema.transform((): AccountDeletion => 'pending');

/**
 * `DELETE /v1/console/me` with `X-Confirm-Delete: delete-my-account`, which the caller sends only
 * after the user typed the confirmation. A 409 `last-owner` names the organizations in
 * `problem.organizationIds`; nothing changes then.
 */
export async function deleteAccount(call: ConsoleCaller): Promise<BackendResult<AccountDeletion>> {
  return call({
    method: 'DELETE',
    path: consolePath`/v1/console/me`,
    confirmDeletion: ACCOUNT_DELETION_CONFIRMATION,
    schema: pending,
    noContentValue: 'deleted',
  });
}
