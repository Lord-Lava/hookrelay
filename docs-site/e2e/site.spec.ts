// End-to-end checks of every built page (Section 8.2, docs-site-e2e; Sections 9 and 10).
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { gzipSync } from 'node:zlib';
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { brand } from '../src/brand.ts';
import { expectedPageHeaders, headerSetProblems } from '../scripts/lib/headers-policy.ts';
import { builtTag, loadPublicSources, pagesInRelease } from '../scripts/lib/sources.ts';

const sources = loadPublicSources();
// Every listed page of the build's release (their since and until, Section 8.3) and the generated
// routes, the error page (/404.html) included.
const ROUTES = [...pagesInRelease(sources, builtTag(fileURLToPath(new URL('../dist/', import.meta.url))))
  .map((page) => page.route), ...sources.generatedRoutes];
const reviewed = JSON.parse(readFileSync(new URL('../csp-inline.json', import.meta.url), 'utf8')) as {
  scripts: { hash: string }[];
  styleAttributes: { hash: string }[];
};
const SCRIPT_HASHES = reviewed.scripts.map((entry) => entry.hash);
const STYLE_HASHES = reviewed.styleAttributes.map((entry) => entry.hash);
// Only the latest release after the launch (DD.6) is indexed; every other build carries noindex.
const NOINDEX = !(JSON.parse(readFileSync(new URL('../dist/release.json', import.meta.url), 'utf8')) as { indexable: boolean }).indexable;
const AXE_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
// The performance budget of Section 10 (PROPOSED values), per page on first load.
const BUDGET = { totalCompressedBytes: 150 * 1024, javascriptCompressedBytes: 40 * 1024, imageBytes: 200 * 1024 };

interface Observed {
  foreign: string[];
  violations: string[];
  failed: string[];
  responses: { url: string; type: string; bytes: number }[];
}

/** Opens a page while recording CSP violations, requests to other origins and the bytes served. */
async function open(page: Page, route: string): Promise<Observed> {
  const observed: Observed = { foreign: [], violations: [], failed: [], responses: [] };
  const origin = new URL(test.info().project.use.baseURL ?? 'http://127.0.0.1:4321').origin;
  await page.addInitScript(() => {
    const store: string[] = [];
    (window as unknown as { __cspViolations: string[] }).__cspViolations = store;
    document.addEventListener('securitypolicyviolation', (event) => {
      store.push(`${event.violatedDirective} ${event.blockedURI} ${event.sourceFile}:${event.lineNumber}`);
    });
  });
  await page.route('**/*', async (route) => {
    const url = new URL(route.request().url());
    if (url.origin !== origin && url.protocol !== 'data:') {
      observed.foreign.push(url.href);
      await route.abort();
      return;
    }
    await route.continue();
  });
  page.on('requestfailed', (request) => {
    if (new URL(request.url()).origin === origin) observed.failed.push(request.url());
  });
  page.on('response', async (response) => {
    if (new URL(response.url()).origin !== origin) return;
    const body = await response.body().catch(() => Buffer.alloc(0));
    observed.responses.push({ url: response.url(), type: response.request().resourceType(), bytes: gzipSync(body).length });
  });
  const response = await page.goto(route);
  expect(response?.status(), `status of ${route}`).toBe(200);
  // Starlight's error page has no search index entry and no table of contents, but the same checks apply.
  await page.waitForLoadState('networkidle');
  observed.violations = await page.evaluate(() => (window as unknown as { __cspViolations: string[] }).__cspViolations);
  return observed;
}

async function expectAxeClean(page: Page, label: string): Promise<void> {
  const results = await new AxeBuilder({ page }).withTags(AXE_TAGS).analyze();
  const summary = results.violations.map((violation) => `${violation.id} (${violation.impact}): ${violation.nodes.length}`);
  expect(summary, `axe violations on ${label}`).toEqual([]);
}

for (const route of ROUTES) {
  test.describe(`page ${route}`, () => {
    test(`givenBuiltPage_whenLoaded_thenNoForeignRequestNoCspViolationAndHeadersApplied ${route}`, async ({ page }) => {
      // When
      const observed = await open(page, route);
      const served = await page.request.get(route);
      const headers = new Map(Object.entries(served.headers()));

      // Then
      expect(observed.foreign, 'requests to other origins').toEqual([]);
      expect(observed.violations, 'CSP violations').toEqual([]);
      expect(observed.failed, 'failed same-origin requests').toEqual([]);
      // The served headers equal the Section 9 policy exactly (scripts/lib/headers-policy.ts).
      expect(headerSetProblems(headers, expectedPageHeaders(SCRIPT_HASHES, STYLE_HASHES, NOINDEX), SCRIPT_HASHES,
        STYLE_HASHES, route, false)).toEqual([]);
      await expect(page).toHaveTitle(new RegExp(`${brand.siteTitle}$`));
    });

    test(`givenBuiltPage_whenScannedInLightAndDarkTheme_thenAxeClean ${route}`, async ({ page }) => {
      for (const theme of ['light', 'dark']) {
        // Given: Starlight reads the theme from localStorage before the first paint
        await page.addInitScript((value) => window.localStorage.setItem('starlight-theme', value), theme);

        // When
        await open(page, route);

        // Then
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await expectAxeClean(page, `${route} (${theme})`);
      }
    });

    test(`givenNarrowViewportAndReducedMotion_whenLoaded_thenNoHorizontalScroll ${route}`, async ({ page }) => {
      // Given: 320 CSS pixels wide, the width of WCAG's reflow criterion (1.4.10)
      await page.setViewportSize({ width: 320, height: 640 });
      await page.emulateMedia({ reducedMotion: 'reduce' });

      // When
      await open(page, route);

      // Then
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
      expect(overflow, 'horizontal overflow in CSS pixels').toBeLessThanOrEqual(0);
    });

    test(`givenFirstLoad_whenMeasured_thenWithinPerformanceBudget ${route}`, async ({ page }) => {
      // When
      const observed = await open(page, route);

      // Then: the search index is fetched on demand and is not part of the first load
      const firstLoad = observed.responses.filter((response) => !/\/pagefind\//.test(response.url));
      const total = firstLoad.reduce((sum, response) => sum + response.bytes, 0);
      const javascript = firstLoad.filter((response) => response.type === 'script').reduce((sum, response) => sum + response.bytes, 0);
      expect(total, 'compressed bytes on first load').toBeLessThanOrEqual(BUDGET.totalCompressedBytes);
      expect(javascript, 'compressed JavaScript bytes on first load').toBeLessThanOrEqual(BUDGET.javascriptCompressedBytes);
      expect(firstLoad.filter((response) => response.type === 'font'), 'web fonts').toEqual([]);
      for (const image of firstLoad.filter((response) => response.type === 'image')) {
        expect(image.bytes, image.url).toBeLessThanOrEqual(BUDGET.imageBytes);
      }
    });
  });
}

test('givenHomePage_whenTabPressed_thenSkipLinkFocusedAndMovesToContent', async ({ page }) => {
  // Given
  await open(page, '/');

  // When
  await page.keyboard.press('Tab');

  // Then
  const skip = page.getByRole('link', { name: 'Skip to content' });
  await expect(skip).toBeFocused();
  await expect(skip).toBeVisible();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/#_top$/);
});

test('givenAnyPage_whenSearchOpenedWithTheKeyboard_thenResultsComeFromTheLocalIndex', async ({ page }) => {
  // Given
  const observed = await open(page, '/');

  // When: Starlight opens its search dialog with Ctrl+K or Cmd+K
  await page.keyboard.press(process.platform === 'darwin' ? 'Meta+k' : 'Control+k');
  const dialog = page.getByRole('dialog');
  await expect(dialog).toBeVisible();
  await page.keyboard.type('signature');

  // Then
  await expect(dialog.getByRole('link').first()).toBeVisible();
  await expectAxeClean(page, 'search dialog');
  observed.violations = await page.evaluate(() => (window as unknown as { __cspViolations: string[] }).__cspViolations);
  expect(observed.violations, 'CSP violations while searching').toEqual([]);
  expect(observed.foreign, 'requests to other origins while searching').toEqual([]);
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
});

test('givenVerificationGuide_whenLanguageTabsUsedWithArrowKeys_thenNextSampleShown', async ({ page }) => {
  // Given
  await open(page, '/guides/verify-signatures/');
  const tabs = page.getByRole('tablist').first();
  await tabs.getByRole('tab', { name: 'Node.js' }).focus();

  // When
  await page.keyboard.press('ArrowRight');

  // Then
  await expect(tabs.getByRole('tab', { name: 'Python' })).toBeFocused();
  await expect(tabs.getByRole('tab', { name: 'Python' })).toHaveAttribute('aria-selected', 'true');
});

test('givenCodeSample_whenCopyButtonFocused_thenItIsReachableAndLabelled', async ({ page }) => {
  // Given
  await open(page, '/guides/verify-signatures/');

  // When
  const copy = page.getByRole('button', { name: /copy/i }).first();
  await copy.focus();

  // Then
  await expect(copy).toBeFocused();
});
