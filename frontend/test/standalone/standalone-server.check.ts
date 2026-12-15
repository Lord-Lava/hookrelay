import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import type { ChildProcess } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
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
import { findIdleDeadline } from '../support/idle-wire.ts';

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
// How long the aged-session check waits after the render before it extends: inside the 60-second
// throttle, so only the extension's own touch can move the deadline meanwhile.
const EXTENSION_WAIT_MS = 5_000;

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

/**
 * The protected page, requested every 250 ms until `done` accepts the answer, at most `deadlineMs`
 * (bounded polling instead of a fixed wait; the answers before the accepted one are discarded).
 */
async function pollPage(browser: Browser, done: (response: Response) => boolean, deadlineMs: number): Promise<Response> {
  const deadline = performance.now() + deadlineMs;
  for (;;) {
    const response = await browser.get(PROTECTED_PATH);
    if (done(response)) {
      return response;
    }
    await response.arrayBuffer();
    assert.ok(performance.now() < deadline, `the page still answered ${response.status} after ${deadlineMs} ms`);
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
}

/** The default idle timeout of the configuration (HOOKRELAY_SESSION_IDLE_SECONDS unset: 1,800 seconds). */
const IDLE_MS = 1_800_000;

/** A Server Action's ID from the built standalone server's manifest, by its exported name. */
function actionId(exportedName: string): string {
  const manifest = JSON.parse(readFileSync(path.join(path.dirname(SERVER), '.next', 'server', 'server-reference-manifest.json'), 'utf8')) as {
    node: Record<string, { exportedName?: string }>;
  };
  const ids = Object.entries(manifest.node).filter(([, entry]) => entry.exportedName === exportedName).map(([id]) => id);
  assert.equal(ids.length, 1, `one Server Action named ${exportedName}`);
  return ids[0] ?? '';
}

/** A Server Action without arguments posted as the browser's runtime posts it, to the protected page. */
function postAction(browser: Browser, id: string, options: { readonly origin?: string | null } = {}): Promise<Response> {
  const headers: Record<string, string> = {
    cookie: [...browser.cookies].map(([name, value]) => `${name}=${value}`).join('; '),
    'next-action': id,
    accept: 'text/x-component',
    'content-type': 'text/plain;charset=UTF-8',
    // Next.js compares Origin with the forwarded host (Caddy sets it in front of the image): the
    // server listens on 127.0.0.1, the configured origin names localhost.
    'x-forwarded-host': new URL(origin).host,
  };
  const sentOrigin = options.origin === undefined ? origin : options.origin;
  if (sentOrigin !== null) {
    headers['origin'] = sentOrigin;
  }
  return fetch(new URL(PROTECTED_PATH, base), { method: 'POST', redirect: 'manual', headers, body: '[]' });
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

/** The proxy's headers on one response (docs/FRONTEND_PLAN.md F.2 H.8; F.9 I). */
function assertSecurityHeaders(response: Response, label: string): void {
  const policy = response.headers.get('content-security-policy') ?? '';
  assert.ok(/^default-src 'self'; script-src 'self' 'nonce-[A-Za-z0-9+/=]{24}' 'strict-dynamic';/.test(policy), `the nonce policy on ${label}`);
  assert.ok(policy.includes("frame-ancestors 'none'"), `frame-ancestors on ${label}`);
  assert.equal(response.headers.get('x-content-type-options'), 'nosniff', label);
  assert.equal(response.headers.get('referrer-policy'), 'same-origin', label);
  assert.equal(response.headers.get('permissions-policy'), 'camera=(), microphone=(), geolocation=(), payment=()', label);
  assert.equal(response.headers.get('cross-origin-opener-policy'), 'same-origin', label);
  assert.equal(response.headers.get('cross-origin-resource-policy'), 'same-origin', label);
  assert.ok((response.headers.get('cache-control') ?? '').split(',').map((directive) => directive.trim()).includes('no-store'), `no-store on ${label}`);
}

/** A plain form post to the theme route, as a browser sends it without JavaScript. */
function postTheme(browser: Browser, body: string, options: { readonly origin?: string | null } = {}): Promise<Response> {
  const headers: Record<string, string> = {
    cookie: [...browser.cookies].map(([name, value]) => `${name}=${value}`).join('; '),
    'content-type': 'application/x-www-form-urlencoded',
  };
  const sentOrigin = options.origin === undefined ? origin : options.origin;
  if (sentOrigin !== null) {
    headers['origin'] = sentOrigin;
  }
  return fetch(new URL('/account/theme', base), { method: 'POST', redirect: 'manual', headers, body });
}

/** The `data-theme` of a document's `<html>` element, as the server sent it. */
function documentTheme(html: string): string | undefined {
  return /<html\b[^>]*\sdata-theme="([^"]*)"/i.exec(html)?.[1];
}

/** A document's script elements with the nonce value blanked, and every inline script's text. */
function scriptsOf(html: string): { readonly tags: string[]; readonly inline: string[] } {
  const tags = [...html.matchAll(/<script\b[^>]*>/gi)].map((match) => match[0].replace(/nonce="[^"]*"/, 'nonce=""'));
  const inline = [...html.matchAll(/<script\b(?![^>]*\ssrc=)[^>]*>([\s\S]*?)<\/script>/gi)].map((match) => match[1] ?? '');
  return { tags, inline };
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

  test('givenSignedIn_whenIdleDeadlineReadThenExtended_thenReadLeavesTheSessionAndExtendTouchesIt', async () => {
    // Given: a session 1.5 seconds old (inside the 60-second throttle of an ordinary read), and the
    // real IDs of the idle warning's two Server Actions from the build's manifest
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    await new Promise((resolve) => setTimeout(resolve, 1_500));
    const read = actionId('getIdleDeadline');
    const extend = actionId('extendSession');
    const consoleCalls = consoleApi.requests.length;
    const grants = oidc.tokenRequests.length;

    // When: the deadline is read, then extended
    const before = await postAction(browser, read);
    const afterRead = await postAction(browser, read);
    const extended = await postAction(browser, extend);

    // Then: each answer is the IdleDeadline JSON in the Flight response (the form the e2e tests
    // rewrite); the reads did not touch the session (the remaining time went down, not back to the
    // full 30 minutes) and rendered nothing (no console call, no token grant); the extension did
    for (const response of [before, afterRead, extended]) {
      assert.equal(response.status, 200);
      assert.match(response.headers.get('content-type') ?? '', /^text\/x-component/);
    }
    const [first, second, third] = await Promise.all([before.text(), afterRead.text(), extended.text()]).then((bodies) => bodies.map(findIdleDeadline));
    assert.ok(first?.session === 'live' && second?.session === 'live' && third?.session === 'live', 'three live deadlines');
    assert.equal(first.limit, 'idle');
    assert.ok(first.remainingMs <= IDLE_MS - 1_400 && first.remainingMs > IDLE_MS - 20_000, `read ${first.remainingMs}`);
    assert.ok(second.remainingMs <= first.remainingMs, 'a read does not move the deadline');
    assert.ok(third.remainingMs > IDLE_MS - 1_000, `extended ${third.remainingMs}`);
    assert.equal(consoleApi.requests.length, consoleCalls);
    assert.equal(oidc.tokenRequests.length, grants);
  });

  test('givenSessionOlderThanTheThrottle_whenPageRenderedAndExtended_thenEachMovesTheDeadline', async () => {
    // Given: a session a little over a minute old, past the 60-second throttle, so the deadline the
    // read reports has visibly run down
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    await new Promise((resolve) => setTimeout(resolve, 61_000));

    // When: a read; a dashboard page rendered (as a soft navigation does); a read; then, a few
    // seconds later (inside the throttle the render restarted, so only the extension can move the
    // deadline), a read and an extension
    const read = findIdleDeadline(await (await postAction(browser, actionId('getIdleDeadline'))).text());
    const page = await browser.get(PROTECTED_PATH);
    const afterRender = findIdleDeadline(await (await postAction(browser, actionId('getIdleDeadline'))).text());
    await new Promise((resolve) => setTimeout(resolve, EXTENSION_WAIT_MS));
    const beforeExtension = findIdleDeadline(await (await postAction(browser, actionId('getIdleDeadline'))).text());
    const extended = findIdleDeadline(await (await postAction(browser, actionId('extendSession'))).text());

    // Then: the read shows the minute gone; the render past the throttle touched the session, so the
    // next read has the minute back (the server half of the e2e navigation test, F.9 PR review 9);
    // the wait ran the deadline down again, and the extension gives back the seconds waited,
    // leaving the full idle timeout (without its touch the deadline would stay where the last read
    // found it)
    assert.equal(page.status, 200);
    assert.ok(
      read?.session === 'live' && afterRender?.session === 'live' && beforeExtension?.session === 'live' && extended?.session === 'live',
      'four live deadlines',
    );
    assert.ok(read.remainingMs <= IDLE_MS - 61_000, `read ${read.remainingMs}`);
    assert.ok(afterRender.remainingMs - read.remainingMs >= 55_000, `moved by the render ${afterRender.remainingMs - read.remainingMs}`);
    assert.ok(afterRender.remainingMs - beforeExtension.remainingMs >= EXTENSION_WAIT_MS - 1_000, `run down by the wait ${afterRender.remainingMs - beforeExtension.remainingMs}`);
    assert.ok(extended.remainingMs - beforeExtension.remainingMs >= EXTENSION_WAIT_MS - 1_000, `moved by the extension ${extended.remainingMs - beforeExtension.remainingMs}`);
    assert.ok(extended.remainingMs > IDLE_MS - 1_000, `extended ${extended.remainingMs}`);
  });

  test('givenServerActionAnswer_whenHeadersInspected_thenSecurityHeadersPresent', async () => {
    // Given
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);

    // When
    const action = await postAction(browser, actionId('getIdleDeadline'));

    // Then
    assert.equal(action.status, 200);
    assertSecurityHeaders(action, 'a Server Action answer');
  });

  test('givenIdleActions_whenPostedCrossOriginOrForAnUnknownSession_thenForbiddenOrEnded', async () => {
    // Given
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    const extend = actionId('extendSession');

    // When: another origin, no Origin at all, and a well-formed cookie that names no session
    const foreign = await postAction(browser, extend, { origin: 'https://evil.example' });
    const missing = await postAction(browser, extend, { origin: null });
    browser.cookies.set('__Host-hr_session', 'A'.repeat(43));
    const unknown = await postAction(browser, actionId('getIdleDeadline'));

    // Then: the proxy refuses both cross-origin posts before Next.js runs the action; the unknown
    // session is ended, not an error
    assert.equal(foreign.status, 403);
    assert.equal(missing.status, 403);
    assert.equal(unknown.status, 200);
    assert.deepEqual(findIdleDeadline(await unknown.text()), { session: 'ended' });
  });

  // ==================== THEME TESTS (decisions #70 and #71) ====================

  test('givenThemeCookies_whenPublicPageRendered_thenHtmlCarriesTheAllowlistedThemeAndDarkOtherwise', async () => {
    // Given: no cookie, each allowlisted value, an invalid one, and a lookalike without the prefix
    const cases: ReadonlyArray<readonly [string | null, string]> = [
      [null, 'dark'],
      ['__Host-hr_theme=dark', 'dark'],
      ['__Host-hr_theme=light', 'light'],
      ['__Host-hr_theme=system', 'system'],
      ['__Host-hr_theme=sepia', 'dark'],
      ['__Host-hr_theme=%22%3E%3Cscript%3E', 'dark'],
      ['hr_theme=light', 'dark'],
    ];

    for (const [cookie, expected] of cases) {
      // When: the server's HTML, before any script could run
      const page = await fetch(new URL('/signed-out', base), { headers: cookie === null ? {} : { cookie } });

      // Then
      assert.equal(page.status, 200);
      assert.equal(documentTheme(await page.text()), expected, `cookie ${cookie ?? 'none'}`);
    }
  });

  test('givenEachTheme_whenPageRendered_thenSameScriptsEachWithTheNonceNoThemeScriptAndTheSamePolicy', async () => {
    // Given
    const render = async (cookie: string): Promise<Response> => fetch(new URL('/signed-out', base), { headers: { cookie } });
    const dark = await render('__Host-hr_theme=dark');
    const light = await render('__Host-hr_theme=light');
    const system = await render('__Host-hr_theme=system');
    const policyShape = (response: Response): string => (response.headers.get('content-security-policy') ?? '').replace(/'nonce-[^']+'/g, "'nonce-'");

    // When
    const pages = await Promise.all([dark, light, system].map(async (response) => ({ response, html: await response.text() })));

    // Then: the theme adds no script, no inline code that reads or sets it, and no policy change
    const [first, ...others] = pages.map(({ html }) => scriptsOf(html).tags);
    for (const tags of others) {
      assert.deepEqual(tags, first);
    }
    for (const { response, html } of pages) {
      const nonce = /'nonce-([^']+)'/.exec(response.headers.get('content-security-policy') ?? '')?.[1];
      assert.ok(nonce);
      assert.deepEqual(scriptsOf(html).tags.filter((tag) => !tag.includes('nonce=""')), []);
      assert.deepEqual([...html.matchAll(/<script\b[^>]*>/gi)].filter((match) => !match[0].includes(`nonce="${nonce}"`)), []);
      for (const code of scriptsOf(html).inline) {
        assert.doesNotMatch(code, /matchMedia|prefers-color-scheme|localStorage|sessionStorage|document\.cookie|documentElement/);
      }
      assert.equal(policyShape(response), policyShape(dark));
      assertSecurityHeaders(response, 'a themed page');
    }
  });

  test('givenSignedIn_whenThemePostedFromTheDashboardOrigin_then303CookieAndTheNextRenderUsesIt', async () => {
    // Given
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    const session = browser.cookies.get('__Host-hr_session');

    // When
    const saved = await postTheme(browser, 'theme=light');

    // Then: Post/Redirect/Get to the Appearance section, the cookie with its attributes, the session kept
    assert.equal(saved.status, 303);
    assert.equal(saved.headers.get('location'), `${origin}/account#appearance`);
    assert.deepEqual(saved.headers.getSetCookie(), ['__Host-hr_theme=light; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=31536000']);
    assertSecurityHeaders(saved, 'the theme answer');
    browser.cookies.set('__Host-hr_theme', 'light');
    const page = await browser.get(PROTECTED_PATH);
    assert.equal(page.status, 200);
    assert.equal(documentTheme(await page.text()), 'light');
    assert.equal(browser.cookies.get('__Host-hr_session'), session);
  });

  test('givenThemePosts_whenCrossOriginWithoutOriginOrInvalid_thenRefusedWithoutACookie', async () => {
    // Given
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);

    // When
    const foreign = await postTheme(browser, 'theme=light', { origin: 'https://evil.example' });
    const missing = await postTheme(browser, 'theme=light', { origin: null });
    const invalid = await postTheme(browser, 'theme=sepia');
    const signedOut = await postTheme(new Browser(), 'theme=light');

    // Then: the proxy refuses the first two, the handler the third, and without a session cookie the
    // path is protected like any other
    assert.equal(foreign.status, 403);
    assert.equal(missing.status, 403);
    assert.equal(invalid.status, 400);
    assert.equal(signedOut.status, 303);
    assert.match(signedOut.headers.get('location') ?? '', /\/auth\/login\?returnTo=%2Faccount%2Ftheme$/);
    for (const response of [foreign, missing, invalid, signedOut]) {
      assert.deepEqual(response.headers.getSetCookie().filter((line) => line.startsWith('__Host-hr_theme=')), []);
    }
  });

  test('givenThemePostWithoutASession_whenSignInReturnsToTheRoute_thenBackOnTheAccountPageNot405', async () => {
    // Given: a post whose session cookie is gone (signed out in another tab, idle expiry)
    consoleApi.meStatus = 200;
    const browser = new Browser();
    const refused = await postTheme(browser, 'theme=light');
    assert.equal(refused.status, 303);
    const login = new URL(refused.headers.get('location') ?? '', origin);
    const returnTo = login.searchParams.get('returnTo') ?? '';

    // When: the sign-in completes and the browser follows its returnTo with a GET
    await browser.signIn(returnTo);
    const back = await browser.get(returnTo);

    // Then: back to the theme choice, no cookie set, no 405
    assert.equal(returnTo, '/account/theme');
    assert.equal(back.status, 303);
    assert.equal(redirectTarget(back), '/account');
    assert.equal(new URL(back.headers.get('location') ?? '', origin).hash, '#appearance');
    assert.equal(browser.cookies.get('__Host-hr_theme'), undefined);
    assertSecurityHeaders(back, 'the theme route GET');
  });

  test('givenKeycloakUnreachableWithExpiredAccessToken_whenProtectedPageRequested_thenSignInUnavailablePageAndRecoveryWithoutSignIn', async () => {
    // Given: S-A1 of the game day of 2026-12-14 (the built server answered 500 here): a session with
    // a one-second access token, and a token endpoint that stops answering right after the sign-in
    consoleApi.meStatus = 200;
    oidc.behaviour.accessTokenSeconds = 1;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    delete oidc.behaviour.accessTokenSeconds;
    oidc.behaviour.tokenEndpointDown = true;
    const session = browser.cookies.get('__Host-hr_session');

    // When: the page until its access token has expired (bounded polling), the page it redirects to,
    // and the page again while refreshes are paused
    const render = await pollPage(browser, (response) => response.status === 307, 5_000);
    const unavailable = await browser.get(redirectTarget(render));
    const grants = oidc.tokenRequests.length;
    const startedAgain = performance.now();
    const again = await browser.get(PROTECTED_PATH);
    const againMs = performance.now() - startedAgain;

    // Then: a redirect from the console page (never a 5xx there), a 503 page that keeps the session,
    // and no grant attempt while the refreshes are paused
    assert.equal(redirectTarget(render), `/auth/sign-in-unavailable?returnTo=${encodeURIComponent(PROTECTED_PATH)}`);
    assert.equal(unavailable.status, 503);
    assert.equal(unavailable.headers.get('retry-after'), '10');
    assertSecurityHeaders(unavailable, 'the sign-in unavailable page');
    const page = await unavailable.text();
    assert.match(page, /Sign-in is temporarily unavailable/);
    assert.match(page, /You are still signed in/);
    assert.ok(page.includes(`<a href="${PROTECTED_PATH}">Try again</a>`));
    assert.equal(again.status, 307);
    assert.equal(oidc.tokenRequests.length, grants);
    assert.ok(againMs < 1_000, `the render while refreshes are paused took ${Math.round(againMs)} ms`);
    assert.equal(browser.cookies.get('__Host-hr_session'), session);

    // When: Keycloak answers again; the page is polled until the pause (REFRESH_RETRY_AFTER_MS, 10 s) ends
    oidc.behaviour.tokenEndpointDown = false;
    const recovered = await pollPage(browser, (response) => response.status !== 307, 15_000);

    // Then: one refresh grant of the kept session, and the page renders without a new sign-in
    assert.equal(recovered.status, 200);
    assert.ok((await recovered.text()).includes(FAKE_ME.email));
    assert.equal(oidc.tokenRequests.length, grants + 1);
    assert.equal(oidc.tokenRequests.at(-1)?.form.get('grant_type'), 'refresh_token');
    assert.equal(browser.cookies.get('__Host-hr_session'), session);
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

  // After the output check on purpose: this run logs the unexpected error the server meets.
  test('givenMalformedConsoleAnswer_whenPageRendered_thenServerErrorPageWithSecurityHeaders', async () => {
    // Given: a console answer that fails its schema (an unexpected error, not a problem the DAL maps)
    consoleApi.meStatus = 200;
    const browser = new Browser();
    await browser.signIn(PROTECTED_PATH);
    consoleApi.me = { unexpected: true };

    // When
    const failed = await browser.get(PROTECTED_PATH);
    consoleApi.me = FAKE_ME;

    // Then: the 500 document (app/error.tsx renders in the browser) carries the proxy's headers
    assert.equal(failed.status, 500);
    assertSecurityHeaders(failed, 'the 500 page');
    assert.ok((await failed.text()).includes('id="__next_error__"'), 'the error document');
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
