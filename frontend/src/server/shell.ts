import 'server-only';

import { ROLE_LABELS } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { can } from '#server/permissions.ts';

/**
 * The display data of the dashboard shell (docs/design/dashboard.md D.1 to D.4): the account
 * label, the switcher's memberships and the sections the role may open. Items a role cannot open
 * are not rendered (display only; the backend decides every request). Pure, so it is unit-tested.
 */

export interface ShellOrganization {
  readonly id: string;
  readonly name: string;
  readonly role: Role;
}

export interface ShellNavItem {
  readonly href: string;
  readonly label: string;
  readonly icon: 'overview' | 'members' | 'invitations' | 'settings';
  readonly exact?: boolean;
}

export interface ShellProps {
  readonly accountLabel: string;
  readonly memberships: readonly { readonly id: string; readonly name: string; readonly roleLabel: string }[];
  readonly organization: { readonly id: string; readonly name: string; readonly roleLabel: string } | null;
  readonly items: readonly ShellNavItem[];
}

export function accountLabel(user: CurrentUser): string {
  return user.email ?? user.displayName ?? 'Your account';
}

/** The sections of an organization the role may open (Projects, Audit log and billing arrive later). */
export function organizationNav(organization: ShellOrganization): readonly ShellNavItem[] {
  const base = `/organizations/${organization.id}`;
  const items: ShellNavItem[] = [
    { href: base, label: 'Overview', icon: 'overview', exact: true },
    { href: `${base}/members`, label: 'Members', icon: 'members' },
  ];
  if (can(organization.role, 'INVITATION_MANAGE')) {
    items.push({ href: `${base}/invitations`, label: 'Invitations', icon: 'invitations' });
  }
  if (can(organization.role, 'ORG_UPDATE')) {
    items.push({ href: `${base}/settings`, label: 'Settings', icon: 'settings' });
  }
  return items;
}

export function shellProps(user: CurrentUser, organization: ShellOrganization | null): ShellProps {
  return {
    accountLabel: accountLabel(user),
    memberships: user.memberships.map((membership) => ({
      id: membership.organizationId,
      name: membership.organizationName,
      roleLabel: ROLE_LABELS[membership.role],
    })),
    organization:
      organization === null ? null : { id: organization.id, name: organization.name, roleLabel: ROLE_LABELS[organization.role] },
    items: organization === null ? [] : organizationNav(organization),
  };
}
