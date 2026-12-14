import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { capabilityLosses, lostCapabilityTexts, ROLES } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';
import {
  assignableRoles,
  canRemoveMember,
  canResendInvitation,
  canRevokeInvitation,
  invitableRoles,
  PERMISSIONS,
  ROLE_PERMISSIONS,
} from '#server/permissions.ts';
import type { Permission } from '#server/permissions.ts';

// The display-only mirror of docs/AUTH_PLAN.md section 6.2 (docs/FRONTEND_PLAN.md F.4 J). The
// matrix is restated here from the plan, row by row (owner, admin, developer, viewer), so a change
// on either side fails this test.
const AUTH_PLAN_MATRIX: Readonly<Record<Permission, readonly [owner: boolean, admin: boolean, developer: boolean, viewer: boolean]>> = {
  ORG_READ: [true, true, true, true],
  ORG_UPDATE: [true, true, false, false],
  ORG_DEACTIVATE: [true, false, false, false],
  MEMBER_READ: [true, true, true, true],
  MEMBER_MANAGE: [true, true, false, false],
  INVITATION_MANAGE: [true, true, false, false],
  AUDIT_READ: [true, true, false, false],
  PROJECT_READ: [true, true, true, true],
  PROJECT_MANAGE: [true, true, false, false],
  API_KEY_READ: [true, true, true, true],
  API_KEY_MANAGE: [true, true, true, false],
  ENDPOINT_READ: [true, true, true, true],
  ENDPOINT_WRITE: [true, true, true, false],
  EVENT_READ: [true, true, true, true],
  DELIVERY_READ: [true, true, true, true],
  DELIVERY_REPLAY: [true, true, true, false],
  USAGE_READ: [true, true, true, true],
  BILLING_READ: [true, true, false, false],
  BILLING_MANAGE: [true, false, false, false],
};

// ==================== MATRIX TESTS ====================

describe('role permissions', () => {
  test('givenRoleTable_whenComparedWithAuthPlanMatrix_thenIdentical', () => {
    // Given
    const restated = Object.fromEntries(
      ROLES.map((role, column) => [
        role,
        PERMISSIONS.filter((permission) => AUTH_PLAN_MATRIX[permission][column]).sort(),
      ]),
    );

    // When
    const mirrored = Object.fromEntries(ROLES.map((role) => [role, [...ROLE_PERMISSIONS[role]].sort()]));

    // Then
    assert.deepEqual(mirrored, restated);
    assert.deepEqual(Object.keys(AUTH_PLAN_MATRIX).sort(), [...PERMISSIONS].sort());
  });
});

// ==================== RANK RULE TESTS ====================

describe('rank and self rules', () => {
  const assignable: ReadonlyArray<readonly [name: string, actor: Role, current: Role, self: boolean, expected: readonly Role[]]> = [
    ['givenOwner_whenChangingAnyMember_thenEveryRoleOffered', 'owner', 'admin', false, ['owner', 'admin', 'developer', 'viewer']],
    ['givenAdmin_whenChangingDeveloper_thenDeveloperAndViewerOffered', 'admin', 'developer', false, ['developer', 'viewer']],
    ['givenAdmin_whenChangingOwner_thenRoleShownAsText', 'admin', 'owner', false, []],
    ['givenAdmin_whenChangingAdmin_thenRoleShownAsText', 'admin', 'admin', false, []],
    ['givenDeveloper_whenChangingViewer_thenRoleShownAsText', 'developer', 'viewer', false, []],
    ['givenAdmin_whenChangingOwnRole_thenOnlyCurrentAndLowerRolesOffered', 'admin', 'admin', true, ['admin', 'developer', 'viewer']],
    ['givenOwner_whenChangingOwnRole_thenEveryRoleOffered', 'owner', 'owner', true, ['owner', 'admin', 'developer', 'viewer']],
    ['givenViewer_whenChangingOwnRole_thenRoleShownAsText', 'viewer', 'viewer', true, []],
    ['givenDeveloper_whenChangingOwnRole_thenRoleShownAsText', 'developer', 'developer', true, []],
  ];
  for (const [name, actor, current, self, expected] of assignable) {
    test(name, () => {
      // Given / When
      const roles = assignableRoles(actor, current, self);

      // Then
      assert.deepEqual(roles, expected);
    });
  }

  test('givenEveryActorAndTarget_whenRemovalAsked_thenOwnersAnyoneAdminsBelowAdminOthersNobody', () => {
    // Given / When
    const allowed = ROLES.flatMap((actor) =>
      ROLES.filter((target) => canRemoveMember(actor, target)).map((target) => `${actor}>${target}`),
    );

    // Then
    assert.deepEqual(allowed, [
      'owner>owner',
      'owner>admin',
      'owner>developer',
      'owner>viewer',
      'admin>developer',
      'admin>viewer',
    ]);
  });

  test('givenEveryRole_whenInvitableRolesAsked_thenOwnersAnyRoleAdminsDeveloperAndViewer', () => {
    // Given / When
    const invitable = Object.fromEntries(ROLES.map((role) => [role, invitableRoles(role)]));

    // Then
    assert.deepEqual(invitable, {
      owner: ['owner', 'admin', 'developer', 'viewer'],
      admin: ['developer', 'viewer'],
      developer: [],
      viewer: [],
    });
    assert.equal(canRevokeInvitation('admin', 'admin'), false);
    assert.equal(canRevokeInvitation('admin', 'viewer'), true);
    assert.equal(canRevokeInvitation('owner', 'owner'), true);
    assert.equal(canRevokeInvitation('developer', 'viewer'), false);
  });

  test('givenEveryActorAndInvitationRole_whenResendAsked_thenOwnersAnyRoleAdminsDeveloperAndViewer', () => {
    // Given / When: resending replaces the open invitation with a new one to the same role, so the
    // actor must both revoke and grant that role (design E.7: an admin resends only developer and
    // viewer invitations; developers and viewers do not manage invitations)
    const allowed = ROLES.flatMap((actor) =>
      ROLES.filter((role) => canResendInvitation(actor, role)).map((role) => `${actor}>${role}`),
    );

    // Then
    assert.deepEqual(allowed, [
      'owner>owner',
      'owner>admin',
      'owner>developer',
      'owner>viewer',
      'admin>developer',
      'admin>viewer',
    ]);
  });
});

// ==================== CAPABILITY LOSS TESTS ====================

describe('capabilities lost by a lower role', () => {
  /** The permissions `from` holds and `to` does not, from the restated matrix. */
  function matrixDifference(from: Role, to: Role): string[] {
    const column = (role: Role): number => ROLES.indexOf(role);
    return PERMISSIONS.filter(
      (permission) => AUTH_PLAN_MATRIX[permission][column(from)] && !AUTH_PLAN_MATRIX[permission][column(to)],
    ).sort();
  }

  const steps: ReadonlyArray<readonly [name: string, from: Role, to: Role]> = [
    ['givenAdminLoweredToDeveloper_whenLostCapabilitiesListed_thenMatchesRoleMatrix', 'admin', 'developer'],
    ['givenOwnerLoweredToAdmin_whenLostCapabilitiesListed_thenMatchesRoleMatrixAndRankRule', 'owner', 'admin'],
    ['givenDeveloperLoweredToViewer_whenLostCapabilitiesListed_thenMatchesRoleMatrix', 'developer', 'viewer'],
    ['givenOwnerLoweredToViewer_whenLostCapabilitiesListed_thenUnionOfEveryStep', 'owner', 'viewer'],
  ];
  for (const [name, from, to] of steps) {
    test(name, () => {
      // Given / When
      const losses = capabilityLosses(from, to);

      // Then: the permissions match the matrix; the owner's rank rule is listed only when an owner moves down
      const permissions = losses.map((loss) => loss.permission).filter((permission) => !permission.startsWith('RANK_'));
      assert.deepEqual(permissions.sort(), matrixDifference(from, to));
      assert.equal(losses.some((loss) => loss.permission.startsWith('RANK_')), from === 'owner');
    });
  }

  test('givenAdminLoweredToDeveloper_whenDialogSentencesListed_thenBillingLeftOutUntilF8', () => {
    // Given / When
    const texts = lostCapabilityTexts('admin', 'developer');

    // Then
    assert.deepEqual(texts, [
      'rename the organization',
      'manage members',
      'manage invitations',
      'read the audit log',
      'create and rename projects',
    ]);
  });
});
