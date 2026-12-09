import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import type { Role } from '#lib/roles.ts';
import type { CurrentUser } from '#server/dal/current-user.ts';
import { accountLabel, shellProps } from '#server/shell.ts';

// The shell's display data (docs/design/dashboard.md D.1 to D.4): sections a role cannot open are
// not rendered; the selected organization is the path's, passed in, never stored in the browser.

const ORGANIZATION_ID = '3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44';

const USER: CurrentUser = {
  id: '5d1c0e2a-7b3f-4a6e-9c8d-1f2e3a4b5c6d',
  email: 'ana@acme.example',
  emailVerified: true,
  displayName: 'Ana Rao',
  memberships: [{ organizationId: ORGANIZATION_ID, organizationName: 'Acme Payments', role: 'admin' }],
};

// ==================== NAVIGATION TESTS ====================

describe('shell', () => {
  const items: ReadonlyArray<readonly [name: string, role: Role, labels: readonly string[]]> = [
    ['givenOwner_whenShellBuilt_thenEverySectionOfStepF4', 'owner', ['Overview', 'Members', 'Invitations', 'Settings']],
    ['givenAdmin_whenShellBuilt_thenEverySectionOfStepF4', 'admin', ['Overview', 'Members', 'Invitations', 'Settings']],
    ['givenDeveloper_whenShellBuilt_thenNoInvitationsOrSettings', 'developer', ['Overview', 'Members']],
    ['givenViewer_whenShellBuilt_thenNoInvitationsOrSettings', 'viewer', ['Overview', 'Members']],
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
      assert.ok(shell.items.every((item) => item.href.startsWith(`/organizations/${ORGANIZATION_ID}`)));
    });
  }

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
