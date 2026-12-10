import 'server-only';

import { ENVIRONMENT_LABELS } from '#lib/environments.ts';
import type { Environment } from '#lib/environments.ts';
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

export interface ShellProject {
  readonly id: string;
  readonly name: string;
  readonly environment: Environment;
}

export interface ShellNavItem {
  readonly href: string;
  readonly label: string;
  /** Absent for "All projects" (design section D.2 gives it no icon). */
  readonly icon?: 'overview' | 'members' | 'invitations' | 'audit' | 'settings' | 'apiKeys' | 'endpoints' | 'deliveries';
  readonly exact?: boolean;
  /** Other path prefixes the item is current for (`#lib/navigation.ts`). */
  readonly alsoCurrentBelow?: readonly string[];
}

/**
 * The "Projects" group of section D.2: a label, not a link; the current project (on a project page)
 * with its environment and its sections; then "All projects", the overview's projects panel.
 */
export interface ShellNavGroup {
  readonly kind: 'projects';
  readonly label: 'Projects';
  readonly project: { readonly name: string; readonly environmentLabel: string; readonly items: readonly ShellNavItem[] } | null;
  readonly allProjects: ShellNavItem;
}

export interface ShellProps {
  readonly accountLabel: string;
  readonly memberships: readonly { readonly id: string; readonly name: string; readonly roleLabel: string }[];
  readonly organization: { readonly id: string; readonly name: string; readonly roleLabel: string } | null;
  readonly items: readonly (ShellNavItem | ShellNavGroup)[];
}

export function accountLabel(user: CurrentUser): string {
  return user.email ?? user.displayName ?? 'Your account';
}

/** The sections of a project the role may open (design D.2: Overview, Endpoints, Deliveries, API keys, Settings). */
function projectNav(organization: ShellOrganization, project: ShellProject): readonly ShellNavItem[] {
  const base = `/projects/${project.id}`;
  const items: ShellNavItem[] = [
    { href: base, label: 'Overview', icon: 'overview', exact: true },
    { href: `${base}/endpoints`, label: 'Endpoints', icon: 'endpoints' },
    // An event's page is reached from a delivery (design E.18), so Deliveries is current there.
    { href: `${base}/deliveries`, label: 'Deliveries', icon: 'deliveries', alsoCurrentBelow: [`${base}/events`] },
    { href: `${base}/api-keys`, label: 'API keys', icon: 'apiKeys' },
  ];
  if (can(organization.role, 'PROJECT_MANAGE')) {
    items.push({ href: `${base}/settings`, label: 'Settings', icon: 'settings' });
  }
  return items;
}

/** The sections of an organization the role may open (design D.2 order; Usage and Billing arrive with F.8). */
export function organizationNav(organization: ShellOrganization, project: ShellProject | null = null): readonly (ShellNavItem | ShellNavGroup)[] {
  const base = `/organizations/${organization.id}`;
  const items: (ShellNavItem | ShellNavGroup)[] = [
    { href: base, label: 'Overview', icon: 'overview', exact: true },
    {
      kind: 'projects',
      label: 'Projects',
      project:
        project === null
          ? null
          : { name: project.name, environmentLabel: ENVIRONMENT_LABELS[project.environment], items: projectNav(organization, project) },
      allProjects: { href: `${base}#projects`, label: 'All projects' },
    },
    { href: `${base}/members`, label: 'Members', icon: 'members' },
  ];
  if (can(organization.role, 'INVITATION_MANAGE')) {
    items.push({ href: `${base}/invitations`, label: 'Invitations', icon: 'invitations' });
  }
  if (can(organization.role, 'AUDIT_READ')) {
    items.push({ href: `${base}/audit`, label: 'Audit log', icon: 'audit' });
  }
  if (can(organization.role, 'ORG_UPDATE')) {
    items.push({ href: `${base}/settings`, label: 'Settings', icon: 'settings' });
  }
  return items;
}

/**
 * The shell of a page: the organization of the path, or of the project of the path (whose URL has
 * no organization segment), and that project when there is one.
 */
export function shellProps(user: CurrentUser, organization: ShellOrganization | null, project: ShellProject | null = null): ShellProps {
  return {
    accountLabel: accountLabel(user),
    memberships: user.memberships.map((membership) => ({
      id: membership.organizationId,
      name: membership.organizationName,
      roleLabel: ROLE_LABELS[membership.role],
    })),
    organization:
      organization === null ? null : { id: organization.id, name: organization.name, roleLabel: ROLE_LABELS[organization.role] },
    items: organization === null ? [] : organizationNav(organization, project),
  };
}
