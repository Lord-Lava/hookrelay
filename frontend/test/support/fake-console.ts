import { createServer } from 'node:http';
import type { IncomingMessage, Server, ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';

/**
 * A fake console API for the BFF's tests: a Node `http` server on loopback that answers
 * `GET /v1/console/me` with {@link FAKE_ME} while {@link FakeConsole.meStatus} is 200, and with the
 * backend's problem document of that status otherwise. 401 stands for a user in DELETION_PENDING,
 * deactivated in HookRelay, or an audience misconfiguration: every console call answers 401. Other
 * routes answer what {@link FakeConsole.answer} returns (404 by default). It records what the BFF
 * sent, bodies included.
 */

export const FAKE_ME = {
  id: 'f3b9c1d2-5e6a-4b7c-8d9e-0a1b2c3d4e5f',
  email: 'ada@example.in',
  emailVerified: true,
  displayName: 'Ada',
  memberships: [],
} as const;

export interface RecordedConsoleRequest {
  readonly method: string | undefined;
  readonly url: string | undefined;
  readonly authorization: string | undefined;
  readonly cookie: string | undefined;
  /** Recorded only when the BFF sent one (replay). */
  readonly idempotencyKey?: string;
  /** `X-Confirm-Delete`, recorded only when the BFF sent one (account deletion, F.7). */
  readonly confirmDelete?: string;
  readonly body: string;
}

export type FakeConsoleStatus = 200 | 401 | 503;

/**
 * An answer of a fake route: JSON (`application/json`), JSON written as the given text (numbers the
 * test spells out digit by digit), a problem, or an empty 204.
 */
export type FakeAnswer = (
  | { readonly status: 200 | 201 | 202; readonly json: unknown }
  | { readonly status: 200 | 201 | 202; readonly text: string }
  | { readonly status: 204 }
  | {
      readonly status: number;
      readonly problem: {
        readonly type?: string;
        readonly title?: string;
        readonly detail?: string;
        readonly errors?: unknown;
        /** Extension members of the problem, such as `organizationIds` of the account deletion's 409. */
        readonly extensions?: Readonly<Record<string, unknown>>;
      };
      readonly retryAfter?: string;
    }
) & {
  /** Milliseconds the route waits before it answers (a slow backend, F.7's account deletion). */
  readonly delayMs?: number;
};

export type FakeRoute = (request: { readonly method: string; readonly url: string; readonly body: string }) => FakeAnswer | undefined;

const TITLES: Readonly<Record<number, string>> = {
  400: 'Bad Request',
  401: 'Unauthorized',
  403: 'Forbidden',
  404: 'Not Found',
  409: 'Conflict',
  429: 'Too Many Requests',
  503: 'Service Unavailable',
};

export interface FakeConsole {
  readonly baseUrl: string;
  meStatus: FakeConsoleStatus;
  /** The body of `GET /v1/console/me` while its status is 200; {@link FAKE_ME} by default. */
  me: unknown;
  /** Answers every request except `GET /v1/console/me`; undefined (the default) is 404. */
  answer: FakeRoute;
  readonly requests: RecordedConsoleRequest[];
  close(): Promise<void>;
}

async function readBody(request: IncomingMessage): Promise<string> {
  const chunks: Buffer[] = [];
  for await (const chunk of request) {
    chunks.push(chunk as Buffer);
  }
  return Buffer.concat(chunks).toString('utf8');
}

export async function startFakeConsole(): Promise<FakeConsole> {
  const requests: RecordedConsoleRequest[] = [];
  const state: { meStatus: FakeConsoleStatus; me: unknown; answer: FakeRoute } = { meStatus: 200, me: FAKE_ME, answer: () => undefined };
  const server: Server = createServer((request, response) => {
    void readBody(request).then((body) => {
      requests.push({
        method: request.method,
        url: request.url,
        authorization: request.headers.authorization,
        cookie: request.headers.cookie,
        ...(typeof request.headers['idempotency-key'] === 'string' ? { idempotencyKey: request.headers['idempotency-key'] } : {}),
        ...(typeof request.headers['x-confirm-delete'] === 'string' ? { confirmDelete: request.headers['x-confirm-delete'] } : {}),
        body,
      });
      const method = request.method ?? 'GET';
      const url = request.url ?? '/';
      const isMe = method === 'GET' && url === '/v1/console/me';
      if (isMe && state.meStatus === 200) {
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify(state.me));
        return;
      }
      const answer: FakeAnswer =
        (isMe ? undefined : state.answer({ method, url, body })) ??
        ({ status: isMe ? state.meStatus : 404, problem: {} } as FakeAnswer);
      if (answer.delayMs !== undefined) {
        setTimeout(() => respond(response, answer), answer.delayMs);
        return;
      }
      respond(response, answer);
    });
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;

  /** Writes a route's answer (after its delay, when it has one). */
  function respond(response: ServerResponse, answer: FakeAnswer): void {
    if ('json' in answer) {
      response.writeHead(answer.status, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(answer.json));
      return;
    }
    if ('text' in answer) {
      response.writeHead(answer.status, { 'Content-Type': 'application/json' });
      response.end(answer.text);
      return;
    }
    if (!('problem' in answer)) {
      response.writeHead(204);
      response.end();
      return;
    }
    const headers: Record<string, string> = { 'Content-Type': 'application/problem+json' };
    if (answer.retryAfter !== undefined) {
      headers['Retry-After'] = answer.retryAfter;
    }
    response.writeHead(answer.status, headers);
    response.end(
      JSON.stringify({
        type: answer.problem.type ?? 'about:blank',
        title: answer.problem.title ?? TITLES[answer.status] ?? 'Error',
        status: answer.status,
        ...(answer.problem.detail === undefined ? {} : { detail: answer.problem.detail }),
        ...(answer.problem.errors === undefined ? {} : { errors: answer.problem.errors }),
        ...(answer.problem.extensions ?? {}),
      }),
    );
  }

  return {
    baseUrl: `http://localhost:${port}`,
    get meStatus() {
      return state.meStatus;
    },
    set meStatus(status) {
      state.meStatus = status;
    },
    get me() {
      return state.me;
    },
    set me(body) {
      state.me = body;
    },
    get answer() {
      return state.answer;
    },
    set answer(route) {
      state.answer = route;
    },
    requests,
    close() {
      server.closeAllConnections();
      return new Promise((resolve) => server.close(() => resolve()));
    },
  };
}
