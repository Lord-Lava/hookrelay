import 'server-only';

import type { Role } from '#lib/roles.ts';
import { consolePath } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { organizationDeactivationSchema, organizationListSchema, organizationSchema } from '#server/backend/schemas.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * Organizations of the console API (docs/AUTH_PLAN.md A.3; docs/FRONTEND_PLAN.md section 6, F.4).
 * Every function takes the session's {@link ConsoleCaller}, builds its path from validated UUIDs
 * and fixed segments only, and returns display DTOs built field by field (section 5.4).
 */

export interface OrganizationView {
  readonly id: string;
  readonly name: string;
  /** The caller's role in the organization. */
  readonly role: Role;
  readonly createdAt: string;
}

function toView(organization: OrganizationView): OrganizationView {
  return {
    id: organization.id,
    name: organization.name,
    role: organization.role,
    createdAt: organization.createdAt,
  };
}

/** Maps a successful result and passes a problem through unchanged. */
export function mapResult<T, U>(result: BackendResult<T>, map: (value: T) => U): BackendResult<U> {
  return result.ok ? { ok: true, value: map(result.value) } : result;
}

/** `GET /v1/console/organizations`: the caller's organizations (at most 100; not paged). */
export async function listOrganizations(call: ConsoleCaller): Promise<BackendResult<readonly OrganizationView[]>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/organizations`,
    schema: organizationListSchema,
  });
  return mapResult(result, (list) => list.organizations.map(toView));
}

/** `GET /v1/console/organizations/{id}`: 404 for an unknown ID, another organization or a deactivated one. */
export async function getOrganization(call: ConsoleCaller, organizationId: string): Promise<BackendResult<OrganizationView>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/organizations/${organizationId}`,
    schema: organizationSchema,
  });
  return mapResult(result, toView);
}

/** `POST /v1/console/organizations`: the caller becomes the owner. */
export async function createOrganization(call: ConsoleCaller, name: string): Promise<BackendResult<OrganizationView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/organizations`,
    body: { name },
    schema: organizationSchema,
  });
  return mapResult(result, toView);
}

/** `PATCH /v1/console/organizations/{id}`: the new name (ORG_UPDATE). */
export async function renameOrganization(
  call: ConsoleCaller,
  organizationId: string,
  name: string,
): Promise<BackendResult<OrganizationView>> {
  const result = await call({
    method: 'PATCH',
    path: consolePath`/v1/console/organizations/${organizationId}`,
    body: { name },
    schema: organizationSchema,
  });
  return mapResult(result, toView);
}

export interface DeactivationView {
  readonly revokedApiKeys: number;
  readonly revokedInvitations: number;
}

/**
 * `POST …/{id}/deactivate` with `confirmName` (ORG_DEACTIVATE, owners; docs/AUTH_PLAN.md A.7 H.3):
 * the backend compares it with the current name again (exact, after trimming) and answers 400 on a
 * mismatch; on success every API key and open invitation is revoked and the organization's routes
 * answer 404.
 */
export async function deactivateOrganization(
  call: ConsoleCaller,
  organizationId: string,
  confirmName: string,
): Promise<BackendResult<DeactivationView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/organizations/${organizationId}/deactivate`,
    body: { confirmName },
    schema: organizationDeactivationSchema,
  });
  return mapResult(result, (deactivation) => ({
    revokedApiKeys: deactivation.revokedApiKeys,
    revokedInvitations: deactivation.revokedInvitations,
  }));
}
