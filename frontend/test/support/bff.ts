import assert from 'node:assert/strict';

import { createBff } from '#server/bff.ts';
import type { Bff, BffDependencies } from '#server/bff.ts';
import { parseConfig } from '#server/config.ts';
import type { DashboardConfig, Environment } from '#server/config.ts';
import { handleCallback, handleLogin } from '#server/oidc/handlers.ts';
import { SESSION_COOKIE } from '#server/session/cookies.ts';

import type { FakeOidc } from './fake-oidc.ts';

export const DASHBOARD_ORIGIN = 'http://localhost:3001';
export const SECRET_PATH = '/run/secrets/keycloak-dashboard-client-secret';

/** A clock the test moves; starts at the real time, because openid-client checks `exp` and `iat` with it. */
export class TestClock {
  current = Date.now();

  readonly now = (): number => this.current;

  advance(milliseconds: number): void {
    this.current += milliseconds;
  }
}

export function testEnvironment(oidc: Pick<FakeOidc, 'issuer' | 'internalBaseUrl' | 'clientId'>): Environment {
  return {
    HOOKRELAY_DASHBOARD_ORIGIN: DASHBOARD_ORIGIN,
    HOOKRELAY_BACKEND_INTERNAL_URL: 'http://localhost:8080',
    HOOKRELAY_OIDC_ISSUER: oidc.issuer,
    HOOKRELAY_OIDC_INTERNAL_BASE_URL: oidc.internalBaseUrl,
    HOOKRELAY_OIDC_CLIENT_ID: oidc.clientId,
    HOOKRELAY_KEYCLOAK_ACCOUNT_URL: `${oidc.issuer}/account`,
    HOOKRELAY_OIDC_CLIENT_SECRET_FILE: SECRET_PATH,
  };
}

export function testConfig(oidc: FakeOidc, overrides: Environment = {}): DashboardConfig {
  return parseConfig({ ...testEnvironment(oidc), ...overrides }, (path) => {
    assert.equal(path, SECRET_PATH);
    return Buffer.from(`${oidc.clientSecret}\n`);
  });
}

export function testBff(oidc: FakeOidc, dependencies: BffDependencies = {}, overrides: Environment = {}): Bff {
  return createBff(testConfig(oidc, overrides), { write: () => undefined, ...dependencies });
}

/** The cookies a browser would hold for the dashboard origin, from the BFF's `Set-Cookie` headers. */
export class CookieJar {
  readonly #cookies = new Map<string, string>();

  apply(response: Response): void {
    for (const line of response.headers.getSetCookie()) {
      const [pair = ''] = line.split(';');
      const separator = pair.indexOf('=');
      const name = pair.slice(0, separator).trim();
      const value = pair.slice(separator + 1).trim();
      if (/;\s*Max-Age=0(?:;|$)/i.test(line) || value === '') {
        this.#cookies.delete(name);
      } else {
        this.#cookies.set(name, value);
      }
    }
  }

  set(name: string, value: string): void {
    this.#cookies.set(name, value);
  }

  get(name: string): string | undefined {
    return this.#cookies.get(name);
  }

  header(): string {
    return [...this.#cookies].map(([name, value]) => `${name}=${value}`).join('; ');
  }
}

/** A browser request to the dashboard with the jar's cookies. */
export function browserRequest(pathAndQuery: string, jar: CookieJar, init: RequestInit = {}): Request {
  const headers = new Headers(init.headers);
  const cookie = jar.header();
  if (cookie !== '') {
    headers.set('cookie', cookie);
  }
  return new Request(new URL(pathAndQuery, DASHBOARD_ORIGIN), { ...init, headers });
}

export function location(response: Response): URL {
  const value = response.headers.get('location');
  assert.ok(value, `status ${response.status} without Location`);
  return new URL(value, DASHBOARD_ORIGIN);
}

/** `/auth/login`, Keycloak's authorization endpoint (SSO session: no form), then `/auth/callback`. */
export async function signIn(
  bff: Bff,
  oidc: FakeOidc,
  jar: CookieJar,
  returnTo = '/organizations',
): Promise<{ readonly login: Response; readonly callback: Response; readonly callbackUrl: URL }> {
  const login = await handleLogin(browserRequest(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`, jar), bff);
  jar.apply(login);
  const callbackUrl = await oidc.authorize(location(login));
  const callback = await handleCallback(browserRequest(callbackUrl.pathname + callbackUrl.search, jar), bff);
  jar.apply(callback);
  return { login, callback, callbackUrl };
}

export function sessionCookieOf(response: Response): string | undefined {
  const line = response.headers.getSetCookie().find((value) => value.startsWith(`${SESSION_COOKIE}=`));
  return line?.split(';')[0]?.slice(SESSION_COOKIE.length + 1);
}
