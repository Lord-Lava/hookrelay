import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { BackendError } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { acceptStashedInvitation } from '#server/invitations/accept.ts';
import type { AcceptRequest } from '#server/invitations/accept.ts';
import { Session } from '#server/session/store.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeAnswer, FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The accept action of docs/FRONTEND_PLAN.md F.4 H.3 (invitations/accept/actions.ts is its Next.js
// adapter) with the real backend client against a fake console API: the stash entry is deleted
// whenever acceptance is attempted, after success as after every failure.

const ORGANIZATION_ID = '3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44';
const TOKEN = `hri_${'Q'.repeat(21)}_${'r'.repeat(21)}`;

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let bff: Bff;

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
});

const session = new Session('hash', 'subject-1', 0, {
  accessToken: 'access-token-value',
  accessTokenExpiresAt: Number.MAX_SAFE_INTEGER,
  refreshToken: 'refresh-token-value',
  refreshTokenExpiresAt: Number.MAX_SAFE_INTEGER,
  idToken: 'id-token-value',
});

function acceptRequest(inviteCookie: string | undefined, signedIn = true): AcceptRequest {
  const call: ConsoleCaller = (request) => bff.backend.call({ ...request, accessToken: session.accessToken, requestId: 'req-accept-1' });
  return { session: signedIn ? session : null, inviteCookie, requestId: 'req-accept-1', callerOf: () => Promise.resolve(call) };
}

function answerAccept(answer: FakeAnswer): void {
  consoleApi.answer = ({ method, url }) => (method === 'POST' && url === '/v1/console/invitations/accept' ? answer : undefined);
}

// ==================== SUCCESS TESTS ====================

describe('acceptStashedInvitation', () => {
  test('givenStashedToken_whenAccepted_thenJoinedAndEntryDeleted', async () => {
    // Given
    const id = bff.invitations.put(TOKEN);
    answerAccept({ status: 200, json: { organizationId: ORGANIZATION_ID, organizationName: 'Globex Billing', role: 'developer' } });

    // When
    const attempt = await acceptStashedInvitation(bff.invitations, acceptRequest(id));

    // Then
    assert.deepEqual(attempt, { kind: 'joined', organizationId: ORGANIZATION_ID, log: 'ok', status: 200 });
    assert.deepEqual(JSON.parse(consoleApi.requests.at(-1)?.body ?? '{}'), { token: TOKEN });
    assert.equal(bff.invitations.has(id), false);
    assert.equal(bff.invitations.size, 0);
  });

  // ==================== FAILURE TESTS ====================

  const failures: ReadonlyArray<readonly [name: string, answer: FakeAnswer, expected: unknown]> = [
    ['givenInvalidInvitation_whenAccepted_thenInvalidAndEntryDeleted', { status: 404, problem: {} }, { kind: 'invalid' }],
    [
      'givenOtherEmailAddress_whenAccepted_thenEmailMismatchAndEntryDeleted',
      { status: 403, problem: { type: 'urn:hookrelay:problem:invitation-email-mismatch' } },
      { kind: 'email-mismatch' },
    ],
    [
      'givenRateLimited_whenAccepted_thenRetryAfterKeptAndEntryDeleted',
      { status: 429, problem: {}, retryAfter: '17' },
      { kind: 'rate-limited', retryAfterSeconds: 17 },
    ],
    ['givenServerError_whenAccepted_thenErrorWithRequestIdAndEntryDeleted', { status: 500, problem: {} }, { kind: 'error', requestId: 'req-accept-1' }],
  ];
  for (const [name, answer, expected] of failures) {
    test(name, async () => {
      // Given
      const id = bff.invitations.put(TOKEN);
      answerAccept(answer);

      // When
      const attempt = await acceptStashedInvitation(bff.invitations, acceptRequest(id));

      // Then
      assert.equal(attempt.kind, 'refused');
      assert.deepEqual(attempt.kind === 'refused' ? attempt.outcome : null, expected);
      assert.equal(bff.invitations.has(id), false);
      assert.equal(bff.invitations.size, 0);
    });
  }

  test('givenBackendUnavailable_whenAccepted_thenErrorAndEntryDeleted', async () => {
    // Given: the backend client fails as it does when the backend cannot be reached
    const id = bff.invitations.put(TOKEN);
    const failing: ConsoleCaller = () => Promise.reject(new BackendError('unavailable'));

    // When
    const attempt = await acceptStashedInvitation(bff.invitations, { ...acceptRequest(id), callerOf: () => Promise.resolve(failing) });

    // Then
    assert.deepEqual(attempt, { kind: 'refused', outcome: { kind: 'error', requestId: 'req-accept-1' }, log: 'backend_error', status: 502 });
    assert.equal(bff.invitations.size, 0);
  });

  test('givenAcceptedOnce_whenAcceptedAgain_thenNoTokenAndNoSecondBackendCall', async () => {
    // Given
    const id = bff.invitations.put(TOKEN);
    answerAccept({ status: 404, problem: {} });
    await acceptStashedInvitation(bff.invitations, acceptRequest(id));
    const calls = consoleApi.requests.length;

    // When
    const attempt = await acceptStashedInvitation(bff.invitations, acceptRequest(id));

    // Then
    assert.deepEqual(attempt, { kind: 'refused', outcome: { kind: 'no-token' }, log: 'invalid_request', status: 400 });
    assert.equal(consoleApi.requests.length, calls);
  });

  test('givenNoSession_whenAccepted_thenSignedOutAndEntryKept', async () => {
    // Given: the user signs in and comes back; the entry is kept for that
    const id = bff.invitations.put(TOKEN);

    // When
    const attempt = await acceptStashedInvitation(bff.invitations, acceptRequest(id, false));

    // Then
    assert.deepEqual(attempt, { kind: 'refused', outcome: { kind: 'signed-out' }, log: 'invalid_request', status: 401 });
    assert.equal(bff.invitations.has(id), true);
    assert.equal(consoleApi.requests.length, 0);
  });
});
