import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

import { expect, test } from '@playwright/test';

import { API_HOST, DASHBOARD, PROTECTED_HEADING, PROTECTED_PAGE, recordCspViolations, signIn, userFor } from './support.ts';
import { brand } from '../src/lib/brand.ts';

/**
 * The response headers of the dashboard and the CSP's enforcement in the browser (FRONTEND_PLAN
 * F.3, H.3 and J): the proxy's nonce policy and Caddy's dashboard site together, and the API host's
 * refusal of the console API.
 */

const INJECTED_MARKER = '__hookrelayInjected';

// ==================== CONTENT SECURITY POLICY ====================

test('givenInjectedInlineScript_whenPageLoaded_thenBlockedByCspAndViolationObserved', async ({ page }, testInfo) => {
  // Given: a real response of the protected page, served again with an inline script without the
  // nonce added to its HTML (the shape of a stored script injection) and every header of the
  // response kept, its nonce Content-Security-Policy included
  await signIn(page, userFor(testInfo));
  const original = await page.goto(PROTECTED_PAGE);
  expect(original?.status()).toBe(200);
  const headers = Object.fromEntries(
    Object.entries((await original?.allHeaders()) ?? {}).filter(
      ([name]) => !['content-encoding', 'content-length', 'transfer-encoding'].includes(name),
    ),
  );
  expect(headers['content-security-policy']).toContain("'nonce-");
  const html = ((await original?.text()) ?? '').replace('</body>', `<script>window.${INJECTED_MARKER} = true;</script></body>`);
  // Only the next navigation is served again: the idle warning's Server Actions (F.9) POST to the
  // page's own URL and go to the server.
  let served = false;
  await page.route(`${DASHBOARD}${PROTECTED_PAGE}`, async (route) => {
    if (served || route.request().method() !== 'GET') {
      await route.fallback();
      return;
    }
    served = true;
    await route.fulfill({ status: 200, headers, body: html });
  });
  const violations = await recordCspViolations(page);

  // When
  await page.goto(PROTECTED_PAGE);
  await expect(page.getByRole('heading', { name: PROTECTED_HEADING })).toBeVisible();

  // Then: exactly one violation (the injected script), its side effect absent, the nonced scripts ran
  await expect.poll(() => violations.length).toBe(1);
  expect(violations[0]).toMatch(/script-src/);
  expect(await page.evaluate((marker) => (window as unknown as Record<string, unknown>)[marker], INJECTED_MARKER)).toBeUndefined();
  expect(await page.evaluate(() => Array.isArray((self as unknown as Record<string, unknown>)['__next_f']))).toBe(true);
});

test('givenProtectedDashboardPage_whenHeadersInspected_thenCspNonceFrameAncestorsNoneNoStoreAndReferrerPolicySameOrigin', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo));

  // When
  const response = await page.goto(PROTECTED_PAGE);
  expect(response).not.toBeNull();
  const headers = (await response?.headersArray()) ?? [];
  const values = (name: string): string[] =>
    headers.filter((header) => header.name.toLowerCase() === name).map((header) => header.value);
  const scriptNonces = await page.evaluate(() => Array.from(document.scripts, (script) => script.nonce));

  // Then
  expect(response?.status()).toBe(200);
  const [csp] = values('content-security-policy');
  expect(values('content-security-policy')).toHaveLength(1);
  const nonce = /'nonce-([A-Za-z0-9+/=]+)'/.exec(csp ?? '')?.[1];
  expect(nonce).toBeDefined();
  expect(csp).toContain(`script-src 'self' 'nonce-${nonce}' 'strict-dynamic'`);
  expect(csp).toContain("frame-ancestors 'none'");
  expect(csp).not.toContain('unsafe-inline');
  expect(csp).not.toContain('unsafe-eval');
  expect(scriptNonces.length).toBeGreaterThan(0);
  expect(scriptNonces.every((value) => value === nonce)).toBe(true);
  expect(values('cache-control')).toEqual(['no-store']);
  expect(values('referrer-policy')).toEqual(['same-origin']);
  expect(values('x-content-type-options')).toEqual(['nosniff']);
  expect(values('strict-transport-security')).toEqual(['max-age=31536000; includeSubDomains']);
  expect(values('server')).toEqual([]);
  expect(values('via')).toEqual([]);
});

// ==================== API HOST ====================

test('givenApiHost_whenConsolePathRequested_then404', async ({ page }) => {
  // When: the console API through the public API host, which serves it only to the BFF internally.
  // Firefox ends a navigation whose error response has no body with NS_ERROR_NET_ERROR_RESPONSE, so
  // the status is read from the response event rather than from the navigation.
  const status = async (url: string): Promise<number> => {
    const response = page.waitForResponse((candidate) => candidate.url() === url);
    await page.goto(url).catch(() => null);
    return (await response).status();
  };

  // Then: the edge answers 404 for the console path, while the machine API behind it answers 401
  expect(await status(`${API_HOST}/v1/console/me`)).toBe(404);
  expect(await status(`${API_HOST}/v1/endpoints`)).toBe(401);
});

// ==================== LICENCE NOTICES ====================

test('givenSignedOutPage_whenThirdPartyNoticesFollowed_thenEveryRuntimePackageAndBothTypefacesListed', async ({ page }) => {
  // Given: the public signed-out page with its footer link, and the runtime entries of the lock file
  const lock = JSON.parse(readFileSync(fileURLToPath(new URL('../package-lock.json', import.meta.url)), 'utf8')) as {
    packages: Record<string, { name?: string; version?: string; dev?: boolean; devOptional?: boolean }>;
  };
  const runtime = Object.entries(lock.packages)
    .filter(([path, entry]) => path !== '' && entry.dev !== true && entry.devOptional !== true)
    .map(([path, entry]) => `${entry.name ?? path.slice(path.lastIndexOf('node_modules/') + 'node_modules/'.length)} ${entry.version ?? ''}`);
  await page.goto('/signed-out');

  // When
  const [response] = await Promise.all([
    page.waitForResponse(`${DASHBOARD}/third-party-notices`),
    page.getByRole('link', { name: 'Third-party notices' }).click(),
  ]);

  // Then: plain text from the image's notices file, with each runtime package of the lock file (its
  // licence text, or why the image does not contain it), lucide-react's Feather licence and both typefaces' OFL
  expect(response.status()).toBe(200);
  expect(response.headers()['content-type']).toBe('text/plain; charset=utf-8');
  const notices = await response.text();
  expect(notices.startsWith(`${brand.productName} dashboard: third-party notices\n`)).toBe(true);
  expect(runtime.filter((entry) => !notices.includes(`\n${entry}`))).toEqual([]);
  expect(notices).toContain('\nlucide-react 1.89.0\nLicense: ISC\n');
  expect(notices).toContain('The following Lucide icons are derived from the Feather project:');
  expect(notices).toContain('Copyright (c) 2013-present Cole Bemis');
  expect(notices).toContain('\nAtkinson Hyperlegible Next 2.001 (font, atkinson-hyperlegible-next-latin-wght.woff2)\nLicense: OFL-1.1\n');
  expect(notices).toContain('\nJetBrains Mono 2.304 (font, jetbrains-mono-latin-wght.woff2)\nLicense: OFL-1.1\n');
  expect(notices).toContain('SIL OPEN FONT LICENSE Version 1.1');
});

// ==================== TYPEFACES ====================

test('givenSignedOutPage_whenFontsLoaded_thenBothRegistryTypefacesServedFromTheDashboardWithoutCspViolation', async ({ page }) => {
  // Given: the brand registry's faces (src/styles/fonts.css), every font response and the CSP's reports
  const violations = await recordCspViolations(page);
  const fonts: string[] = [];
  page.on('response', (response) => {
    if (response.request().resourceType() === 'font') {
      fonts.push(`${response.status()} ${new URL(response.url()).pathname}`);
    }
  });
  await page.goto('/signed-out');

  // When: the sans draws the page's text; the mono is loaded as a page that shows an ID loads it
  const faces = await page.evaluate(async () => {
    await document.fonts.ready;
    const mono = await document.fonts.load('16px "JetBrains Mono"');
    return {
      body: getComputedStyle(document.body).fontFamily,
      mono: mono.length,
      loaded: [...document.fonts].filter((face) => face.status === 'loaded').map((face) => face.family.replaceAll('"', '')),
    };
  });

  // Then: the bundled files from the dashboard's own origin, accepted by the browser's font sanitiser
  // (Chromium serialises the family names quoted; whether another browser does is left open)
  expect(faces.body).toMatch(/^"?Atkinson Hyperlegible Next"?, "?Atkinson Fallback"?,/);
  expect(faces.loaded).toEqual(expect.arrayContaining(['Atkinson Hyperlegible Next', 'JetBrains Mono']));
  expect(faces.mono).toBeGreaterThan(0);
  expect(fonts.sort()).toEqual([
    expect.stringMatching(/^200 \/_next\/static\/media\/atkinson-hyperlegible-next-latin-wght\.[^/]+\.woff2$/),
    expect.stringMatching(/^200 \/_next\/static\/media\/jetbrains-mono-latin-wght\.[^/]+\.woff2$/),
  ]);
  expect(violations).toEqual([]);
});
