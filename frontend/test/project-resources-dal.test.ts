import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import { consolePath, withEventType, withQuery } from '#server/backend/client.ts';
import { isBackendError } from '#server/backend/problems.ts';
import type { Bff } from '#server/bff.ts';
import { getDelivery, listAttempts, listCycles, listDeliveries, listEventDeliveries, replayDelivery } from '#server/dal/deliveries.ts';
import {
  createEndpoint,
  deleteEndpoint,
  getEndpoint,
  listEndpoints,
  rotateEndpointSecret,
  setEndpointEnabled,
  updateEndpoint,
} from '#server/dal/endpoints.ts';
import { eventDataPreview, getEvent } from '#server/dal/events.ts';
import { FORMAT_BUDGET_BYTES, PREVIEW_BYTES, utf8Bytes } from '#lib/json-source.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';
import { listSubscriptions, subscribe, unsubscribe } from '#server/dal/subscriptions.ts';

import { TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The project resource DAL of step F.6 (docs/FRONTEND_PLAN.md F.6 D, F and H; acceptance criterion
// M.4) with the real backend client against a fake console API: every list request carries an
// explicit limit (keyset) or page and size (offset); paths come from validated UUIDs, the event
// type pattern and URLSearchParams only; replay sends the Idempotency-Key; the event's numbers keep
// their digits; DTOs are built field by field, and a signing secret comes only from its answer.

const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';
const OTHER_PROJECT_ID = '1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d';
const ENDPOINT_ID = '7c4d2e10-8a3b-4f5c-9e61-0b2d4a6c8e1f';
const DELIVERY_ID = '5a0c3f72-1b2c-4d3e-8f4a-5b6c7d8e9f0a';
const EVENT_ID = '41c7aa08-0d1e-4c2b-8f3a-5e6d7c8b9a01';
const CREATED_AT = '2026-12-08T10:15:30.123456Z';
const SECRET = 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=';
const CURSOR = 'b3BhcXVl_Y3Vyc29y-2';

const ENDPOINT = {
  id: ENDPOINT_ID,
  projectId: PROJECT_ID,
  url: 'https://hooks.globex.example/in',
  description: 'Order events',
  enabled: true,
  createdAt: CREATED_AT,
  updatedAt: null,
};
const ENDPOINT_VIEW = {
  id: ENDPOINT_ID,
  url: 'https://hooks.globex.example/in',
  description: 'Order events',
  enabled: true,
  createdAt: CREATED_AT,
  updatedAt: null,
};
const DELIVERY = {
  id: DELIVERY_ID,
  projectId: PROJECT_ID,
  eventId: EVENT_ID,
  endpointId: ENDPOINT_ID,
  destinationUrl: 'https://hooks.globex.example/in',
  status: 'DEAD_LETTERED',
  attemptCount: 3,
  cycleNumber: 0,
  cycleAttemptCount: 3,
  maxAttempts: 8,
  policyVersion: 'v2',
  cycleStartedAt: CREATED_AT,
  cycleDeadline: '2026-12-09T10:15:30Z',
  lastErrorCode: 'HTTP_4XX',
  terminalAt: '2026-12-08T10:16:00Z',
  createdAt: CREATED_AT,
  updatedAt: CREATED_AT,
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
  call = (request) => bff.backend.call({ ...request, accessToken: 'access-token-value', requestId: 'req-dal-6' });
});

function lastRequest(): { method: string | undefined; url: string | undefined; body: string; idempotencyKey?: string } {
  const request = consoleApi.requests.at(-1);
  assert.ok(request, 'no console request');
  return request;
}

const isInvalidResponse = (error: unknown): boolean => isBackendError(error) && error.failure === 'invalid_response';

// ==================== REQUEST BUILDER TESTS (M.4) ====================

describe('list requests carry their paging explicitly', () => {
  const lists: ReadonlyArray<readonly [name: string, run: () => Promise<unknown>, answer: unknown, url: string]> = [
    [
      'givenNoPage_whenEndpointsListed_thenPageAndSizeSent',
      () => listEndpoints(call, PROJECT_ID),
      { endpoints: [], page: 0, size: 20, total: 0 },
      `/v1/console/projects/${PROJECT_ID}/endpoints?page=0&size=20`,
    ],
    [
      'givenNoPage_whenSubscriptionsListed_thenPageAndSizeSent',
      () => listSubscriptions(call, PROJECT_ID, ENDPOINT_ID),
      { subscriptions: [], page: 0, size: 50, total: 0 },
      `/v1/console/projects/${PROJECT_ID}/endpoints/${ENDPOINT_ID}/subscriptions?page=0&size=50`,
    ],
    [
      'givenNoLimit_whenDeliveriesListed_thenLimitSent',
      () => listDeliveries(call, PROJECT_ID, {}),
      { deliveries: [], limit: 20 },
      `/v1/console/projects/${PROJECT_ID}/deliveries?limit=20`,
    ],
    [
      'givenNoLimit_whenEventDeliveriesListed_thenLimitSent',
      () => listEventDeliveries(call, PROJECT_ID, EVENT_ID),
      { deliveries: [], limit: 20 },
      `/v1/console/projects/${PROJECT_ID}/events/${EVENT_ID}/deliveries?limit=20`,
    ],
    [
      'givenNoLimit_whenAttemptsListed_thenLimitSent',
      () => listAttempts(call, PROJECT_ID, DELIVERY_ID),
      { attempts: [], limit: 50 },
      `/v1/console/projects/${PROJECT_ID}/deliveries/${DELIVERY_ID}/attempts?limit=50`,
    ],
    [
      'givenNoLimit_whenCyclesListed_thenLimitSent',
      () => listCycles(call, PROJECT_ID, DELIVERY_ID),
      { cycles: [], limit: 50 },
      `/v1/console/projects/${PROJECT_ID}/deliveries/${DELIVERY_ID}/cycles?limit=50`,
    ],
  ];
  for (const [name, run, answer, url] of lists) {
    test(name, async () => {
      // Given
      consoleApi.answer = () => ({ status: 200, json: answer });

      // When
      await run();

      // Then
      assert.deepEqual([lastRequest().method, lastRequest().url], ['GET', url]);
    });
  }

  test('givenFiltersAndCursor_whenDeliveriesListed_thenLimitCursorAndEveryFilterSent', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { deliveries: [DELIVERY], limit: 20, nextCursor: CURSOR } });

    // When
    const result = await listDeliveries(
      call,
      PROJECT_ID,
      { status: 'DEAD_LETTERED', endpointId: ENDPOINT_ID, createdAfter: '2026-12-01T00:00:00Z', createdBefore: '2026-12-02T00:00:00+05:30' },
      { cursor: 'Zmlyc3Q-cGFnZQ_1' },
    );

    // Then: values encoded by URLSearchParams (the offset's + is %2B), the cursor unchanged
    assert.equal(
      lastRequest().url,
      `/v1/console/projects/${PROJECT_ID}/deliveries?limit=20&cursor=Zmlyc3Q-cGFnZQ_1&status=DEAD_LETTERED&endpointId=${ENDPOINT_ID}` +
        '&createdAfter=2026-12-01T00%3A00%3A00Z&createdBefore=2026-12-02T00%3A00%3A00%2B05%3A30',
    );
    assert.equal(result.ok ? result.value.nextCursor : null, CURSOR);
  });

  test('givenPageAndSize_whenEndpointsListed_thenSentAsGiven', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { endpoints: [ENDPOINT], page: 1, size: 20, total: 25 } });

    // When
    const result = await listEndpoints(call, PROJECT_ID, { page: 1, size: 20 });

    // Then
    assert.equal(lastRequest().url, `/v1/console/projects/${PROJECT_ID}/endpoints?page=1&size=20`);
    assert.deepEqual(result, { ok: true, value: { endpoints: [ENDPOINT_VIEW], page: 1, size: 20, total: 25 } });
  });

  const refused: ReadonlyArray<readonly [name: string, run: () => Promise<unknown>]> = [
    ['givenInvalidStatus_whenDeliveriesListed_thenRefusedBeforeAnyRequest', () => listDeliveries(call, PROJECT_ID, { status: 'GONE' as never })],
    ['givenLocalTimeFilter_whenDeliveriesListed_thenRefusedBeforeAnyRequest', () => listDeliveries(call, PROJECT_ID, { createdAfter: '2026-12-01T10:00' })],
    ['givenEndpointFilterNotUuid_whenDeliveriesListed_thenRefusedBeforeAnyRequest', () => listDeliveries(call, PROJECT_ID, { endpointId: '../x' })],
    ['givenMalformedCursor_whenAttemptsListed_thenRefusedBeforeAnyRequest', () => listAttempts(call, PROJECT_ID, DELIVERY_ID, { cursor: 'a/b' })],
    ['givenLimitOver100_whenCyclesListed_thenRefusedBeforeAnyRequest', () => listCycles(call, PROJECT_ID, DELIVERY_ID, { limit: 101 })],
    ['givenNegativePage_whenEndpointsListed_thenRefusedBeforeAnyRequest', () => listEndpoints(call, PROJECT_ID, { page: -1 })],
    ['givenEndpointIdNotUuid_whenEndpointRead_thenRefusedBeforeAnyRequest', () => getEndpoint(call, PROJECT_ID, '../deliveries')],
    ['givenEventTypeWithSlash_whenSubscribed_thenRefusedBeforeAnyRequest', () => subscribe(call, PROJECT_ID, ENDPOINT_ID, 'order/../x')],
    ['givenUpperCaseEventType_whenUnsubscribed_thenRefusedBeforeAnyRequest', () => unsubscribe(call, PROJECT_ID, ENDPOINT_ID, 'Order.Paid')],
    ['givenMalformedIdempotencyKey_whenReplayed_thenRefusedBeforeAnyRequest', () => replayDelivery(call, PROJECT_ID, DELIVERY_ID, { idempotencyKey: 'a b', reason: null })],
  ];
  for (const [name, run] of refused) {
    test(name, async () => {
      // Given / When / Then
      await assert.rejects(run(), TypeError);
      assert.equal(consoleApi.requests.length, 0);
    });
  }
});

// ==================== ENDPOINT TESTS ====================

describe('endpoints', () => {
  test('givenCreatedEndpoint_whenCreated_thenSecretOnlyFromTheAnswerAndBodyHasUrlAndDescription', async () => {
    // Given
    consoleApi.answer = () => ({ status: 201, json: { ...ENDPOINT, signingSecret: SECRET, updatedAt: CREATED_AT, extra: 'x' } });

    // When
    const result = await createEndpoint(call, PROJECT_ID, { url: 'https://hooks.globex.example/in', description: null });

    // Then
    assert.deepEqual(JSON.parse(lastRequest().body), { url: 'https://hooks.globex.example/in', description: null });
    assert.deepEqual(result, { ok: true, value: { endpoint: { ...ENDPOINT_VIEW, updatedAt: CREATED_AT }, signingSecret: SECRET } });
  });

  test('givenSecretOutsideTheContract_whenCreated_thenInvalidResponse', async () => {
    // Given: not a whsec_ value of a 32-byte key
    consoleApi.answer = () => ({ status: 201, json: { ...ENDPOINT, signingSecret: 'whsec_short', updatedAt: CREATED_AT } });

    // When / Then
    await assert.rejects(createEndpoint(call, PROJECT_ID, { url: 'https://hooks.globex.example/in', description: null }), isInvalidResponse);
  });

  test('givenEndpointOfAnotherProject_whenRead_thenInvalidResponse', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { ...ENDPOINT, projectId: OTHER_PROJECT_ID } });

    // When / Then
    await assert.rejects(getEndpoint(call, PROJECT_ID, ENDPOINT_ID), isInvalidResponse);
  });

  test('givenEmptyDescription_whenRead_thenNoDescriptionInDto', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { ...ENDPOINT, description: '' } });

    // When
    const result = await getEndpoint(call, PROJECT_ID, ENDPOINT_ID);

    // Then
    assert.equal(result.ok ? result.value.description : 'failed', null);
  });

  test('givenChanges_whenUpdatedEnabledDisabledRotatedDeleted_thenMethodsAndPaths', async () => {
    // Given
    consoleApi.answer = ({ method, url }) =>
      method === 'DELETE'
        ? { status: 204 }
        : url.endsWith('/rotate-secret')
          ? { status: 200, json: { id: ENDPOINT_ID, projectId: PROJECT_ID, url: ENDPOINT.url, signingSecret: SECRET, enabled: true, updatedAt: CREATED_AT } }
          : { status: 200, json: ENDPOINT };
    const base = `/v1/console/projects/${PROJECT_ID}/endpoints/${ENDPOINT_ID}`;

    // When
    await updateEndpoint(call, PROJECT_ID, ENDPOINT_ID, { url: 'https://hooks.globex.example/v2', description: '' });
    const patched = lastRequest();
    await setEndpointEnabled(call, PROJECT_ID, ENDPOINT_ID, false);
    const disabled = lastRequest();
    await setEndpointEnabled(call, PROJECT_ID, ENDPOINT_ID, true);
    const enabled = lastRequest();
    const rotated = await rotateEndpointSecret(call, PROJECT_ID, ENDPOINT_ID);
    const rotation = lastRequest();
    await deleteEndpoint(call, PROJECT_ID, ENDPOINT_ID);
    const deleted = lastRequest();

    // Then
    assert.deepEqual([patched.method, patched.url, JSON.parse(patched.body)], ['PATCH', base, { url: 'https://hooks.globex.example/v2', description: '' }]);
    assert.deepEqual([disabled.method, disabled.url], ['POST', `${base}/disable`]);
    assert.deepEqual([enabled.method, enabled.url], ['POST', `${base}/enable`]);
    assert.deepEqual([rotation.method, rotation.url, rotation.body], ['POST', `${base}/rotate-secret`, '']);
    assert.deepEqual(rotated, { ok: true, value: { url: ENDPOINT.url, signingSecret: SECRET } });
    assert.deepEqual([deleted.method, deleted.url], ['DELETE', base]);
  });

  test('givenEventType_whenSubscribedAndUnsubscribed_thenEventTypeIsTheLastSegment', async () => {
    // Given
    consoleApi.answer = ({ method }) =>
      method === 'DELETE' ? { status: 204 } : { status: 201, json: { id: DELIVERY_ID, endpointId: ENDPOINT_ID, eventType: 'order.paid', createdAt: CREATED_AT } };

    // When
    const created = await subscribe(call, PROJECT_ID, ENDPOINT_ID, 'order.paid');
    const put = lastRequest();
    await unsubscribe(call, PROJECT_ID, ENDPOINT_ID, 'order.paid');
    const removed = lastRequest();

    // Then
    const path = `/v1/console/projects/${PROJECT_ID}/endpoints/${ENDPOINT_ID}/subscriptions/order.paid`;
    assert.deepEqual([put.method, put.url, removed.method, removed.url], ['PUT', path, 'DELETE', path]);
    assert.deepEqual(created, { ok: true, value: { id: DELIVERY_ID, eventType: 'order.paid', createdAt: CREATED_AT } });
  });
});

// ==================== DELIVERY TESTS ====================

describe('deliveries', () => {
  test('givenDeliveryWithOptionalFields_whenRead_thenNullsForAbsentFieldsAndNoProjectInDto', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { ...DELIVERY, leaseOwner: 'x' } });

    // When
    const result = await getDelivery(call, PROJECT_ID, DELIVERY_ID);

    // Then
    assert.ok(result.ok);
    assert.equal(result.value.nextAttemptAt, null);
    assert.equal(result.value.lastErrorCode, 'HTTP_4XX');
    assert.equal('projectId' in result.value || 'leaseOwner' in result.value || 'updatedAt' in result.value, false);
  });

  const invalid: ReadonlyArray<readonly [name: string, delivery: Record<string, unknown>]> = [
    ['givenUnknownStatus_whenRead_thenInvalidResponse', { ...DELIVERY, status: 'LOST' }],
    ['givenNullErrorCode_whenRead_thenInvalidResponse', { ...DELIVERY, lastErrorCode: null }],
    ['givenDeliveryOfAnotherProject_whenRead_thenInvalidResponse', { ...DELIVERY, projectId: OTHER_PROJECT_ID }],
  ];
  for (const [name, delivery] of invalid) {
    test(name, async () => {
      // Given
      consoleApi.answer = () => ({ status: 200, json: delivery });

      // When / Then
      await assert.rejects(getDelivery(call, PROJECT_ID, DELIVERY_ID), isInvalidResponse);
    });
  }

  test('givenAttemptsAndCyclesWithOpenFields_whenListed_thenNullsAndCursor', async () => {
    // Given
    consoleApi.answer = ({ url }) =>
      url.includes('/attempts')
        ? { status: 200, json: { attempts: [{ id: EVENT_ID, deliveryId: DELIVERY_ID, attemptNumber: 1, cycleNumber: 0, outcome: 'STARTED', startedAt: CREATED_AT }], limit: 50, nextCursor: CURSOR } }
        : { status: 200, json: { cycles: [{ deliveryId: DELIVERY_ID, cycleNumber: 0, startedAt: CREATED_AT, deadline: CREATED_AT, policyVersion: 'v2', maxAttempts: 8 }], limit: 50 } };

    // When
    const attempts = await listAttempts(call, PROJECT_ID, DELIVERY_ID, { cursor: CURSOR });
    const cycles = await listCycles(call, PROJECT_ID, DELIVERY_ID);

    // Then
    assert.deepEqual(attempts, {
      ok: true,
      value: {
        attempts: [{ id: EVENT_ID, attemptNumber: 1, cycleNumber: 0, outcome: 'STARTED', httpStatus: null, errorCode: null, durationMs: null, startedAt: CREATED_AT, completedAt: null }],
        nextCursor: CURSOR,
      },
    });
    assert.deepEqual(cycles, {
      ok: true,
      value: { cycles: [{ cycleNumber: 0, startedAt: CREATED_AT, deadline: CREATED_AT, policyVersion: 'v2', maxAttempts: 8, terminalStatus: null, terminalAt: null }], nextCursor: null },
    });
  });

  test('givenReplayWithReason_whenReplayed_thenIdempotencyKeyHeaderAndReasonBody', async () => {
    // Given
    consoleApi.answer = () => ({ status: 202, json: { deliveryId: DELIVERY_ID, cycleNumber: 1, replayed: true, replayedAt: CREATED_AT } });

    // When
    const result = await replayDelivery(call, PROJECT_ID, DELIVERY_ID, { idempotencyKey: '0f8e7d6c-5b4a-4938-8271-605f4e3d2c1b', reason: 'ops-ticket-4711' });

    // Then
    assert.deepEqual(
      [lastRequest().method, lastRequest().url, lastRequest().idempotencyKey, JSON.parse(lastRequest().body)],
      ['POST', `/v1/console/projects/${PROJECT_ID}/deliveries/${DELIVERY_ID}/replay`, '0f8e7d6c-5b4a-4938-8271-605f4e3d2c1b', { reason: 'ops-ticket-4711' }],
    );
    assert.deepEqual(result, { ok: true, value: { cycleNumber: 1, replayed: true } });
  });

  test('givenRepeatWithoutReason_whenReplayed_thenNoBodyAndRepeatReported', async () => {
    // Given: the backend's 200 for the same key and reason
    consoleApi.answer = () => ({ status: 200, json: { deliveryId: DELIVERY_ID, cycleNumber: 1, replayed: false, replayedAt: CREATED_AT } });

    // When
    const result = await replayDelivery(call, PROJECT_ID, DELIVERY_ID, { idempotencyKey: 'key-1', reason: null });

    // Then
    assert.equal(lastRequest().body, '');
    assert.deepEqual(result, { ok: true, value: { cycleNumber: 1, replayed: false } });
  });

  test('givenDisabledEndpoint_whenReplayed_thenConflictProblemPassedThrough', async () => {
    // Given
    consoleApi.answer = () => ({ status: 409, problem: { detail: "The delivery's endpoint is disabled; enable it before replaying" } });

    // When
    const result = await replayDelivery(call, PROJECT_ID, DELIVERY_ID, { idempotencyKey: 'key-1', reason: null });

    // Then
    assert.equal(result.ok, false);
    assert.equal(result.ok ? null : result.problem.detail, "The delivery's endpoint is disabled; enable it before replaying");
  });
});

// ==================== EVENT TESTS ====================

/** The console's answer for {@link EVENT_ID} with `data` written as the given JSON text. */
function eventText(data: string): string {
  return `{"id":"${EVENT_ID}","projectId":"${PROJECT_ID}","eventType":"order.created","data":${data},"createdAt":"${CREATED_AT}"}`;
}

describe('events', () => {
  test('givenEventWithLongAndExactNumbers_whenRead_thenDataTextKeepsEveryDigit', async () => {
    // Given: the console's text, digit by digit (JSON.stringify of a JavaScript value would round them)
    const data = '{"amount":1234567890123456789012345678901234567890.10,"rate":0.10,"zero":-0,"big":1E+400,"note":"<script>alert(1)</script>"}';
    consoleApi.answer = () => ({
      status: 200,
      text: `{"id":"${EVENT_ID}","projectId":"${PROJECT_ID}","eventType":"order.created","idempotencyKey":"order-88412","data":${data},"createdAt":"${CREATED_AT}"}`,
    });

    // When
    const result = await getEvent(call, PROJECT_ID, EVENT_ID);

    // Then
    assert.ok(result.ok);
    assert.equal(
      result.value.dataText,
      '{\n  "amount": 1234567890123456789012345678901234567890.10,\n  "rate": 0.10,\n  "zero": -0,\n  "big": 1E+400,\n  "note": "<script>alert(1)</script>"\n}',
    );
    assert.deepEqual({ ...result.value, dataText: '' }, { id: EVENT_ID, eventType: 'order.created', idempotencyKey: 'order-88412', createdAt: CREATED_AT, dataText: '', indented: true });
  });

  test('givenProtoMemberInData_whenRead_thenKeptInDataText', async () => {
    // Given: a member named "__proto__", which a record schema would drop
    consoleApi.answer = () => ({ status: 200, text: eventText('{"__proto__":{"admin":true},"orderId":"88412"}') });

    // When
    const result = await getEvent(call, PROJECT_ID, EVENT_ID);

    // Then
    assert.ok(result.ok);
    assert.equal(result.value.dataText, '{\n  "__proto__": {\n    "admin": true\n  },\n  "orderId": "88412"\n}');
  });

  const numericData: ReadonlyArray<readonly [name: string, data: string]> = [
    ['givenNumberAsData_whenRead_thenInvalidResponse', '5'],
    ['givenHugeNumberAsData_whenRead_thenInvalidResponse', '1E+400'],
  ];
  for (const [name, data] of numericData) {
    test(name, async () => {
      // Given: a raw JSON value is a frozen null-prototype object, which is not event data
      consoleApi.answer = () => ({ status: 200, text: eventText(data) });

      // When / Then
      await assert.rejects(getEvent(call, PROJECT_ID, EVENT_ID), isInvalidResponse);
    });
  }

  test('givenDeeplyNestedPayload_whenRead_thenCompactTextWithinBudgetAndPreviewOnlyForTheBrowser', async () => {
    // Given: 256 KiB of compact JSON nested 500 deep, which indents to about 131 MB
    const leaves = Array.from({ length: 128 * 1024 - 600 }, () => '1').join(',');
    const data = `{"a":${'['.repeat(499)}${leaves}${']'.repeat(499)}}`;
    consoleApi.answer = () => ({ status: 200, text: eventText(data) });

    // When
    const result = await getEvent(call, PROJECT_ID, EVENT_ID);

    // Then: the compact form, no larger than the answer, and the browser's props hold only the preview
    assert.ok(result.ok);
    assert.equal(result.value.indented, false);
    assert.equal(result.value.dataText, data);
    assert.ok(utf8Bytes(result.value.dataText) < FORMAT_BUDGET_BYTES);
    const props = eventDataPreview(result.value);
    assert.deepEqual(Object.keys(props).sort(), ['indented', 'preview', 'totalBytes', 'truncated']);
    assert.deepEqual([props.truncated, props.totalBytes, props.indented], [true, utf8Bytes(data), false]);
    assert.ok(utf8Bytes(props.preview) <= PREVIEW_BYTES);
    assert.ok(JSON.stringify(props).length < PREVIEW_BYTES + 200);
  });

  test('givenEventDataNotAnObject_whenRead_thenInvalidResponse', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { id: EVENT_ID, projectId: PROJECT_ID, eventType: 'order.created', data: [1, 2], createdAt: CREATED_AT } });

    // When / Then
    await assert.rejects(getEvent(call, PROJECT_ID, EVENT_ID), isInvalidResponse);
  });

  test('givenEventOfAnotherProject_whenRead_thenInvalidResponse', async () => {
    // Given
    consoleApi.answer = () => ({ status: 200, json: { id: EVENT_ID, projectId: OTHER_PROJECT_ID, eventType: 'order.created', data: {}, createdAt: CREATED_AT } });

    // When / Then
    await assert.rejects(getEvent(call, PROJECT_ID, EVENT_ID), isInvalidResponse);
  });
});

// ==================== PATH BUILDER TESTS ====================

describe('path builders', () => {
  test('givenQueryWithMalformedName_whenAppended_thenRefused', () => {
    // Given
    const path = consolePath`/v1/console/projects/${PROJECT_ID}/deliveries`;

    // When / Then
    assert.throws(() => withQuery(path, new URLSearchParams({ 'status&x': '1' })), TypeError);
    assert.throws(() => withQuery(withQuery(path, new URLSearchParams({ limit: '20' })), new URLSearchParams({ cursor: 'a' })), TypeError);
    assert.equal(withQuery(path, new URLSearchParams()), path);
  });

  test('givenEventTypeOver128Characters_whenAppended_thenRefused', () => {
    // Given
    const path = consolePath`/v1/console/projects/${PROJECT_ID}/endpoints/${ENDPOINT_ID}/subscriptions`;

    // When / Then
    assert.throws(() => withEventType(path, 'a'.repeat(129)), TypeError);
    assert.equal(withEventType(path, 'a'.repeat(128)), `${path}/${'a'.repeat(128)}`);
  });
});
