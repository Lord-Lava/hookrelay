import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { after, before, beforeEach, describe, test } from 'node:test';

import { DEFAULT_THEME, parseTheme, THEMES } from '#lib/theme.ts';
import type { Bff } from '#server/bff.ts';
import { THEME_COOKIE } from '#server/session/cookies.ts';
import { handleThemeChoice, handleThemeReturn, THEME_MAX_BODY_BYTES, themeOfCookieHeader } from '#server/theme.ts';

import { browserRequest, CookieJar, DASHBOARD_ORIGIN, signIn, TestClock, testBff } from './support/bff.ts';
import { startFakeOidc } from './support/fake-oidc.ts';
import type { FakeOidc } from './support/fake-oidc.ts';

// The theme choice of maintainer decisions #70 and #71 (docs/design/dashboard.md section C, ADR-037
// amendment): an allowlisted cookie that only the server reads, dark when it is missing or
// invalid; set by a same-origin form post to /account/theme that touches no other cookie.

const COOKIE_LINE = /^__Host-hr_theme=(dark|light|system); Path=\/; Secure; HttpOnly; SameSite=Lax; Max-Age=31536000$/;

let oidc: FakeOidc;
let bff: Bff;
let logLines: string[];

before(async () => {
  oidc = await startFakeOidc();
});

after(async () => {
  await oidc.close();
});

beforeEach(() => {
  oidc.reset();
  logLines = [];
  bff = testBff(oidc, { clock: new TestClock().now, write: (line: string) => logLines.push(line) });
});

/** A form post to the theme route; a header given as '' is left out. */
function themeRequest(body: BodyInit | null, headers: Record<string, string> = {}, jar = new CookieJar()): Request {
  const sent = { origin: DASHBOARD_ORIGIN, 'sec-fetch-site': 'same-origin', 'content-type': 'application/x-www-form-urlencoded', ...headers };
  return browserRequest('/account/theme', jar, {
    method: 'POST',
    headers: Object.fromEntries(Object.entries(sent).filter(([, value]) => value !== '')),
    body,
  });
}

// ==================== ALLOWLIST TESTS ====================

describe('theme allowlist', () => {
  for (const theme of THEMES) {
    test(`givenAllowlistedValue_${theme}_whenParsed_thenThatTheme`, () => {
      // When / Then
      assert.equal(parseTheme(theme), theme);
    });
  }

  const invalid: ReadonlyArray<readonly [string, unknown]> = [
    ['missing', undefined],
    ['null', null],
    ['empty', ''],
    ['upper case', 'DARK'],
    ['padded', ' light'],
    ['unknown name', 'auto'],
    ['a list', 'light,dark'],
    ['markup', '"><script>'],
    ['a number', 1],
  ];
  for (const [name, value] of invalid) {
    test(`givenInvalidValue_${name.replaceAll(' ', '_')}_whenParsed_thenDefaultDark`, () => {
      // When / Then
      assert.equal(parseTheme(value), 'dark');
    });
  }

  test('givenNoChoice_whenDefaultRead_thenDark', () => {
    // Then
    assert.equal(DEFAULT_THEME, 'dark');
    assert.deepEqual([...THEMES], ['dark', 'light', 'system']);
  });

  test('givenCookieHeaders_whenThemeRead_thenOnlyTheThemeCookieCountsAndInvalidIsDark', () => {
    // Given / When / Then
    assert.equal(themeOfCookieHeader(null), 'dark');
    assert.equal(themeOfCookieHeader('__Host-hr_session=abc'), 'dark');
    assert.equal(themeOfCookieHeader(`__Host-hr_session=abc; ${THEME_COOKIE}=light`), 'light');
    assert.equal(themeOfCookieHeader(`${THEME_COOKIE}=system`), 'system');
    assert.equal(themeOfCookieHeader(`${THEME_COOKIE}=sepia`), 'dark');
    assert.equal(themeOfCookieHeader('hr_theme=light'), 'dark');
  });
});

// ==================== THEME ROUTE TESTS ====================

describe('POST /account/theme', () => {
  for (const theme of THEMES) {
    test(`givenSameOriginFormWith_${theme}_whenPosted_then303ToAppearanceWithOnlyTheThemeCookie`, async () => {
      // Given: a signed-in browser (its session cookie is in the request)
      const jar = new CookieJar();
      await signIn(bff, oidc, jar);
      const session = jar.header();

      // When
      const response = await handleThemeChoice(themeRequest(`theme=${theme}`, {}, jar), bff);

      // Then: one Set-Cookie, the theme's, with every attribute; nothing else is cleared or set
      assert.equal(response.status, 303);
      assert.equal(response.headers.get('location'), `${DASHBOARD_ORIGIN}/account#appearance`);
      assert.equal(response.headers.get('cache-control'), 'no-store');
      const cookies = response.headers.getSetCookie();
      assert.equal(cookies.length, 1);
      assert.match(cookies[0] ?? '', COOKIE_LINE);
      assert.equal(COOKIE_LINE.exec(cookies[0] ?? '')?.[1], theme);
      jar.apply(response);
      assert.ok(jar.header().startsWith(session), 'the session cookie is unchanged');
      assert.match(logLines.at(-1) ?? '', /"route":"\/account\/theme".*"outcome":"theme_saved".*"status":303/);
    });
  }

  const foreign: ReadonlyArray<readonly [string, Record<string, string>]> = [
    ['no origin', { origin: '' }],
    ['origin null', { origin: 'null' }],
    ['a sibling host', { origin: 'https://evil.localhost' }],
    ['another port', { origin: 'http://localhost:3002' }],
    ['a cross-site fetch', { 'sec-fetch-site': 'cross-site' }],
    ['a same-site fetch', { 'sec-fetch-site': 'same-site' }],
  ];
  for (const [name, headers] of foreign) {
    test(`givenRequestFrom_${name.replaceAll(' ', '_')}_whenPosted_then403AndNoCookie`, async () => {
      // Given
      const request = themeRequest('theme=light', headers);

      // When
      const response = await handleThemeChoice(request, bff);

      // Then
      assert.equal(response.status, 403);
      assert.deepEqual(response.headers.getSetCookie(), []);
      assert.match(logLines.at(-1) ?? '', /"outcome":"origin_rejected"/);
    });
  }

  const malformed: ReadonlyArray<readonly [string, BodyInit | null, Record<string, string>]> = [
    ['an unknown theme', 'theme=sepia', {}],
    ['an upper-case theme', 'theme=Dark', {}],
    ['an empty theme', 'theme=', {}],
    ['no theme field', 'colour=dark', {}],
    ['two theme fields', 'theme=dark&theme=light', {}],
    ['no body', null, {}],
    ['a form body sent as JSON', 'theme=dark', { 'content-type': 'application/json' }],
    ['a JSON body', '{"theme":"dark"}', { 'content-type': 'application/json' }],
    ['a multipart content type', 'theme=dark', { 'content-type': 'multipart/form-data; boundary=x' }],
    ['a declared length above the bound', 'theme=dark', { 'content-length': String(THEME_MAX_BODY_BYTES + 1) }],
    ['a body above the bound', `theme=dark&pad=${'a'.repeat(THEME_MAX_BODY_BYTES)}`, {}],
  ];
  for (const [name, body, headers] of malformed) {
    test(`givenFormWith_${name.replaceAll(' ', '_')}_whenPosted_then400AndNoCookie`, async () => {
      // When
      const response = await handleThemeChoice(themeRequest(body, headers), bff);

      // Then
      assert.equal(response.status, 400);
      assert.deepEqual(response.headers.getSetCookie(), []);
      assert.match(logLines.at(-1) ?? '', /"outcome":"invalid_request"/);
    });
  }

  test('givenChunkedBodyAboveTheBound_whenPosted_then400WithoutReadingItAll', async () => {
    // Given: no Content-Length; the stream is counted while it is read
    let pulled = 0;
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulled += 1;
        controller.enqueue(new TextEncoder().encode(pulled === 1 ? 'theme=dark&pad=' : 'a'.repeat(200)));
        if (pulled > 50) {
          controller.close();
        }
      },
    });
    const request = new Request(new URL('/account/theme', DASHBOARD_ORIGIN), {
      method: 'POST',
      headers: { origin: DASHBOARD_ORIGIN, 'content-type': 'application/x-www-form-urlencoded' },
      body: stream,
      duplex: 'half',
    } as RequestInit & { duplex: 'half' });

    // When
    const response = await handleThemeChoice(request, bff);

    // Then
    assert.equal(response.status, 400);
    assert.ok(pulled < 10, `read ${pulled} chunks`);
  });
});

// ==================== RETURN AND FORM TESTS ====================

describe('GET /account/theme and the form', () => {
  test('givenSignInThatReturnsToTheThemeRoute_whenGetRequested_then303ToAppearanceWithoutACookie', () => {
    // Given: the proxy sent a signed-out post to sign-in with returnTo=/account/theme, so the browser
    // comes back with a GET

    // When
    const response = handleThemeReturn(new Request(new URL('/account/theme', DASHBOARD_ORIGIN)), bff);

    // Then: back to the form, nothing changed
    assert.equal(response.status, 303);
    assert.equal(response.headers.get('location'), `${DASHBOARD_ORIGIN}/account#appearance`);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.deepEqual(response.headers.getSetCookie(), []);
    assert.match(logLines.at(-1) ?? '', /"route":"\/account\/theme".*"method":"GET".*"outcome":"ok".*"status":303/);
  });

  test('givenThemeChoiceSource_whenRead_thenThePlainFormPostsToTheRouteWithoutRestoringUnsavedChoices', () => {
    // Given / When: a browser that restores form state on reload (Firefox) would show an unsaved choice
    const source = readFileSync(new URL('../src/components/ThemeChoice/ThemeChoice.tsx', import.meta.url), 'utf8');

    // Then
    assert.match(source, /<form method="post" action="\/account\/theme" autoComplete="off" /);
    assert.match(source, /<input type="radio" name="theme" value=\{option\.value\} defaultChecked=\{option\.value === current\}/);
  });
});
