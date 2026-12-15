import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { createEndpointFromForm, replayFromForm, rotateSecretFromPath } from '#server/dal/endpoint-actions.ts';
import type { OperationActionContext } from '#server/dal/endpoint-actions.ts';
import { actionEntry } from '#server/log.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';
import { brand } from '#lib/brand.ts';

// The decisions of the Server Actions that disclose a signing secret or start a replay
// (docs/FRONTEND_PLAN.md F.6 H.4 and H.5), run with the BFF's real logger and backend client
// against a fake console API: the secret is in the result and in no log line; each action writes
// one line with its outcome and status; a replay sends the form's Idempotency-Key, and the same key
// twice is "already started".

const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';
const ENDPOINT_ID = '7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f';
const DELIVERY_ID = '5a0c3f72-1b2c-4d3e-8f4a-5b6c7d8e9f0a';
const CREATED_AT = '2026-12-08T10:15:30.123456Z';
const SECRET = 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=';
const KEY = '0f8e7d6c-5b4a-4938-8271-605f4e3d2c1b';

let oidc: FakeOidc;
let consoleApi: FakeConsole;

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
});

/** The action's context with the BFF's real logger, whose JSON lines land in `lines`. */
function loggedContext(lines: string[]): OperationActionContext {
  const logged = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
  return {
    call: (request) => logged.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-ops-6' }),
    requestId: 'req-ops-6',
    log: (outcome, status) => logged.log.request(actionEntry(outcome, status, 'req-ops-6', 0)),
  };
}

function logged(lines: readonly string[]): unknown[] {
  return lines.map((line) => {
    const entry = JSON.parse(line) as { event?: unknown; route?: unknown; outcome?: unknown; status?: unknown };
    return [entry.event, entry.route, entry.outcome, entry.status];
  });
}

function form(entries: Record<string, string>): FormData {
  const data = new FormData();
  for (const [name, value] of Object.entries(entries)) {
    data.set(name, value);
  }
  return data;
}

const IDS = { projectId: PROJECT_ID, resourceId: ENDPOINT_ID };
const DELIVERY_IDS = { projectId: PROJECT_ID, resourceId: DELIVERY_ID };

// ==================== SIGNING SECRET TESTS ====================

describe('endpoint creation and rotation actions', () => {
  test('givenEndpointCreated_whenCreationActionRuns_thenSecretInResultAndInNoLogLine', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({
      status: 201,
      json: { id: ENDPOINT_ID, projectId: PROJECT_ID, url: 'https://hooks.globex.example/in', description: null, signingSecret: SECRET, enabled: true, createdAt: CREATED_AT, updatedAt: CREATED_AT },
    });

    // When
    const state = await createEndpointFromForm(loggedContext(lines), PROJECT_ID, form({ url: 'https://hooks.globex.example/in', description: '' }));

    // Then: the secret in the result; the action's one log line holds neither it nor its key part
    assert.deepEqual(state, { status: 'success', created: { id: ENDPOINT_ID, url: 'https://hooks.globex.example/in', signingSecret: SECRET } });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'ok', 201]]);
    assert.ok(lines.every((line) => !line.includes(SECRET) && !line.includes(SECRET.slice('whsec_'.length))));
    assert.deepEqual(JSON.parse(consoleApi.requests.at(-1)?.body ?? '{}'), { url: 'https://hooks.globex.example/in', description: null });
  });

  test('givenUrlRejectedByBackend_whenCreationActionRuns_thenUrlFieldErrorAndBackendStatusLogged', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 400, problem: { detail: 'Invalid URL' } });

    // When
    const state = await createEndpointFromForm(loggedContext(lines), PROJECT_ID, form({ url: 'https://10.0.0.1/hook', description: 'internal' }));

    // Then
    assert.equal(state.created, undefined);
    assert.deepEqual(state.fieldErrors, { url: `Enter an HTTPS URL that ${brand.productName} may call.` });
    assert.deepEqual(state.values, { url: 'https://10.0.0.1/hook', description: 'internal' });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'backend_error', 400]]);
  });

  const refused: ReadonlyArray<readonly [name: string, projectId: string | null, url: string]> = [
    ['givenPathWithoutProject_whenCreationActionRuns_thenRefusedWithoutRequest', null, 'https://hooks.globex.example/in'],
    ['givenHttpUrl_whenCreationActionRuns_thenRefusedWithoutRequest', PROJECT_ID, 'http://hooks.globex.example/in'],
  ];
  for (const [name, projectId, url] of refused) {
    test(name, async () => {
      // Given
      const lines: string[] = [];

      // When
      const state = await createEndpointFromForm(loggedContext(lines), projectId, form({ url, description: '' }));

      // Then
      assert.equal(state.status, 'error');
      assert.equal(consoleApi.requests.length, 0);
      assert.deepEqual(logged(lines), [['bff_request', 'action', 'invalid_request', 400]]);
    });
  }

  test('givenSecretRotated_whenRotationActionRuns_thenNewSecretInResultAndInNoLogLine', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({
      status: 200,
      json: { id: ENDPOINT_ID, projectId: PROJECT_ID, url: 'https://hooks.globex.example/in', signingSecret: SECRET, enabled: true, updatedAt: CREATED_AT },
    });

    // When
    const state = await rotateSecretFromPath(loggedContext(lines), IDS);

    // Then
    assert.deepEqual(state, { status: 'success', rotated: { url: 'https://hooks.globex.example/in', signingSecret: SECRET } });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'ok', 200]]);
    assert.ok(lines.every((line) => !line.includes(SECRET.slice('whsec_'.length))));
    assert.equal(consoleApi.requests.at(-1)?.url, `/v1/console/projects/${PROJECT_ID}/endpoints/${ENDPOINT_ID}/rotate-secret`);
  });

  test('givenRotationQuotaUsed_whenRotationActionRuns_thenWaitSentenceAndNoSecret', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 429, problem: { type: 'urn:hookrelay:problem:console-rate-limited' }, retryAfter: '30' });

    // When
    const state = await rotateSecretFromPath(loggedContext(lines), IDS);

    // Then
    assert.deepEqual(state, { status: 'error', message: 'Too many requests. Try again in 30 seconds.', values: {} });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'backend_error', 429]]);
  });
});

// ==================== REPLAY TESTS ====================

describe('replay action', () => {
  test('givenDeadLetteredDelivery_whenReplayActionRuns_thenIdempotencyKeySentAndReplayStarted', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 202, json: { deliveryId: DELIVERY_ID, cycleNumber: 1, replayed: true, replayedAt: CREATED_AT } });

    // When
    const outcome = await replayFromForm(loggedContext(lines), DELIVERY_IDS, form({ idempotencyKey: KEY, reason: 'ops-ticket-4711' }));

    // Then
    assert.deepEqual(outcome, { kind: 'started', cycleNumber: 1 });
    assert.equal(consoleApi.requests.at(-1)?.idempotencyKey, KEY);
    assert.deepEqual(JSON.parse(consoleApi.requests.at(-1)?.body ?? '{}'), { reason: 'ops-ticket-4711' });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'ok', 202]]);
  });

  test('givenSameFormTwice_whenReplayActionRuns_thenSameKeyAndAlreadyStarted', async () => {
    // Given: the backend's answers to the same key and reason, first 202 then 200
    const lines: string[] = [];
    let calls = 0;
    consoleApi.answer = () => {
      calls += 1;
      return { status: calls === 1 ? 202 : 200, json: { deliveryId: DELIVERY_ID, cycleNumber: 1, replayed: calls === 1, replayedAt: CREATED_AT } };
    };
    const context = loggedContext(lines);

    // When
    const first = await replayFromForm(context, DELIVERY_IDS, form({ idempotencyKey: KEY, reason: '' }));
    const second = await replayFromForm(context, DELIVERY_IDS, form({ idempotencyKey: KEY, reason: '' }));

    // Then
    assert.deepEqual([first, second], [
      { kind: 'started', cycleNumber: 1 },
      { kind: 'already-started', cycleNumber: 1 },
    ]);
    assert.deepEqual(consoleApi.requests.map((request) => [request.idempotencyKey, request.body]), [
      [KEY, ''],
      [KEY, ''],
    ]);
    assert.deepEqual(logged(lines), [
      ['bff_request', 'action', 'ok', 202],
      ['bff_request', 'action', 'ok', 200],
    ]);
  });

  test('givenDisabledEndpoint_whenReplayActionRuns_thenConflictSentenceAndEndpointOffered', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 409, problem: { detail: "The delivery's endpoint is disabled; enable it before replaying" } });

    // When
    const outcome = await replayFromForm(loggedContext(lines), DELIVERY_IDS, form({ idempotencyKey: KEY, reason: '' }));

    // Then
    assert.deepEqual(outcome, { kind: 'refused', tone: 'danger', message: "The delivery's endpoint is disabled; enable it before replaying.", endpointDisabled: true });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'backend_error', 409]]);
  });

  test('givenPathOfAnotherPage_whenReplayActionRuns_thenRefusedWithoutRequest', async () => {
    // Given
    const lines: string[] = [];

    // When
    const outcome = await replayFromForm(loggedContext(lines), null, form({ idempotencyKey: KEY, reason: '' }));

    // Then
    assert.equal(outcome.kind, 'refused');
    assert.equal(consoleApi.requests.length, 0);
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'invalid_request', 400]]);
  });
});
