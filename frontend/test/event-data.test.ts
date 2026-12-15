import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';

import type { Bff } from '#server/bff.ts';
import { eventDataPath, handleEventData } from '#server/event-data.ts';

import { browserRequest, CookieJar, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeConsole } from './support/fake-console.ts';
import type { FakeConsole } from './support/fake-console.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The event data route of docs/FRONTEND_PLAN.md F.6 H.2 and H.3 (`#server/event-data.ts`), with
// the BFF's real session verifier and backend client against a fake console API: the whole text of
// the event page for "Show all" and "Download JSON", read again through the event DAL, tenant-scoped
// by the backend, and refused without a live session.

const PROJECT_ID = '9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b';
const OTHER_PROJECT_ID = '1d2c3b4a-5f6e-4d7c-8b9a-0f1e2d3c4b5a';
const EVENT_ID = '55555555-4444-4333-8222-111111111111';
const CREATED_AT = '2026-12-08T10:15:30.123456Z';
const DATA = '{"amount":1234567890123456789012345678901234567890,"fee":1499.10}';
const DATA_TEXT = '{\n  "amount": 1234567890123456789012345678901234567890,\n  "fee": 1499.10\n}';

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let bff: Bff;
let lines: string[];
let clock: TestClock;

before(async () => {
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
});

after(async () => {
  await consoleApi.close();
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  consoleApi.meStatus = 200;
  consoleApi.requests.length = 0;
  lines = [];
  // The backend's tenant scoping: the event exists in PROJECT_ID only; any other project is 404.
  consoleApi.answer = (request) =>
    request.url === `/v1/console/projects/${PROJECT_ID}/events/${EVENT_ID}`
      ? { status: 200, text: `{"id":"${EVENT_ID}","projectId":"${PROJECT_ID}","eventType":"payment.settled","data":${DATA},"createdAt":"${CREATED_AT}"}` }
      : undefined;
  clock = new TestClock();
  bff = testBff(oidc, { clock: clock.now, write: (line) => lines.push(line) }, { HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl });
});

async function signedIn(): Promise<CookieJar> {
  const jar = new CookieJar();
  await signIn(bff, oidc, jar);
  consoleApi.requests.length = 0;
  lines.length = 0;
  return jar;
}

function eventData(jar: CookieJar, projectId: string, eventId: string, download = false): Promise<Response> {
  return handleEventData(browserRequest(eventDataPath(projectId, eventId, download), jar), bff, { projectId, eventId });
}

function loggedStatuses(): unknown[] {
  return lines.map((line) => {
    const entry = JSON.parse(line) as { route?: unknown; outcome?: unknown; status?: unknown };
    return [entry.route, entry.outcome, entry.status];
  });
}

const ROUTE = '/projects/[projectId]/events/[eventId]/data';

// ==================== SUCCESS TESTS ====================

describe('event data route', () => {
  test('givenLiveSession_whenEventDataRead_thenPageTextAsJsonWithoutStoreOrSniffing', async () => {
    // Given
    const jar = await signedIn();

    // When
    const response = await eventData(jar, PROJECT_ID, EVENT_ID);

    // Then: the text of the event page, every digit kept; read again through the console
    assert.equal(response.status, 200);
    assert.equal(await response.text(), DATA_TEXT);
    assert.equal(response.headers.get('content-type'), 'application/json; charset=utf-8');
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.equal(response.headers.get('x-content-type-options'), 'nosniff');
    assert.equal(response.headers.get('content-disposition'), null);
    assert.deepEqual(consoleApi.requests.map((request) => [request.method, request.url]), [['GET', `/v1/console/projects/${PROJECT_ID}/events/${EVENT_ID}`]]);
    assert.ok(consoleApi.requests[0]?.authorization?.startsWith('Bearer '));
    assert.deepEqual(loggedStatuses(), [[ROUTE, 'ok', 200]]);
  });

  test('givenDownloadRequested_whenEventDataRead_thenAttachmentWithTheSameText', async () => {
    // Given
    const jar = await signedIn();

    // When
    const response = await eventData(jar, PROJECT_ID, EVENT_ID, true);

    // Then
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-disposition'), `attachment; filename="event-${EVENT_ID}.json"`);
    assert.equal(await response.text(), DATA_TEXT);
  });

  // ==================== REFUSAL TESTS ====================

  test('givenNoSessionCookie_whenEventDataRead_then401WithoutBackendCall', async () => {
    // Given / When
    const response = await eventData(new CookieJar(), PROJECT_ID, EVENT_ID);

    // Then: 401, not a sign-in redirect (the page fetches this route)
    assert.equal(response.status, 401);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.equal(consoleApi.requests.length, 0);
    assert.deepEqual(loggedStatuses().at(-1), [ROUTE, 'session_ended', 401]);
  });

  test('givenKeycloakUnreachableWithExpiredAccessToken_whenEventDataRead_then503WithRetryAfterAndSessionKept', async () => {
    // Given: S-A1, the access token expired while Keycloak is stopped
    const jar = await signedIn();
    clock.advance(301_000);
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const response = await eventData(jar, PROJECT_ID, EVENT_ID);

    // Then: a defined answer the page shows, never an unhandled error, and no console call
    assert.equal(response.status, 503);
    assert.equal(response.headers.get('retry-after'), '10');
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.equal(await response.text(), 'Sign-in is temporarily unavailable. Try again in a few seconds.');
    assert.deepEqual(consoleApi.requests, []);
    assert.equal(bff.sessions.size, 1);
    assert.deepEqual(loggedStatuses().at(-1), ['/projects/[projectId]/events/[eventId]/data', 'sign_in_unavailable', 503]);
  });

  test('givenConsoleRefusesSession_whenEventDataRead_then401AndSessionEnded', async () => {
    // Given
    const jar = await signedIn();
    const answer = consoleApi.answer;
    consoleApi.answer = () => ({ status: 401, problem: {} });

    // When
    const response = await eventData(jar, PROJECT_ID, EVENT_ID);
    consoleApi.answer = answer;
    const again = await eventData(jar, PROJECT_ID, EVENT_ID);

    // Then: the session is gone, so the next read is refused without a backend call
    assert.equal(response.status, 401);
    assert.equal(again.status, 401);
    assert.equal(consoleApi.requests.length, 1);
  });

  const problems: ReadonlyArray<readonly [name: string, status: number]> = [
    ['givenViewerWithoutEventRead_whenEventDataRead_then403', 403],
    ['givenDeletedEvent_whenEventDataRead_then404', 404],
  ];
  for (const [name, status] of problems) {
    test(name, async () => {
      // Given
      const jar = await signedIn();
      consoleApi.answer = () => ({ status, problem: {} });

      // When
      const response = await eventData(jar, PROJECT_ID, EVENT_ID);

      // Then: the console's status, a fixed sentence and no data
      assert.equal(response.status, status);
      assert.equal(response.headers.get('content-type'), 'text/plain; charset=utf-8');
      assert.doesNotMatch(await response.text(), /amount/);
      assert.deepEqual(loggedStatuses(), [[ROUTE, 'backend_error', status]]);
    });
  }

  test('givenEventIdUnderForeignProject_whenEventDataRead_then404', async () => {
    // Given: the user's event, asked for under another project's path
    const jar = await signedIn();

    // When
    const response = await eventData(jar, OTHER_PROJECT_ID, EVENT_ID);

    // Then: the backend scopes the read to the path's project, which has no such event
    assert.equal(response.status, 404);
    assert.deepEqual(consoleApi.requests.map((request) => request.url), [`/v1/console/projects/${OTHER_PROJECT_ID}/events/${EVENT_ID}`]);
  });

  const malformed: ReadonlyArray<readonly [name: string, projectId: string, eventId: string]> = [
    ['givenProjectSegmentNotUuid_whenEventDataRead_then404WithoutBackendCall', '..', EVENT_ID],
    ['givenEventSegmentNotUuid_whenEventDataRead_then404WithoutBackendCall', PROJECT_ID, 'not-a-uuid'],
  ];
  for (const [name, projectId, eventId] of malformed) {
    test(name, async () => {
      // Given
      const jar = await signedIn();

      // When
      const response = await handleEventData(browserRequest(`/projects/x/events/y/data`, jar), bff, { projectId, eventId });

      // Then
      assert.equal(response.status, 404);
      assert.equal(consoleApi.requests.length, 0);
    });
  }
});
