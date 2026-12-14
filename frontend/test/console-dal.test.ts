import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { isBackendError } from '#server/backend/problems.ts';
import type { BackendProblem } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import { acceptInvitation, createInvitation, listInvitations, revokeInvitation } from '#server/dal/invitations.ts';
import { changeMemberRole, listMembers, removeMember } from '#server/dal/members.ts';
import { createOrganization, getOrganization, listOrganizations, renameOrganization } from '#server/dal/organizations.ts';
import { emailVerificationRedirect, pageProblem } from '#server/dal/render.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

import { DASHBOARD_ORIGIN, TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The organization, member and invitation DAL of step F.4 (docs/FRONTEND_PLAN.md F.4 D and F) with
// the real backend client against a fake console API: paths from validated UUIDs only, keyset
// paging with an explicit limit and the cursor unchanged, display DTOs field by field, the token in
// bodies only, and the page decisions for console problems.

const ORGANIZATION_ID = '3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44';
const USER_ID = '5d1c0e2a-7b3f-4a6e-9c8d-1f2e3a4b5c6d';
const INVITATION_ID = '8e4b2c1d-0f9a-4e7b-8c6d-5a4b3c2d1e0f';
const TOKEN = `hri_${'V'.repeat(20)}_${'k'.repeat(22)}`;
const CREATED_AT = '2026-12-08T10:15:30.123456Z';

const ORGANIZATION = { id: ORGANIZATION_ID, name: 'Acme Payments', role: 'owner', createdAt: CREATED_AT };
const MEMBER = { userId: USER_ID, email: 'chen@acme.example', displayName: 'Chen Wu', role: 'developer', joinedAt: CREATED_AT };
const INVITATION = {
  id: INVITATION_ID,
  email: 'chen@acme.example',
  role: 'developer',
  status: 'PENDING',
  createdAt: CREATED_AT,
  expiresAt: '2026-12-15T10:15:30Z',
  createdBy: { userId: USER_ID, email: 'ana@acme.example' },
  delivery: { status: 'QUEUED', updatedAt: CREATED_AT },
};

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let bff: Bff;
let call: ConsoleCaller;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

beforeEach(() => {
  consoleApi.requests.length = 0;
  consoleApi.answer = () => undefined;
  bff = testBff(oidc, { clock: new TestClock().now }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  call = (request) => bff.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-dal-1' });
});

function lastRequest(): { method: string | undefined; url: string | undefined; body: string } {
  const request = consoleApi.requests.at(-1);
  assert.ok(request, 'no console request');
  return request;
}

// ==================== ORGANIZATION TESTS ====================

describe('organizations', () => {
  test('givenOrganizationsWithExtraFields_whenListed_thenDtoFieldsOnly', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { organizations: [{ ...ORGANIZATION, internal: 'x' }] } });

    // When
    const result = await listOrganizations(call);

    // Then
    assert.deepEqual(result, { ok: true, value: [ORGANIZATION] });
    assert.deepEqual([lastRequest().method, lastRequest().url], ['GET', '/v1/console/organizations']);
  });

  test('givenNameOf120Emoji_whenListed_thenAcceptedAs120CodePointsAnd121Refused', async () => {
    // Given: the backend counts code points, so 120 emoji (240 UTF-16 units) is a valid name
    const name = '\u{1F680}'.repeat(120);
    consoleApi.answer = () => ({ status: 200, json: { organizations: [{ ...ORGANIZATION, name }] } });

    // When
    const accepted = await listOrganizations(call);
    consoleApi.answer = () => ({ status: 200, json: { organizations: [{ ...ORGANIZATION, name: `${name}\u{1F680}` }] } });
    const refused = listOrganizations(call);

    // Then
    assert.deepEqual(accepted, { ok: true, value: [{ ...ORGANIZATION, name }] });
    await assert.rejects(refused, (error: unknown) => isBackendError(error) && error.failure === 'invalid_response');
  });

  test('givenUpperCaseUuid_whenRead_thenLowerCasePathFromTheUuid', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: ORGANIZATION });

    // When
    const result = await getOrganization(call, ORGANIZATION_ID.toUpperCase());

    // Then
    assert.equal(result.ok, true);
    assert.equal(lastRequest().url, `/v1/console/organizations/${ORGANIZATION_ID}`);
  });

  const notUuids: ReadonlyArray<readonly [name: string, value: string]> = [
    ['givenPathTraversal_whenOrganizationRead_thenRefusedBeforeAnyRequest', '../me'],
    ['givenUuidWithQuery_whenOrganizationRead_thenRefusedBeforeAnyRequest', `${ORGANIZATION_ID}?x=1`],
    ['givenEmptyId_whenOrganizationRead_thenRefusedBeforeAnyRequest', ''],
  ];
  for (const [name, value] of notUuids) {
    test(name, async () => {
      // Given / When / Then
      await assert.rejects(getOrganization(call, value), TypeError);
      assert.equal(consoleApi.requests.length, 0);
    });
  }

  test('givenName_whenCreatedAndRenamed_thenJsonBodiesCarryTheNameOnly', async () => {
    // Given
    consoleApi.answer = ({ method }) => ({ status: method === 'POST' ? 201 : 200, json: ORGANIZATION });

    // When
    await createOrganization(call, 'Acme Payments');
    const created = lastRequest();
    await renameOrganization(call, ORGANIZATION_ID, 'Acme Pay');
    const renamed = lastRequest();

    // Then
    assert.deepEqual([created.method, created.url, JSON.parse(created.body)], ['POST', '/v1/console/organizations', { name: 'Acme Payments' }]);
    assert.deepEqual(
      [renamed.method, renamed.url, JSON.parse(renamed.body)],
      ['PATCH', `/v1/console/organizations/${ORGANIZATION_ID}`, { name: 'Acme Pay' }],
    );
  });

  test('givenFieldErrorsProblem_whenRenamed_thenProblemKeepsTheErrorsMap', async () => {
    // Given
    consoleApi.answer = () => ({ status: 400, problem: { detail: 'Request validation failed', errors: { name: 'size must be between 1 and 120' } } });

    // When
    const result = await renameOrganization(call, ORGANIZATION_ID, 'x');

    // Then
    assert.equal(result.ok, false);
    assert.deepEqual(result.ok ? null : result.problem.errors, { name: 'size must be between 1 and 120' });
  });
});

// ==================== MEMBER TESTS ====================

describe('members', () => {
  test('givenCursor_whenMembersListed_thenLimitSentAndCursorPassedUnchanged', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { members: [MEMBER], nextCursor: 'b3BhcXVl_Y3Vyc29y-2' } });

    // When
    const result = await listMembers(call, ORGANIZATION_ID, { limit: 50, cursor: 'Zmlyc3Q-cGFnZQ_1' });

    // Then
    assert.equal(lastRequest().url, `/v1/console/organizations/${ORGANIZATION_ID}/members?limit=50&cursor=Zmlyc3Q-cGFnZQ_1`);
    assert.deepEqual(result, { ok: true, value: { members: [MEMBER], nextCursor: 'b3BhcXVl_Y3Vyc29y-2' } });
  });

  test('givenFirstPage_whenMembersListed_thenLimitSentWithoutCursor', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { members: [], nextCursor: null } });

    // When
    await listMembers(call, ORGANIZATION_ID, { limit: 50 });

    // Then
    assert.equal(lastRequest().url, `/v1/console/organizations/${ORGANIZATION_ID}/members?limit=50`);
  });

  const badPages: ReadonlyArray<readonly [name: string, page: { limit: number; cursor?: string }]> = [
    ['givenCursorWithQuerySyntax_whenMembersListed_thenRefusedBeforeAnyRequest', { limit: 50, cursor: 'a&limit=100' }],
    ['givenOverlongCursor_whenMembersListed_thenRefusedBeforeAnyRequest', { limit: 50, cursor: 'a'.repeat(129) }],
    ['givenLimitAbove100_whenMembersListed_thenRefusedBeforeAnyRequest', { limit: 101 }],
    ['givenFractionalLimit_whenMembersListed_thenRefusedBeforeAnyRequest', { limit: 2.5 }],
  ];
  for (const [name, page] of badPages) {
    test(name, async () => {
      // Given / When / Then
      await assert.rejects(listMembers(call, ORGANIZATION_ID, page), TypeError);
      assert.equal(consoleApi.requests.length, 0);
    });
  }

  test('givenMalformedNextCursor_whenMembersListed_thenInvalidResponse', async () => {
    // Given: a nextCursor the console never writes cannot become a link
    consoleApi.answer = () => ({ status: 200, json: { members: [MEMBER], nextCursor: 'a b' } });

    // When / Then
    await assert.rejects(listMembers(call, ORGANIZATION_ID, { limit: 50 }), (error: unknown) => isBackendError(error));
  });

  test('givenRoleChangeAndRemoval_whenSent_thenPatchWithRoleAndDeleteWithoutBody', async () => {
    // Given
    consoleApi.answer = ({ method }) => (method === 'PATCH' ? { status: 200, json: { ...MEMBER, role: 'viewer' } } : { status: 204 });

    // When
    const changed = await changeMemberRole(call, ORGANIZATION_ID, USER_ID, 'viewer');
    const patch = lastRequest();
    const removed = await removeMember(call, ORGANIZATION_ID, USER_ID);
    const deletion = lastRequest();

    // Then
    assert.deepEqual(changed, { ok: true, value: { ...MEMBER, role: 'viewer' } });
    assert.deepEqual([patch.method, patch.url, JSON.parse(patch.body)], ['PATCH', `/v1/console/organizations/${ORGANIZATION_ID}/members/${USER_ID}`, { role: 'viewer' }]);
    assert.deepEqual(removed, { ok: true, value: undefined });
    assert.deepEqual([deletion.method, deletion.url, deletion.body], ['DELETE', `/v1/console/organizations/${ORGANIZATION_ID}/members/${USER_ID}`, '']);
  });
});

// ==================== INVITATION TESTS ====================

describe('invitations', () => {
  test('givenCreatedInvitation_whenCreated_thenDtoWithoutLinkOrCreatorId', async () => {
    // Given: since docs/EMAIL_PLAN.md E3 the accept link goes to the invitee by email only
    consoleApi.answer = () => ({ status: 201, json: { invitation: INVITATION } });

    // When
    const result = await createInvitation(call, ORGANIZATION_ID, { email: 'chen@acme.example', role: 'developer' });

    // Then
    assert.deepEqual(result, {
      ok: true,
      value: {
        invitation: {
          id: INVITATION_ID,
          email: 'chen@acme.example',
          role: 'developer',
          status: 'PENDING',
          createdAt: CREATED_AT,
          expiresAt: '2026-12-15T10:15:30Z',
          createdByEmail: 'ana@acme.example',
          delivery: 'QUEUED',
        },
      },
    });
    assert.deepEqual(JSON.parse(lastRequest().body), { email: 'chen@acme.example', role: 'developer' });
  });

  test('givenOlderBackendWithoutDelivery_whenCreated_thenInvalidResponse', async () => {
    // Given: a backend from before E3 (the BFF and the backend deploy together, D-E20)
    const older: Record<string, unknown> = { ...INVITATION };
    delete older['delivery'];
    consoleApi.answer = () => ({ status: 201, json: { invitation: older, acceptUrl: `${DASHBOARD_ORIGIN}/invitations/accept#token=${TOKEN}` } });

    // When / Then
    await assert.rejects(
      createInvitation(call, ORGANIZATION_ID, { email: 'chen@acme.example', role: 'developer' }),
      (error: unknown) => isBackendError(error),
    );
  });

  test('givenEveryDeliveryState_whenListed_thenEachStatusKept', async () => {
    // Given
    const statuses = ['QUEUED', 'SENT', 'FAILED', 'NOT_SENT'] as const;
    consoleApi.answer = () => ({
      status: 200,
      json: {
        invitations: statuses.map((status) => ({ ...INVITATION, delivery: { status, updatedAt: status === 'NOT_SENT' ? null : CREATED_AT } })),
        nextCursor: null,
      },
    });

    // When
    const page = await listInvitations(call, ORGANIZATION_ID, { limit: 50 });

    // Then
    assert.deepEqual(page.ok ? page.value.invitations.map((invitation) => invitation.delivery) : [], [...statuses]);
  });

  test('givenUnknownDeliveryState_whenListed_thenInvalidResponse', async () => {
    // Given
    consoleApi.answer = () => ({
      status: 200,
      json: { invitations: [{ ...INVITATION, delivery: { status: 'BOUNCED', updatedAt: CREATED_AT } }], nextCursor: null },
    });

    // When / Then
    await assert.rejects(listInvitations(call, ORGANIZATION_ID, { limit: 50 }), (error: unknown) => isBackendError(error));
  });

  test('givenInvitationPage_whenListedAndRevoked_thenKeysetQueryAndDelete', async () => {
    // Given
    consoleApi.answer = ({ method }) =>
      method === 'GET' ? { status: 200, json: { invitations: [INVITATION], nextCursor: null } } : { status: 204 };

    // When
    const page = await listInvitations(call, ORGANIZATION_ID, { limit: 50 });
    const listed = lastRequest();
    await revokeInvitation(call, ORGANIZATION_ID, INVITATION_ID);
    const revoked = lastRequest();

    // Then
    assert.equal(page.ok ? page.value.invitations.length : -1, 1);
    assert.equal(listed.url, `/v1/console/organizations/${ORGANIZATION_ID}/invitations?limit=50`);
    assert.deepEqual([revoked.method, revoked.url], ['DELETE', `/v1/console/organizations/${ORGANIZATION_ID}/invitations/${INVITATION_ID}`]);
  });

  test('givenStashedToken_whenAccepted_thenTokenOnlyInTheJsonBody', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { organizationId: ORGANIZATION_ID, organizationName: 'Globex Billing', role: 'developer' } });

    // When
    const result = await acceptInvitation(call, TOKEN);

    // Then
    assert.deepEqual(result, { ok: true, value: { organizationId: ORGANIZATION_ID, organizationName: 'Globex Billing', role: 'developer' } });
    assert.deepEqual([lastRequest().method, lastRequest().url], ['POST', '/v1/console/invitations/accept']);
    assert.ok(!(lastRequest().url ?? '').includes(TOKEN));
    assert.deepEqual(JSON.parse(lastRequest().body), { token: TOKEN });
  });

  test('givenMalformedToken_whenAccepted_thenRefusedBeforeAnyRequest', async () => {
    // Given / When / Then
    await assert.rejects(acceptInvitation(call, 'hri_short'), TypeError);
    assert.equal(consoleApi.requests.length, 0);
  });
});

// ==================== PAGE DECISION TESTS ====================

describe('page decisions', () => {
  const problem = (status: number, type = 'about:blank', detail: string | null = null): BackendProblem => ({
    status,
    type,
    title: 'x',
    detail,
  });

  const decisions: ReadonlyArray<readonly [name: string, input: BackendProblem, expected: ReturnType<typeof pageProblem>]> = [
    ['givenNotFound_whenMapped_thenNotFoundWithoutHint', problem(404), { kind: 'not-found' }],
    ['givenEmailNotVerified_whenMapped_thenVerifyEmail', problem(403, 'urn:hookrelay:problem:email-not-verified'), { kind: 'verify-email' }],
    ['givenInsufficientRole_whenMapped_thenForbidden', problem(403, 'urn:hookrelay:problem:insufficient-role'), { kind: 'forbidden' }],
    ['givenInvalidCursor_whenMapped_thenInvalidCursor', problem(400, 'about:blank', 'Invalid cursor'), { kind: 'invalid-cursor' }],
    ['givenRateLimited_whenMapped_thenRetryAfterKept', { ...problem(429), retryAfterSeconds: 40 }, { kind: 'rate-limited', retryAfterSeconds: 40 }],
    ['givenUnavailable_whenMapped_thenRetryAfterKept', { ...problem(503), retryAfterSeconds: 5 }, { kind: 'unavailable', retryAfterSeconds: 5 }],
    ['givenServerError_whenMapped_thenUnexpectedError', problem(500), { kind: 'error' }],
  ];
  for (const [name, input, expected] of decisions) {
    test(name, () => {
      // Given / When
      const decision = pageProblem(input);

      // Then
      assert.deepEqual(decision, expected);
    });
  }

  const verification: ReadonlyArray<readonly [name: string, path: string, verified: boolean, expected: string | null]> = [
    ['givenUnverifiedUser_whenDashboardPathRendered_thenRedirectedToVerifyEmail', '/organizations', false, '/verify-email'],
    ['givenUnverifiedUser_whenMembersPathRendered_thenRedirectedToVerifyEmail', `/organizations/${ORGANIZATION_ID}/members?limit=50`, false, '/verify-email'],
    ['givenUnverifiedUser_whenAccountPathRendered_thenNotRedirected', '/account', false, null],
    ['givenUnverifiedUser_whenVerifyEmailRendered_thenNotRedirected', '/verify-email', false, null],
    ['givenUnverifiedUser_whenAccountSubpathRendered_thenRedirected', '/account/x', false, '/verify-email'],
    ['givenVerifiedUser_whenDashboardPathRendered_thenNotRedirected', '/organizations', true, null],
  ];
  for (const [name, path, verified, expected] of verification) {
    test(name, () => {
      // Given / When
      const target = emailVerificationRedirect(path, verified);

      // Then
      assert.equal(target, expected);
    });
  }
});
