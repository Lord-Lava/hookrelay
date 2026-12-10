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
 * The outcome of a deletion request that may have changed the account: `deleted` (204, the Keycloak
 * user and its SSO sessions are gone), `pending` (202 `DELETION_PENDING`, Keycloak's deletion is
 * retried, so its SSO session may still exist), or `unconfirmed` (the request was sent but no answer
 * arrived in time: the backend may have committed the deletion, so the session ends as for `pending`;
 * dal/account-actions.ts).
 */
export type AccountDeletion = 'deleted' | 'pending' | 'unconfirmed';

/**
 * The deletion's deadline, longer than the BFF's 5 s default: the backend reads the user from
 * Keycloak's admin API, commits DELETION_PENDING, then deletes the Keycloak user
 * (UserOffboardingService.requestDeletion), and each admin request may take up to 7 s
 * (KeycloakAdminClient: 2 s connect, 5 s response), a token request included. 30 s covers a token
 * request, the lookup and the deletion with their database transactions (CodeRabbit on #71); an
 * answer later than that is `unconfirmed`, never a refusal.
 */
export const ACCOUNT_DELETION_TIMEOUT_MS = 30_000;

const pending = accountDeletionPendingSchema.transform((): AccountDeletion => 'pending');

/**
 * `DELETE /v1/console/me` with `X-Confirm-Delete: delete-my-account`, which the caller sends only
 * after the user typed the confirmation. A 409 `last-owner` names the organizations in
 * `problem.organizationIds`; nothing changes then.
 */
export async function deleteAccount(call: ConsoleCaller, timeoutMs: number = ACCOUNT_DELETION_TIMEOUT_MS): Promise<BackendResult<AccountDeletion>> {
  return call({
    method: 'DELETE',
    path: consolePath`/v1/console/me`,
    confirmDeletion: ACCOUNT_DELETION_CONFIRMATION,
    schema: pending,
    noContentValue: 'deleted',
    timeoutMs,
  });
}
