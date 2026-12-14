import 'server-only';

import { roleRank } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

/**
 * The role → permission matrix of docs/AUTH_PLAN.md section 6.2 and its rank and self rules,
 * mirrored for display only (docs/FRONTEND_PLAN.md F.4 H.1): pages leave out the controls a role
 * cannot use, and the backend still decides every request (its 403 is shown as "You do not have
 * permission"). test/permissions.test.ts restates the plan's table and compares it with this one.
 */

export const PERMISSIONS = [
  'ORG_READ',
  'ORG_UPDATE',
  'ORG_DEACTIVATE',
  'MEMBER_READ',
  'MEMBER_MANAGE',
  'INVITATION_MANAGE',
  'AUDIT_READ',
  'PROJECT_READ',
  'PROJECT_MANAGE',
  'API_KEY_READ',
  'API_KEY_MANAGE',
  'ENDPOINT_READ',
  'ENDPOINT_WRITE',
  'EVENT_READ',
  'DELIVERY_READ',
  'DELIVERY_REPLAY',
  'USAGE_READ',
  'BILLING_READ',
  'BILLING_MANAGE',
] as const;

export type Permission = (typeof PERMISSIONS)[number];

const READ_ONLY: readonly Permission[] = [
  'ORG_READ',
  'MEMBER_READ',
  'PROJECT_READ',
  'API_KEY_READ',
  'ENDPOINT_READ',
  'EVENT_READ',
  'DELIVERY_READ',
  'USAGE_READ',
];
const DEVELOPER: readonly Permission[] = [...READ_ONLY, 'API_KEY_MANAGE', 'ENDPOINT_WRITE', 'DELIVERY_REPLAY'];
const ADMIN: readonly Permission[] = [
  ...DEVELOPER,
  'ORG_UPDATE',
  'MEMBER_MANAGE',
  'INVITATION_MANAGE',
  'AUDIT_READ',
  'PROJECT_MANAGE',
  'BILLING_READ',
];
const OWNER: readonly Permission[] = [...ADMIN, 'ORG_DEACTIVATE', 'BILLING_MANAGE'];

export const ROLE_PERMISSIONS: Readonly<Record<Role, ReadonlySet<Permission>>> = {
  owner: new Set(OWNER),
  admin: new Set(ADMIN),
  developer: new Set(DEVELOPER),
  viewer: new Set(READ_ONLY),
};

export function can(role: Role, permission: Permission): boolean {
  return ROLE_PERMISSIONS[role].has(permission);
}

/** Below admin: the roles an admin may change, remove, grant and invite (rank rule). */
function belowAdmin(role: Role): boolean {
  return roleRank(role) < roleRank('admin');
}

/**
 * The roles the actor may set on a member, the member's current role included; an empty list
 * means the role is shown as text. Another member: the rank rule (an owner sets any role; an admin
 * changes only developers and viewers, to developer or viewer). The actor's own row: the current
 * role and every lower one, for owners and admins (docs/design/dashboard.md E.6; the backend's self
 * rule also lets a developer become a viewer, which the page does not offer).
 */
export function assignableRoles(actor: Role, current: Role, self: boolean): readonly Role[] {
  const all: readonly Role[] = ['owner', 'admin', 'developer', 'viewer'];
  if (self) {
    return actor === 'owner' || actor === 'admin' ? all.filter((role) => roleRank(role) <= roleRank(current)) : [];
  }
  if (actor === 'owner') {
    return all;
  }
  if (actor === 'admin' && belowAdmin(current)) {
    return all.filter(belowAdmin);
  }
  return [];
}

/** Whether the actor may remove another member (rank rule); leaving is the separate self action. */
export function canRemoveMember(actor: Role, target: Role): boolean {
  return actor === 'owner' || (actor === 'admin' && belowAdmin(target));
}

/** The roles the actor may invite people to (INVITATION_MANAGE with the rank rule). */
export function invitableRoles(actor: Role): readonly Role[] {
  if (actor === 'owner') {
    return ['owner', 'admin', 'developer', 'viewer'];
  }
  return actor === 'admin' ? ['developer', 'viewer'] : [];
}

/**
 * Whether the actor may resend an open invitation to `role`: resending creates a new invitation to
 * the same address and role, which replaces the open one, so the actor must both revoke and grant
 * that role (display only; the backend decides).
 */
export function canResendInvitation(actor: Role, role: Role): boolean {
  return canRevokeInvitation(actor, role) && invitableRoles(actor).includes(role);
}

/** Whether the actor may revoke an open invitation to `role` (the rank rule on its current role). */
export function canRevokeInvitation(actor: Role, role: Role): boolean {
  return actor === 'owner' || (actor === 'admin' && belowAdmin(role));
}
