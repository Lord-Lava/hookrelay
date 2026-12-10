import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { isBackendError } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import { createApiKeyFromForm } from '#server/dal/api-key-actions.ts';
import type { ApiKeyActionContext } from '#server/dal/api-key-actions.ts';
import { API_KEY_PAGE_LIMIT, createApiKey, listApiKeys, revokeApiKey } from '#server/dal/apiKeys.ts';
import { createProject, getProject, listProjects, renameProject } from '#server/dal/projects.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { actionEntry } from '#server/log.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The project and API-key DAL of step F.5 (docs/FRONTEND_PLAN.md F.5 D and F) with the real backend
// client against a fake console API: paths from validated UUIDs only, the keyset query with an
// explicit limit and the includeRevoked filter, display DTOs field by field (never a hash or a
// secret from a list), and the secret of a new key only from the 201 that created it.

const ORGANIZATION_ID = '3f2a9c1e-5b7d-4e61-9a0c-2d8f6b1e7a44';
const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';
const API_KEY_ID = 'c2d07a91-8e6f-4a5b-9c3d-2e1f0a9b8c7d';
const USER_ID = '5d1c0e2a-7b3f-4a6e-9c8d-1f2e3a4b5c6d';
const CREATED_AT = '2026-12-08T10:15:30.123456Z';
const PREFIX = 'Q7mZx2Lk9pTb';
const SECRET = `hr_live_${PREFIX}_V8tqf3J6m9aGkZx0q1Wl2bN4cYp7rS5uE_hDiK-oLwA`;

const PROJECT = { id: PROJECT_ID, organizationId: ORGANIZATION_ID, name: 'checkout-api', environment: 'production', createdAt: CREATED_AT };
const API_KEY = {
  id: API_KEY_ID,
  name: 'orders service',
  keyPrefix: PREFIX,
  createdAt: CREATED_AT,
  createdBy: { userId: USER_ID, email: 'chen@acme.example' },
  lastUsedAt: null,
  revokedAt: null,
  revokedBy: null,
};
const API_KEY_VIEW = {
  id: API_KEY_ID,
  name: 'orders service',
  keyPrefix: PREFIX,
  createdAt: CREATED_AT,
  createdBy: { email: 'chen@acme.example' },
  lastUsedAt: null,
  revokedAt: null,
  revokedBy: null,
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
  call = (request) => bff.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-dal-5' });
});

function lastRequest(): { method: string | undefined; url: string | undefined; body: string } {
  const request = consoleApi.requests.at(-1);
  assert.ok(request, 'no console request');
  return request;
}

// ==================== PROJECT TESTS ====================

describe('projects', () => {
  test('givenProjectsWithExtraFields_whenListed_thenDtoFieldsOnly', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { projects: [{ ...PROJECT, internal: 'x' }] } });

    // When
    const result = await listProjects(call, ORGANIZATION_ID);

    // Then
    assert.deepEqual(result, { ok: true, value: [PROJECT] });
    assert.deepEqual([lastRequest().method, lastRequest().url], ['GET', `/v1/console/organizations/${ORGANIZATION_ID}/projects`]);
  });

  test('givenUpperCaseProjectId_whenRead_thenLowerCasePathAndOrganizationIdInDto', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: PROJECT });

    // When
    const result = await getProject(call, PROJECT_ID.toUpperCase());

    // Then: the shell takes the organization from this DTO
    assert.deepEqual(result, { ok: true, value: PROJECT });
    assert.equal(lastRequest().url, `/v1/console/projects/${PROJECT_ID}`);
  });

  test('givenProjectOfAnotherOrganization_whenRead_thenNotFoundProblemPassedThrough', async () => {
    // Given
    consoleApi.answer = () => ({ status: 404, problem: { detail: 'Project not found' } });

    // When
    const result = await getProject(call, PROJECT_ID);

    // Then
    assert.equal(result.ok ? 0 : result.problem.status, 404);
  });

  const notUuids: ReadonlyArray<readonly [name: string, value: string]> = [
    ['givenPathTraversal_whenProjectRead_thenRefusedBeforeAnyRequest', '../organizations'],
    ['givenUuidWithSuffix_whenProjectRead_thenRefusedBeforeAnyRequest', `${PROJECT_ID}/api-keys`],
    ['givenEmptyId_whenProjectRead_thenRefusedBeforeAnyRequest', ''],
  ];
  for (const [name, value] of notUuids) {
    test(name, async () => {
      // Given / When / Then
      await assert.rejects(getProject(call, value), TypeError);
      assert.equal(consoleApi.requests.length, 0);
    });
  }

  test('givenNameAndEnvironment_whenCreatedAndRenamed_thenBodiesCarryOnlyTheseFields', async () => {
    // Given
    consoleApi.answer = ({ method }) => ({ status: method === 'POST' ? 201 : 200, json: PROJECT });

    // When
    await createProject(call, ORGANIZATION_ID, { name: 'checkout-api', environment: 'production' });
    const created = lastRequest();
    await renameProject(call, PROJECT_ID, 'checkout');
    const renamed = lastRequest();

    // Then
    assert.deepEqual(
      [created.method, created.url, JSON.parse(created.body)],
      ['POST', `/v1/console/organizations/${ORGANIZATION_ID}/projects`, { name: 'checkout-api', environment: 'production' }],
    );
    assert.deepEqual([renamed.method, renamed.url, JSON.parse(renamed.body)], ['PATCH', `/v1/console/projects/${PROJECT_ID}`, { name: 'checkout' }]);
  });

  test('givenNameOf120AstralCharacters_whenRead_thenAcceptedAsTheBackendCountsCodePoints', async () => {
    // Given: 120 code points, 240 UTF-16 units
    const name = '🚀'.repeat(120);
    consoleApi.answer = () => ({ status: 200, json: { ...PROJECT, name } });

    // When
    const result = await getProject(call, PROJECT_ID);

    // Then
    assert.equal(result.ok ? result.value.name : null, name);
  });

  const invalid: ReadonlyArray<readonly [name: string, project: Record<string, unknown>]> = [
    ['givenUnknownEnvironment_whenRead_thenInvalidResponse', { ...PROJECT, environment: 'qa' }],
    ['givenNameOf121Characters_whenRead_thenInvalidResponse', { ...PROJECT, name: 'a'.repeat(121) }],
    ['givenOrganizationIdNotUuid_whenRead_thenInvalidResponse', { ...PROJECT, organizationId: '../me' }],
  ];
  for (const [name, project] of invalid) {
    test(name, async () => {
      // Given
      consoleApi.answer = () => ({ status: 200, json: project });

      // When / Then
      await assert.rejects(getProject(call, PROJECT_ID), (error: unknown) => isBackendError(error));
    });
  }
});

// ==================== API KEY TESTS ====================

describe('API keys', () => {
  test('givenCursorAndRevokedShown_whenListed_thenLimitCursorAndFilterSent', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { apiKeys: [API_KEY], nextCursor: 'b3BhcXVl_Y3Vyc29y-2' } });

    // When
    const result = await listApiKeys(call, PROJECT_ID, { limit: API_KEY_PAGE_LIMIT, cursor: 'Zmlyc3Q-cGFnZQ_1', includeRevoked: true });

    // Then
    assert.equal(lastRequest().url, `/v1/console/projects/${PROJECT_ID}/api-keys?limit=50&cursor=Zmlyc3Q-cGFnZQ_1&includeRevoked=true`);
    assert.deepEqual(result, { ok: true, value: { apiKeys: [API_KEY_VIEW], nextCursor: 'b3BhcXVl_Y3Vyc29y-2' } });
  });

  test('givenFirstPageOfActiveKeys_whenListed_thenIncludeRevokedFalseSentExplicitly', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { apiKeys: [], nextCursor: null } });

    // When
    await listApiKeys(call, PROJECT_ID, { limit: API_KEY_PAGE_LIMIT, includeRevoked: false });

    // Then
    assert.equal(lastRequest().url, `/v1/console/projects/${PROJECT_ID}/api-keys?limit=50&includeRevoked=false`);
  });

  test('givenListItemWithHashAndSecretFields_whenListed_thenMetadataOnlyAndCreatorIdDropped', async () => {
    // Given: fields the contract never sends must not reach a page
    consoleApi.answer = () => ({ status: 200, json: { apiKeys: [{ ...API_KEY, keyHash: 'a'.repeat(64), secret: SECRET }], nextCursor: null } });

    // When
    const result = await listApiKeys(call, PROJECT_ID, { limit: API_KEY_PAGE_LIMIT, includeRevoked: false });

    // Then
    assert.deepEqual(result, { ok: true, value: { apiKeys: [API_KEY_VIEW], nextCursor: null } });
    assert.ok(!JSON.stringify(result).includes(SECRET));
  });

  test('givenOperatorKeyRevokedByDeletedUser_whenListed_thenNullCreatorAndRevokerWithoutEmail', async () => {
    // Given
    const revokedAt = '2026-12-09T08:00:00Z';
    consoleApi.answer = () => ({
      status: 200,
      json: { apiKeys: [{ ...API_KEY, createdBy: null, revokedAt, revokedBy: { userId: USER_ID, email: null } }], nextCursor: null },
    });

    // When
    const result = await listApiKeys(call, PROJECT_ID, { limit: API_KEY_PAGE_LIMIT, includeRevoked: true });

    // Then
    assert.deepEqual(result.ok ? result.value.apiKeys[0] : null, { ...API_KEY_VIEW, createdBy: null, revokedAt, revokedBy: { email: null } });
  });

  const badPages: ReadonlyArray<readonly [name: string, page: { limit: number; cursor?: string }]> = [
    ['givenCursorWithQuerySyntax_whenKeysListed_thenRefusedBeforeAnyRequest', { limit: 50, cursor: 'a&includeRevoked=true' }],
    ['givenLimitZero_whenKeysListed_thenRefusedBeforeAnyRequest', { limit: 0 }],
  ];
  for (const [name, page] of badPages) {
    test(name, async () => {
      // Given / When / Then
      await assert.rejects(listApiKeys(call, PROJECT_ID, { ...page, includeRevoked: false }), TypeError);
      assert.equal(consoleApi.requests.length, 0);
    });
  }

  test('givenName_whenKeyCreated_thenNameOnlySentAndSecretWithMetadataReturned', async () => {
    // Given
    consoleApi.answer = () => ({ status: 201, json: { apiKey: API_KEY, secret: SECRET } });

    // When
    const result = await createApiKey(call, PROJECT_ID, 'orders service');

    // Then
    assert.deepEqual(result, { ok: true, value: { apiKey: API_KEY_VIEW, secret: SECRET } });
    assert.deepEqual([lastRequest().method, lastRequest().url, JSON.parse(lastRequest().body)], [
      'POST',
      `/v1/console/projects/${PROJECT_ID}/api-keys`,
      { name: 'orders service' },
    ]);
  });

  const foreignSecrets: ReadonlyArray<readonly [name: string, secret: string]> = [
    ['givenSecretOfAnotherPrefix_whenKeyCreated_thenInvalidResponse', `hr_live_AAAAAAAAAAAA_${'V'.repeat(43)}`],
    ['givenSecretWithShortTail_whenKeyCreated_thenInvalidResponse', `hr_live_${PREFIX}_short`],
    ['givenSecretWithOtherScheme_whenKeyCreated_thenInvalidResponse', `hr_test_${PREFIX}_${'V'.repeat(43)}`],
  ];
  for (const [name, secret] of foreignSecrets) {
    test(name, async () => {
      // Given
      consoleApi.answer = () => ({ status: 201, json: { apiKey: API_KEY, secret } });

      // When / Then
      await assert.rejects(createApiKey(call, PROJECT_ID, 'orders service'), (error: unknown) => isBackendError(error));
    });
  }

  test('givenKeyLimitReached_whenKeyCreated_thenTypedProblemPassedThrough', async () => {
    // Given
    consoleApi.answer = () => ({ status: 409, problem: { type: 'urn:hookrelay:problem:api-key-limit-reached', detail: 'API key limit reached' } });

    // When
    const result = await createApiKey(call, PROJECT_ID, 'orders service');

    // Then
    assert.deepEqual(result.ok ? null : [result.problem.status, result.problem.type], [409, 'urn:hookrelay:problem:api-key-limit-reached']);
  });

  test('givenKey_whenRevoked_thenDeleteWithoutBody', async () => {
    // Given
    consoleApi.answer = () => ({ status: 204 });

    // When
    const result = await revokeApiKey(call, PROJECT_ID, API_KEY_ID);

    // Then
    assert.deepEqual(result, { ok: true, value: undefined });
    assert.deepEqual([lastRequest().method, lastRequest().url, lastRequest().body], ['DELETE', `/v1/console/projects/${PROJECT_ID}/api-keys/${API_KEY_ID}`, '']);
  });

  test('givenKeyIdNotUuid_whenRevoked_thenRefusedBeforeAnyRequest', async () => {
    // Given / When / Then
    assert.throws(() => revokeApiKey(call, PROJECT_ID, `${API_KEY_ID}?x=1`), TypeError);
    assert.equal(consoleApi.requests.length, 0);
  });
});

// ==================== CREATION ACTION TESTS ====================

describe('API key creation action', () => {
  /** The action's context with the BFF's real logger, whose JSON lines land in `lines`. */
  function loggedContext(lines: string[]): ApiKeyActionContext {
    const logged = testBff(oidc, { clock: new TestClock().now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
    return {
      call: (request) => logged.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-dal-6' }),
      requestId: 'req-dal-6',
      log: (outcome, status) => logged.log.request(actionEntry(outcome, status, 'req-dal-6', 0)),
    };
  }

  function nameForm(name: string): FormData {
    const form = new FormData();
    form.set('name', name);
    return form;
  }

  function logged(lines: readonly string[]): unknown[] {
    return lines.map((line) => {
      const entry = JSON.parse(line) as { event?: unknown; route?: unknown; outcome?: unknown; status?: unknown };
      return [entry.event, entry.route, entry.outcome, entry.status];
    });
  }

  test('givenKeyCreated_whenCreationActionRuns_thenSecretInResultAndInNoLogLine', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 201, json: { apiKey: API_KEY, secret: SECRET } });

    // When
    const state = await createApiKeyFromForm(loggedContext(lines), PROJECT_ID, nameForm('orders service'));

    // Then: the secret in the result; the action's one log line, which holds neither it nor its tail
    assert.deepEqual(state, { status: 'success', created: { name: 'orders service', secret: SECRET } });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'ok', 201]]);
    assert.ok(lines.every((line) => !line.includes(SECRET) && !line.includes(SECRET.slice(-43)) && !line.includes(PREFIX)));
    assert.deepEqual([lastRequest().method, lastRequest().url], ['POST', `/v1/console/projects/${PROJECT_ID}/api-keys`]);
  });

  test('givenKeyLimitReached_whenCreationActionRuns_thenProblemShownAndBackendStatusLogged', async () => {
    // Given
    const lines: string[] = [];
    consoleApi.answer = () => ({ status: 409, problem: { type: 'urn:hookrelay:problem:api-key-limit-reached', detail: 'API key limit reached' } });

    // When
    const state = await createApiKeyFromForm(loggedContext(lines), PROJECT_ID, nameForm('orders service'));

    // Then
    assert.equal(state.status, 'error');
    assert.equal(state.created, undefined);
    assert.equal(state.message, 'This project has the most active API keys allowed. Revoke a key you no longer use, then try again.');
    assert.deepEqual(state.values, { name: 'orders service' });
    assert.deepEqual(logged(lines), [['bff_request', 'action', 'backend_error', 409]]);
  });

  const refused: ReadonlyArray<readonly [name: string, projectId: string | null, keyName: string]> = [
    ['givenKeyNameOver80Characters_whenCreationActionRuns_thenFieldErrorWithoutBackendCall', PROJECT_ID, 'k'.repeat(81)],
    ['givenPathWithoutProject_whenCreationActionRuns_thenRefusedWithoutBackendCall', null, 'orders service'],
  ];
  for (const [name, projectId, keyName] of refused) {
    test(name, async () => {
      // Given
      const lines: string[] = [];

      // When
      const state = await createApiKeyFromForm(loggedContext(lines), projectId, nameForm(keyName));

      // Then
      assert.equal(state.status, 'error');
      assert.equal(state.created, undefined);
      assert.equal(consoleApi.requests.length, 0);
      assert.deepEqual(logged(lines), [['bff_request', 'action', 'invalid_request', 400]]);
    });
  }
});

