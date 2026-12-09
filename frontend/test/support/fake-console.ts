import { createServer } from 'node:http';
import type { Server } from 'node:http';
import type { AddressInfo } from 'node:net';

/**
 * A fake console API for the BFF's tests: a Node `http` server on loopback that answers
 * `GET /v1/console/me` with {@link FAKE_ME} while {@link FakeConsole.meStatus} is 200, and with the
 * backend's problem document of that status otherwise. 401 stands for a user in DELETION_PENDING,
 * deactivated in HookRelay, or an audience misconfiguration: every console call answers 401. It
 * records what the BFF sent.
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
}

export type FakeConsoleStatus = 200 | 401 | 503;

const TITLES: Readonly<Record<Exclude<FakeConsoleStatus, 200> | 404, string>> = {
  401: 'Unauthorized',
  404: 'Not Found',
  503: 'Service Unavailable',
};

export interface FakeConsole {
  readonly baseUrl: string;
  meStatus: FakeConsoleStatus;
  readonly requests: RecordedConsoleRequest[];
  close(): Promise<void>;
}

export async function startFakeConsole(): Promise<FakeConsole> {
  const requests: RecordedConsoleRequest[] = [];
  const state: { meStatus: FakeConsoleStatus } = { meStatus: 200 };
  const server: Server = createServer((request, response) => {
    requests.push({
      method: request.method,
      url: request.url,
      authorization: request.headers.authorization,
      cookie: request.headers.cookie,
    });
    const status = request.method === 'GET' && request.url === '/v1/console/me' ? state.meStatus : 404;
    if (status === 200) {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(FAKE_ME));
      return;
    }
    response.writeHead(status, { 'Content-Type': 'application/problem+json' });
    response.end(JSON.stringify({ type: 'about:blank', title: TITLES[status], status }));
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;

  return {
    baseUrl: `http://localhost:${port}`,
    get meStatus() {
      return state.meStatus;
    },
    set meStatus(status) {
      state.meStatus = status;
    },
    requests,
    close() {
      server.closeAllConnections();
      return new Promise((resolve) => server.close(() => resolve()));
    },
  };
}
