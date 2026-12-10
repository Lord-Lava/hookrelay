import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import type { IncomingHttpHeaders, IncomingMessage, Server, ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { after, before, beforeEach, describe, test } from 'node:test';

import { z } from 'zod';

import { consolePath, createBackendClient, MAX_RESPONSE_BYTES } from '#server/backend/client.ts';
import type { BackendClient } from '#server/backend/client.ts';
import { isBackendError, isSessionEndedError } from '#server/backend/problems.ts';
import { consoleMeSchema } from '#server/backend/schemas.ts';

// The server-only console client of docs/FRONTEND_PLAN.md F.2 H.7, against a real HTTP server.

const ACCESS_TOKEN = 'eyJhbGciOiJSUzI1NiJ9.access.token';
const ME = {
  id: 'f3b9c1d2-5e6a-4b7c-8d9e-0a1b2c3d4e5f',
  email: 'ada@example.in',
  emailVerified: true,
  displayName: 'Ada',
  memberships: [{ organizationId: '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41', organizationName: 'Acme', role: 'owner' }],
};

type Handler = (request: IncomingMessage, response: ServerResponse) => void;

let server: Server;
let baseUrl: string;
let handler: Handler;
let received: { method: string | undefined; url: string | undefined; headers: IncomingHttpHeaders }[];
let client: BackendClient;

before(async () => {
  server = createServer((request, response) => {
    received.push({ method: request.method, url: request.url, headers: request.headers });
    handler(request, response);
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  baseUrl = `http://localhost:${(server.address() as AddressInfo).port}`;
});

after(async () => {
  server.closeAllConnections();
  await new Promise((resolve) => server.close(resolve));
});

beforeEach(() => {
  received = [];
  handler = (_request, response) => {
    response.writeHead(200, { 'Content-Type': 'application/json' });
    response.end(JSON.stringify(ME));
  };
  client = createBackendClient({ baseUrl, timeoutMs: 500 });
});

function getMe(): ReturnType<BackendClient['call']> {
  return client.call({
    method: 'GET',
    path: consolePath`/v1/console/me`,
    accessToken: ACCESS_TOKEN,
    requestId: 'req-backend-1',
    schema: consoleMeSchema,
  });
}

// ==================== REQUEST TESTS ====================

describe('request', () => {
  test('givenCall_whenSent_thenBearerAndRequestIdHeadersPresentAndNoCookies', async () => {
    // When
    const result = await getMe();

    // Then
    assert.deepEqual(result, { ok: true, value: ME });
    assert.equal(received.length, 1);
    const [request] = received;
    assert.equal(request?.method, 'GET');
    assert.equal(request?.url, '/v1/console/me');
    assert.equal(request?.headers.authorization, `Bearer ${ACCESS_TOKEN}`);
    assert.equal(request?.headers['x-request-id'], 'req-backend-1');
    assert.equal(request?.headers.accept, 'application/json');
    assert.equal(request?.headers['content-type'], 'application/json');
    assert.equal(request?.headers.cookie, undefined);
  });

  test('givenApiKeyCreated_whenNextCallSent_thenNoApiKeyHeaderAndNoSecretInAnyHeader', async () => {
    // Given: a key creation answered with its secret (D-F11: the dashboard never holds or sends a
    // project API key; its one sentence naming the header is copy for the user)
    const secret = `hr_live_Q7mZx2Lk9pTb_${'V'.repeat(43)}`;
    handler = (_request, response) => {
      response.writeHead(201, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ secret }));
    };
    await client.call({
      method: 'POST',
      path: consolePath`/v1/console/projects/${'9b1e44d0-2c3a-4f5e-8d7c-6b5a4e3d2c1b'}/api-keys`,
      accessToken: ACCESS_TOKEN,
      requestId: 'req-backend-2',
      body: { name: 'orders service' },
      schema: z.object({ secret: z.string() }),
    });
    handler = (_request, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(ME));
    };

    // When
    await getMe();

    // Then: the user's token on both calls, never an X-Api-Key header or the secret
    assert.equal(received.length, 2);
    for (const request of received) {
      assert.equal(request.headers['x-api-key'], undefined);
      assert.equal(request.headers.authorization, `Bearer ${ACCESS_TOKEN}`);
      assert.ok(Object.values(request.headers).every((value) => !String(value).includes('hr_live_')));
    }
  });

  test('givenNonUuidPathValue_whenPathBuilt_thenRefused', () => {
    // Given
    const hostile = ['../../actuator', 'x', '0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41/../me', ''];

    // When / Then
    for (const value of hostile) {
      assert.throws(() => consolePath`/v1/console/projects/${value}`, TypeError);
    }
    assert.equal(
      consolePath`/v1/console/projects/${'0B6F1C8E-6A52-4C39-9A1E-3D0F6C2B7A41'}/api-keys`,
      '/v1/console/projects/0b6f1c8e-6a52-4c39-9a1e-3d0f6c2b7a41/api-keys',
    );
    assert.throws(() => consolePath`/v1/events`, TypeError);
  });
});

// ==================== RESPONSE TESTS ====================

describe('response', () => {
  test('givenBackendTimeout_whenCalled_thenTimeoutError', async () => {
    // Given: no answer within the 500 ms deadline
    handler = () => undefined;

    // When / Then
    await assert.rejects(getMe(), (error: unknown) => isBackendError(error) && error.failure === 'timeout');
  });

  test('givenCallDeadlineLongerThanTheClients_whenAnswerArrivesAfterTheDefault_thenAnswerUsed', async () => {
    // Given: an answer after 800 ms, beyond the client's 500 ms (the account deletion's own deadline)
    handler = (_request, response) => {
      setTimeout(() => {
        response.writeHead(204);
        response.end();
      }, 800);
    };

    // When
    const result = await client.call({ method: 'DELETE', path: consolePath`/v1/console/me`, accessToken: ACCESS_TOKEN, requestId: 'req-backend-9', schema: null, timeoutMs: 3_000 });

    // Then
    assert.equal(result.ok, true);
  });

  test('givenCallDeadlineOutsideItsRange_whenCalled_thenRefusedBeforeSending', async () => {
    // When / Then
    for (const timeoutMs of [0, 60_001, 1.5]) {
      await assert.rejects(
        client.call({ method: 'GET', path: consolePath`/v1/console/me`, accessToken: ACCESS_TOKEN, requestId: 'req-backend-10', schema: null, timeoutMs }),
        TypeError,
      );
    }
    assert.deepEqual(received, []);
  });

  test('givenProblemResponse_whenCalled_thenBackendProblemWithRetryAfter', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(429, { 'Content-Type': 'application/problem+json', 'Retry-After': '17' });
      response.end(
        JSON.stringify({
          type: 'urn:hookrelay:problem:console-rate-limited',
          title: 'Too Many Requests',
          status: 429,
          detail: 'Too many console requests; retry later.',
          timestamp: '2026-12-07T10:00:00Z',
        }),
      );
    };

    // When
    const result = await getMe();

    // Then
    assert.deepEqual(result, {
      ok: false,
      problem: {
        status: 429,
        type: 'urn:hookrelay:problem:console-rate-limited',
        title: 'Too Many Requests',
        detail: 'Too many console requests; retry later.',
        retryAfterSeconds: 17,
      },
    });
  });

  test('givenBackend401_whenCalled_thenSessionEndedError', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(401, { 'Content-Type': 'application/problem+json', 'WWW-Authenticate': 'Bearer realm="hookrelay-console"' });
      response.end(JSON.stringify({ type: 'urn:hookrelay:problem:console-authentication-required', title: 'Unauthorized', status: 401 }));
    };

    // When / Then
    await assert.rejects(getMe(), (error: unknown) => isSessionEndedError(error));
  });

  const oversized: ReadonlyArray<readonly [label: string, declareLength: boolean]> = [
    ['declared by Content-Length', true],
    ['streamed without a length', false],
  ];
  for (const [label, declareLength] of oversized) {
    test(`givenResponseOver1MiB_whenCalled_thenRejected (${label})`, async () => {
      // Given
      const body = `{"padding":"${'x'.repeat(MAX_RESPONSE_BYTES)}"}`;
      handler = (_request, response) => {
        response.writeHead(200, {
          'Content-Type': 'application/json',
          ...(declareLength ? { 'Content-Length': String(Buffer.byteLength(body)) } : {}),
        });
        response.end(body);
      };

      // When / Then
      await assert.rejects(getMe(), (error: unknown) => isBackendError(error) && error.failure === 'too_large');
    });
  }

  const invalid: ReadonlyArray<readonly [label: string, contentType: string, body: string]> = [
    ['schema violation', 'application/json', JSON.stringify({ ...ME, id: 'not-a-uuid' })],
    ['not JSON', 'application/json', '<html>'],
    ['wrong media type', 'text/html', JSON.stringify(ME)],
  ];
  for (const [label, contentType, body] of invalid) {
    test(`givenInvalidSuccessResponse_whenCalled_thenInvalidResponseError (${label})`, async () => {
      // Given
      handler = (_request, response) => {
        response.writeHead(200, { 'Content-Type': contentType });
        response.end(body);
      };

      // When / Then
      await assert.rejects(getMe(), (error: unknown) => isBackendError(error) && error.failure === 'invalid_response');
    });
  }

  test('givenRedirect_whenCalled_thenNotFollowed', async () => {
    // Given
    handler = (request, response) => {
      if (request.url === '/v1/console/me') {
        response.writeHead(302, { Location: '/elsewhere' });
        response.end();
      } else {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify(ME));
      }
    };

    // When / Then
    await assert.rejects(getMe(), (error: unknown) => isBackendError(error) && error.failure === 'unavailable');
    assert.deepEqual(
      received.map((request) => request.url),
      ['/v1/console/me'],
    );
  });

  test('givenExtraFieldsInResponse_whenValidated_thenDropped', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      response.end(JSON.stringify({ ...ME, internalNote: 'not for the browser' }));
    };

    // When
    const result = await getMe();

    // Then
    assert.equal(result.ok, true);
    assert.equal(JSON.stringify(result).includes('internalNote'), false);
  });
});

// ==================== ACCOUNT DELETION TESTS (F.7) ====================

describe('account deletion call', () => {
  const pending = z.object({ status: z.literal('DELETION_PENDING') }).transform(() => 'pending' as 'pending' | 'deleted');

  function deleteMe(): ReturnType<BackendClient['call']> {
    return client.call({
      method: 'DELETE',
      path: consolePath`/v1/console/me`,
      accessToken: ACCESS_TOKEN,
      requestId: 'req-backend-7',
      confirmDeletion: 'delete-my-account',
      schema: pending,
      noContentValue: 'deleted',
    });
  }

  test('givenDeletionCall_whenSent_thenConfirmationHeaderExactlyAndOnlyThere', async () => {
    // Given
    handler = (request, response) => {
      if (request.method === 'DELETE') {
        response.writeHead(204);
        response.end();
        return;
      }
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(ME));
    };

    // When
    const result = await deleteMe();
    await getMe();

    // Then: the header on the deletion only; a 204 is the call's no-content value
    assert.deepEqual(result, { ok: true, value: 'deleted' });
    assert.deepEqual(received.map((request) => [request.method, request.headers['x-confirm-delete']]), [
      ['DELETE', 'delete-my-account'],
      ['GET', undefined],
    ]);
  });

  test('givenDeletionPending_whenAnswered202_thenPendingFromTheValidatedBody', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(202, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ status: 'DELETION_PENDING' }));
    };

    // When / Then
    assert.deepEqual(await deleteMe(), { ok: true, value: 'pending' });
  });

  test('givenAnotherConfirmationValue_whenCalled_thenRefusedBeforeSending', async () => {
    // When / Then: only the one accepted value can be sent
    await assert.rejects(
      client.call({
        method: 'DELETE',
        path: consolePath`/v1/console/me`,
        accessToken: ACCESS_TOKEN,
        requestId: 'req-backend-7',
        confirmDeletion: 'yes' as 'delete-my-account',
        schema: null,
      }),
      TypeError,
    );
    assert.deepEqual(received, []);
  });

  test('givenLastOwnerProblem_whenAnswered409_thenOrganizationIdsOfTheProblem', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(409, { 'Content-Type': 'application/problem+json' });
      response.end(
        JSON.stringify({
          type: 'urn:hookrelay:problem:last-owner',
          title: 'Conflict',
          status: 409,
          detail: 'Transfer the ownership of these organizations before deleting the account.',
          organizationIds: ['5F0C3B9E-8D7A-4C1B-9E2F-1A2B3C4D5E6F'],
        }),
      );
    };

    // When
    const result = await deleteMe();

    // Then
    assert.deepEqual(result.ok ? null : result.problem.organizationIds, ['5f0c3b9e-8d7a-4c1b-9e2f-1a2b3c4d5e6f']);
  });

  test('givenMalformedOrganizationIds_whenAnswered409_thenListDroppedNotTheProblem', async () => {
    // Given
    handler = (_request, response) => {
      response.writeHead(409, { 'Content-Type': 'application/problem+json' });
      response.end(JSON.stringify({ type: 'urn:hookrelay:problem:last-owner', title: 'Conflict', status: 409, organizationIds: ['not-a-uuid'] }));
    };

    // When
    const result = await deleteMe();

    // Then
    assert.equal(result.ok ? null : result.problem.type, 'urn:hookrelay:problem:last-owner');
    assert.equal(result.ok ? null : result.problem.organizationIds, undefined);
  });
});
