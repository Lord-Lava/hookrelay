import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { isCurrentItem } from '#lib/navigation.ts';
import type { Role } from '#lib/roles.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { accountLabel, shellProps } from '#server/shell.ts';
import type { ShellNavGroup, ShellNavItem, ShellProps } from '#server/shell.ts';

// The shell's display data (docs/design/dashboard.md D.1 to D.4): sections a role cannot open are
// not rendered; the selected organization is the path's, passed in, never stored in the browser.

const ORGANIZATION_ID = '3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44';
const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';

function links(shell: ShellProps): readonly ShellNavItem[] {
  return shell.items.filter((item): item is ShellNavItem => !('kind' in item));
}

function projectsGroup(shell: ShellProps): ShellNavGroup | undefined {
  return shell.items.find((item): item is ShellNavGroup => 'kind' in item);
}

const USER: CurrentUser = {
  id: '5d1c0e2a-7b3f-4a6e-9c8d-1f2e3a4b5c6d',
  email: 'ana@acme.example',
  emailVerified: true,
  displayName: 'Ana Rao',
  memberships: [{ organizationId: ORGANIZATION_ID, organizationName: 'Acme Payments', role: 'admin' }],
};

// ==================== NAVIGATION TESTS ====================

describe('shell', () => {
  // Step F.7 adds the Audit log (AUDIT_READ: owners and admins) between Invitations and Settings (design D.2).
  const items: ReadonlyArray<readonly [name: string, role: Role, labels: readonly string[]]> = [
    ['givenOwner_whenShellBuilt_thenEverySectionOfStepF4', 'owner', ['Overview', 'Projects', 'Members', 'Invitations', 'Audit log', 'Settings']],
    ['givenAdmin_whenShellBuilt_thenEverySectionOfStepF4', 'admin', ['Overview', 'Projects', 'Members', 'Invitations', 'Audit log', 'Settings']],
    ['givenDeveloper_whenShellBuilt_thenNoInvitationsOrSettings', 'developer', ['Overview', 'Projects', 'Members']],
    ['givenViewer_whenShellBuilt_thenNoInvitationsOrSettings', 'viewer', ['Overview', 'Projects', 'Members']],
  ];
  for (const [name, role, labels] of items) {
    test(name, () => {
      // Given / When
      const shell = shellProps(USER, { id: ORGANIZATION_ID, name: 'Acme Payments', role });

      // Then
      assert.deepEqual(
        shell.items.map((item) => item.label),
        labels,
      );
      assert.ok(links(shell).every((item) => item.href.startsWith(`/organizations/${ORGANIZATION_ID}`)));
    });
  }

  test('givenOrganizationPage_whenShellBuilt_thenProjectsGroupWithAllProjectsOnly', () => {
    // Given / When
    const group = projectsGroup(shellProps(USER, { id: ORGANIZATION_ID, name: 'Acme Payments', role: 'viewer' }));

    // Then: the group label is not a link; "All projects" is the overview's projects panel
    assert.deepEqual(group, {
      kind: 'projects',
      label: 'Projects',
      project: null,
      allProjects: { href: `/organizations/${ORGANIZATION_ID}#projects`, label: 'All projects' },
    });
  });

  const projectItems: ReadonlyArray<readonly [name: string, role: Role, labels: readonly string[]]> = [
    ['givenOwnerOnProjectPage_whenShellBuilt_thenProjectOverviewApiKeysAndSettings', 'owner', ['Overview', 'Endpoints', 'Deliveries', 'API keys', 'Settings']],
    ['givenAdminOnProjectPage_whenShellBuilt_thenProjectOverviewApiKeysAndSettings', 'admin', ['Overview', 'Endpoints', 'Deliveries', 'API keys', 'Settings']],
    ['givenDeveloperOnProjectPage_whenShellBuilt_thenNoProjectSettings', 'developer', ['Overview', 'Endpoints', 'Deliveries', 'API keys']],
    ['givenViewerOnProjectPage_whenShellBuilt_thenNoProjectSettings', 'viewer', ['Overview', 'Endpoints', 'Deliveries', 'API keys']],
  ];
  for (const [name, role, labels] of projectItems) {
    test(name, () => {
      // Given / When: the organization comes from the project (its URL has no organization segment)
      const shell = shellProps(
        USER,
        { id: ORGANIZATION_ID, name: 'Acme Payments', role },
        { id: PROJECT_ID, name: 'checkout-api', environment: 'production' },
      );

      // Then
      const project = projectsGroup(shell)?.project;
      assert.equal(project?.name, 'checkout-api');
      assert.equal(project?.environmentLabel, 'Production');
      assert.deepEqual(
        project?.items.map((item) => item.label),
        labels,
      );
      assert.ok(project?.items.every((item) => item.href.startsWith(`/projects/${PROJECT_ID}`)));
      assert.equal(shell.organization?.id, ORGANIZATION_ID);
    });
  }

  test('givenEventPage_whenSidebarCurrentItemChosen_thenDeliveriesIsCurrent', () => {
    // Given: an event's page, which is reached from a delivery (design E.18)
    const shell = shellProps(USER, { id: ORGANIZATION_ID, name: 'Acme Payments', role: 'viewer' }, { id: PROJECT_ID, name: 'checkout-api', environment: 'production' });
    const items = projectsGroup(shell)?.project?.items ?? [];

    // When
    const current = (pathname: string): string[] => items.filter((item) => isCurrentItem(pathname, item)).map((item) => item.label);

    // Then: one current item on each page
    assert.deepEqual(current(`/projects/${PROJECT_ID}/events/55555555-4444-4333-8222-111111111111`), ['Deliveries']);
    assert.deepEqual(current(`/projects/${PROJECT_ID}/deliveries/5a0c3f72-1b2c-4d3e-8f4a-5b6c7d8e9f0a`), ['Deliveries']);
    assert.deepEqual(current(`/projects/${PROJECT_ID}`), ['Overview']);
    assert.deepEqual(current(`/projects/${PROJECT_ID}/endpoints`), ['Endpoints']);
    assert.deepEqual(current(`/projects/${PROJECT_ID}/eventsx`), []);
  });

  test('givenNoOrganizationInPath_whenShellBuilt_thenSwitcherOnlyAndNoSections', () => {
    // Given / When
    const shell = shellProps(USER, null);

    // Then
    assert.equal(shell.organization, null);
    assert.deepEqual(shell.items, []);
    assert.deepEqual(shell.memberships, [{ id: ORGANIZATION_ID, name: 'Acme Payments', roleLabel: 'Admin' }]);
  });

  const labels: ReadonlyArray<readonly [name: string, email: string | null, displayName: string | null, expected: string]> = [
    ['givenEmail_whenAccountLabelled_thenEmail', 'ana@acme.example', 'Ana Rao', 'ana@acme.example'],
    ['givenNoEmail_whenAccountLabelled_thenDisplayName', null, 'Ana Rao', 'Ana Rao'],
    ['givenNeither_whenAccountLabelled_thenYourAccount', null, null, 'Your account'],
  ];
  for (const [name, email, displayName, expected] of labels) {
    test(name, () => {
      // Given / When
      const label = accountLabel({ ...USER, email, displayName });

      // Then
      assert.equal(label, expected);
    });
  }
});
