import 'server-only';

import type { Role } from '#lib/roles.ts';
import { consolePath, withKeysetPage } from '#server/backend/client.ts';
import type { BackendResult, KeysetPage } from '#server/backend/client.ts';
import { memberListSchema, memberSchema } from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Members of an organization (docs/AUTH_PLAN.md A.3): a keyset list ordered by `joinedAt`, then
 * `userId`, and the role and removal changes. The backend applies the rank and self rules and the
 * last-owner invariant; the page only leaves out controls (src/server/permissions.ts).
 */

export interface MemberView {
  readonly userId: string;
  /** Null for a user without one, and for a user whose account deletion is pending or done. */
  readonly email: string | null;
  readonly displayName: string | null;
  readonly role: Role;
  readonly joinedAt: string;
}

export interface MemberPage {
  readonly members: readonly MemberView[];
  readonly nextCursor: string | null;
}

/** The members page of docs/FRONTEND_PLAN.md section 6 sends `limit=50`. */
export const MEMBER_PAGE_LIMIT = 50;

function toView(member: MemberView): MemberView {
  return {
    userId: member.userId,
    email: member.email,
    displayName: member.displayName,
    role: member.role,
    joinedAt: member.joinedAt,
  };
}

/** `GET …/members?limit&cursor`: one keyset page; the cursor is passed on unchanged. */
export async function listMembers(
  call: ConsoleCaller,
  organizationId: string,
  page: KeysetPage,
): Promise<BackendResult<MemberPage>> {
  const result = await call({
    method: 'GET',
    path: withKeysetPage(consolePath`/v1/console/organizations/${organizationId}/members`, page),
    schema: memberListSchema,
  });
  return mapResult(result, (list) => ({ members: list.members.map(toView), nextCursor: list.nextCursor }));
}

/** `PATCH …/members/{userId}` with the new role. */
export async function changeMemberRole(
  call: ConsoleCaller,
  organizationId: string,
  userId: string,
  role: Role,
): Promise<BackendResult<MemberView>> {
  const result = await call({
    method: 'PATCH',
    path: consolePath`/v1/console/organizations/${organizationId}/members/${userId}`,
    body: { role },
    schema: memberSchema,
  });
  return mapResult(result, toView);
}

/** `DELETE …/members/{userId}`: removes another member, or leaves when `userId` is the caller's. */
export function removeMember(call: ConsoleCaller, organizationId: string, userId: string): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'DELETE',
    path: consolePath`/v1/console/organizations/${organizationId}/members/${userId}`,
    schema: null,
  });
}
