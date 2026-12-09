import { expect, test } from '@playwright/test';

import { API_HOST, DASHBOARD, PROTECTED_HEADING, PROTECTED_PAGE, recordCspViolations, signIn, userFor } from './support.ts';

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
  await page.route(`${DASHBOARD}${PROTECTED_PAGE}`, (route) => route.fulfill({ status: 200, headers, body: html }), {
    times: 1,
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
