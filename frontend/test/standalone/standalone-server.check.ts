import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import type { ChildProcess } from 'node:child_process';
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { after, before, describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { FAKE_ME, startFakeConsole } from '../support/fake-console.ts';
import type { FakeConsole } from '../support/fake-console.ts';
import { startFakeOidc } from '../support/fake-oidc.ts';
import type { FakeOidc } from '../support/fake-oidc.ts';

// The built standalone server (`npm run build`, then `npm run test:standalone`) against the fake
// realm and a fake console API, driven over HTTP like a browser that does not follow redirects.
// Unit tests load one module graph, but Next.js evaluates a server module once per bundle
// (ADR-037 note 3), so the BFF's paths from the Bff that register() creates into a route handler
// or a page are proven here, on the real build: docs/FRONTEND_PLAN.md F.2 H.3, H.7 and H.9.

const FRONTEND_ROOT = fileURLToPath(new URL('../..', import.meta.url));
const SERVER = path.join(FRONTEND_ROOT, '.next', 'standalone', 'server.js');
// A protected page of step F.4 that needs only GET /v1/console/me (FAKE_ME has no memberships).
const PROTECTED_PATH = '/onboarding';
const STARTUP_DEADLINE_MS = 20_000;

let oidc: FakeOidc;
let consoleApi: FakeConsole;
let server: ChildProcess;
let secretDirectory: string;
let base: string;
let origin: string;
const serverOutput: string[] = [];

async function freePort(): Promise<number> {
  const probe = createServer();
  await new Promise<void>((resolve) => probe.listen(0, '127.0.0.1', resolve));
  const { port } = probe.address() as AddressInfo;
  await new Promise((resolve) => probe.close(resolve));
  return port;
}

async function waitUntilHealthy(): Promise<void> {
  const deadline = Date.now() + STARTUP_DEADLINE_MS;
  while (Date.now() < deadline) {
    assert.equal(server.exitCode, null, `the standalone server exited:\n${serverOutput.join('')}`);
    try {
      if ((await fetch(`${base}/healthz`)).status === 200) {
        return;
      }
    } catch {
      // Not listening yet.
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  assert.fail(`the standalone server did not answer /healthz within ${STARTUP_DEADLINE_MS} ms`);
}

before(async () => {
  assert.ok(existsSync(SERVER), `${SERVER} is missing: run npm run build first`);
  oidc = await startFakeOidc();
  consoleApi = await startFakeConsole();
  secretDirectory = mkdtempSync(path.join(tmpdir(), 'hookrelay-standalone-'));
  const secretFile = path.join(secretDirectory, 'keycloak-dashboard-client-secret');
  writeFileSync(secretFile, `${oidc.clientSecret}\n`, { mode: 0o600 });
  const port = await freePort();
  base = `http://127.0.0.1:${port}`;
  origin = `http://localhost:${port}`;
  server = spawn(process.execPath, [SERVER], {
    cwd: path.dirname(SERVER),
    env: {
      PATH: process.env['PATH'] ?? '',
      HOME: tmpdir(),
      NODE_ENV: 'production',
      NEXT_TELEMETRY_DISABLED: '1',
      PORT: String(port),
      HOSTNAME: '127.0.0.1',
      HOOKRELAY_DASHBOARD_ORIGIN: origin,
      HOOKRELAY_BACKEND_INTERNAL_URL: consoleApi.baseUrl,
      HOOKRELAY_OIDC_ISSUER: oidc.issuer,
      HOOKRELAY_OIDC_INTERNAL_BASE_URL: oidc.internalBaseUrl,
      HOOKRELAY_OIDC_CLIENT_ID: oidc.clientId,
      HOOKRELAY_KEYCLOAK_ACCOUNT_URL: `${oidc.issuer}/account`,
      HOOKRELAY_OIDC_CLIENT_SECRET_FILE: secretFile,
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  server.stdout?.on('data', (chunk: Buffer) => serverOutput.push(chunk.toString('utf8')));
  server.stderr?.on('data', (chunk: Buffer) => serverOutput.push(chunk.toString('utf8')));
  await waitUntilHealthy();
});

after(async () => {
  if (server.exitCode === null) {
    const exited = new Promise((resolve) => server.once('exit', resolve));
    server.kill('SIGTERM');
    await exited;
  }
  await consoleApi.close();
  await oidc.close();
  rmSync(secretDirectory, { recursive: true, force: true });
});

/** The dashboard cookies a browser would hold, from the server's `Set-Cookie` headers. */
class Browser {
  readonly cookies = new Map<string, string>();

  async get(pathAndQuery: string): Promise<Response> {
    const cookie = [...this.cookies].map(([name, value]) => `${name}=${value}`).join('; ');
    const response = await fetch(new URL(pathAndQuery, base), {
      redirect: 'manual',
      headers: cookie === '' ? {} : { cookie },
    });
    for (const line of response.headers.getSetCookie()) {
      const [pair = ''] = line.split(';');
      const separator = pair.indexOf('=');
      const name = pair.slice(0, separator);
      const value = pair.slice(separator + 1);
      if (/;\s*Max-Age=0(?:;|$)/i.test(line) || value === '') {
        this.cookies.delete(name);
      } else {
        this.cookies.set(name, value);
      }
    }
    return response;
  }

  /** `/auth/login`, the fake realm's authorization endpoint (SSO session: no form), `/auth/callback`. */
  async signIn(returnTo: string): Promise<Response> {
    const login = await this.get(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
    assert.equal(login.status, 303);
    const callbackUrl = await oidc.authorize(new URL(login.headers.get('location') ?? ''));
    return this.get(callbackUrl.pathname + callbackUrl.search);
  }
}

/** Path and query of a redirect's `Location`, which must stay on the dashboard origin. */
function redirectTarget(response: Response): string {
  const value = response.headers.get('location');
  assert.ok(value, `status ${response.status} without Location`);
  const target = new URL(value, origin);
  assert.equal(target.origin, origin);
  return target.pathname + target.search;
}

function secretsIssuedSoFar(): string[] {
  return [
    ...oidc.issued.accessTokens,
    ...oidc.issued.refreshTokens,
    ...oidc.issued.idTokens,
    ...oidc.issued.codes,
    oidc.clientSecret,
  ];
}

// ==================== SESSION PATH TESTS ====================

describe('standalone server', () => {
  test('givenSignedIn_whenProtectedPageRendered_thenUserShownAndEveryScriptCarriesTheResponseNonce', async () => {
    // Given
    consoleApi.meStatus = 200;
    const browser = new Browser();
    const callback = await browser.signIn(PROTECTED_PATH);
    assert.equal(callback.status, 303);
    assert.equal(redirectTarget(callback), PROTECTED_PATH);

    // When
    const page = await browser.get(PROTECTED_PATH);

    // Then
    assert.equal(page.status, 200);
    const html = await page.text();
    assert.ok(html.includes('Create your organization'));
    assert.ok(html.includes(FAKE_ME.email), 'the layout shows the email from GET /v1/console/me');
    const nonce = /'nonce-([^']+)'/.exec(page.headers.get('content-security-policy') ?? '')?.[1];
    assert.ok(nonce, 'no nonce in the response CSP');
    // Case-insensitive, as HTML tag names are: an upper-case <SCRIPT> without the nonce must fail too.
    const scripts = [...html.matchAll(/<script\b[^>]*>/gi)].map((match) => match[0]);
    assert.ok(scripts.length > 0);
    assert.deepEqual(
      scripts.filter((tag) => !tag.includes(`nonce="${nonce}"`)),
      [],
    );
    const session = browser.cookies.get('__Host-hr_session') ?? 'no session cookie';
    assert.deepEqual(
      [...secretsIssuedSoFar(), session].filter((secret) => html.includes(secret)),
      [],
    );
    assert.equal(consoleApi.requests.at(-1)?.authorization, `Bearer ${oidc.issued.accessTokens.at(-1) ?? ''}`);
    assert.equal(consoleApi.requests.at(-1)?.cookie, undefined);
  });

  test('givenPersistentBackend401AfterFreshLogin_whenProtectedPageRequested_thenSessionEndedFreshThenErrorPageWithoutRedirect', async () => {
    // Given: every console call answers 401 (for example a user in DELETION_PENDING)
    consoleApi.meStatus = 401;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    const deadCookie = browser.cookies.get('__Host-hr_session');
    assert.ok(deadCookie);

    // When
    const render = await browser.get(PROTECTED_PATH);
    const ended = await browser.get(redirectTarget(render));

    // Then: the render ended the session and sent the browser to the loop breaker with fresh=1,
    // which shows the error page with a sign-out form instead of signing in again
    assert.equal(render.status, 307);
    assert.equal(redirectTarget(render), `/auth/session-ended?returnTo=${encodeURIComponent(PROTECTED_PATH)}&fresh=1`);
    assert.equal(ended.status, 200);
    assert.equal(ended.headers.get('location'), null);
    const page = await ended.text();
    assert.match(page, /We could not open your dashboard/);
    assert.match(page, /<form method="post" action="\/auth\/logout"><button type="submit">Sign out<\/button><\/form>/);
    assert.equal(browser.cookies.get('__Host-hr_session'), undefined);
    // The store entry is gone too: the old cookie names no session any more
    browser.cookies.set('__Host-hr_session', deadCookie);
    const replay = await browser.get(PROTECTED_PATH);
    assert.equal(replay.status, 307);
    assert.equal(redirectTarget(replay), `/auth/session-ended?returnTo=${encodeURIComponent(PROTECTED_PATH)}`);
  });

  test('givenTokenEndpointUnreachable_whenCallbackHandled_then502SignInUnavailable', async () => {
    // Given
    const browser = new Browser();
    const login = await browser.get(`/auth/login?returnTo=${encodeURIComponent(PROTECTED_PATH)}`);
    const callbackUrl = await oidc.authorize(new URL(login.headers.get('location') ?? ''));
    oidc.behaviour.tokenEndpointDown = true;

    // When
    const callback = await browser.get(callbackUrl.pathname + callbackUrl.search);

    // Then
    oidc.behaviour.tokenEndpointDown = false;
    assert.equal(callback.status, 502);
    assert.match(await callback.text(), /Sign-in is unavailable/);
    assert.equal(browser.cookies.get('__Host-hr_session'), undefined);
  });

  test('givenHeadRequest_whenSignInRouteAsked_then405WithoutLoginCookieAndOptionsOmitsHead', async () => {
    // Given / When: Next.js answers HEAD with the GET handler unless the route exports HEAD
    const head = await fetch(new URL(`/auth/login?returnTo=${encodeURIComponent(PROTECTED_PATH)}`, base), {
      method: 'HEAD',
      redirect: 'manual',
    });
    const options = await fetch(new URL('/auth/login', base), { method: 'OPTIONS', redirect: 'manual' });

    // Then: no login transaction, so no cookie and no Location (the PR #53 review saw 303 and a cookie)
    assert.equal(head.status, 405);
    assert.equal(head.headers.get('allow'), 'GET, OPTIONS');
    assert.equal(head.headers.get('location'), null);
    assert.deepEqual(head.headers.getSetCookie(), []);
    assert.equal(options.status, 204);
    assert.equal(options.headers.get('allow'), 'GET, OPTIONS');
  });

  test('givenLookalikesOfExcludedPaths_whenRequested_thenProxyHeadersAndOriginCheckApply', async () => {
    for (const path of ['/favicon.icoX', '/_next/staticX/a.js', '/_next/imageX']) {
      // Given / When: a page request and a cross-site POST to a path that only resembles an exclusion
      const page = await fetch(new URL(path, base), { redirect: 'manual' });
      const post = await fetch(new URL(path, base), {
        method: 'POST',
        redirect: 'manual',
        headers: { origin: 'https://evil.example', 'content-type': 'text/plain' },
        body: 'x',
      });

      // Then: the proxy ran for both (the review of F.2 found these answered without its headers)
      assert.match(page.headers.get('content-security-policy') ?? '', /'nonce-/, path);
      assert.equal(page.headers.get('x-content-type-options'), 'nosniff', path);
      assert.equal(post.status, 403, path);
    }
  });

  test('givenTheRunsAbove_whenServerOutputRead_thenNoTokenCodeOrSecretAndNoUnhandledError', () => {
    // Given / When
    const lines = serverOutput.join('').split('\n');

    // Then
    assert.deepEqual(
      lines.filter((line) => secretsIssuedSoFar().some((secret) => line.includes(secret))),
      [],
    );
    assert.deepEqual(
      lines.filter((line) => line.includes('⨯') || line.includes('Error:')),
      [],
    );
    assert.ok(lines.some((line) => line.includes('"outcome":"session_ended"')));
  });
});

// ==================== ERROR CORRELATION TESTS ====================

// After the test above, which asserts that the earlier runs logged no error: this one makes Next.js
// log one.
describe('standalone server errors', () => {
  test('givenConsoleUnavailable_whenProtectedPageRendered_thenErrorPageCarriesRequestIdAndLogTiesItToTheDigest', async () => {
    // Given: a signed-in browser, then GET /v1/console/me answers 503, so the dashboard layout fails
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    consoleApi.meStatus = 503;
    const cookie = [...browser.cookies].map(([name, value]) => `${name}=${value}`).join('; ');
    const requestId = 'req-standalone-error-1';
    const logged = serverOutput.length;

    // When
    const page = await fetch(new URL(PROTECTED_PATH, base), { redirect: 'manual', headers: { cookie, 'x-request-id': requestId } });
    const html = await page.text();

    // Then: the document carries the request ID for error.tsx (an error during server rendering sends
    // Next.js's error shell, and the browser renders <body data-request-id> from the page's React
    // Server Components payload), the error's digest is in the page, and one log line holds both,
    // without the error's message
    consoleApi.meStatus = 200;
    assert.match(html, new RegExp(`data-request-id(?:="|\\\\":\\\\")${requestId}`));
    assert.doesNotMatch(html, /The console API answered/);
    const deadline = Date.now() + 5_000;
    let entries: Array<Record<string, unknown>> = [];
    while (entries.length === 0 && Date.now() < deadline) {
      entries = serverOutput
        .slice(logged)
        .join('')
        .split('\n')
        .filter((line) => line.includes('"event":"bff_request_error"'))
        .map((line) => JSON.parse(line) as Record<string, unknown>);
      if (entries.length === 0) {
        await new Promise((resolve) => setTimeout(resolve, 50));
      }
    }
    const entry = entries.find((candidate) => candidate['requestId'] === requestId);
    assert.ok(entry, `no bff_request_error line for ${requestId}`);
    assert.match(String(entry['digest']), /^[A-Za-z0-9_-]+$/);
    assert.ok(html.includes(String(entry['digest'])), 'the page carries the digest that the log line names');
    assert.equal(entry['routeType'], 'render');
    assert.ok(!JSON.stringify(entry).includes('503'));
  });
});
