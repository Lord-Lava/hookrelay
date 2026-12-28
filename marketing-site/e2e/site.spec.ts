// End-to-end gates of the built site (plan section 14: SEC-1 to SEC-3, A11Y-1 to A11Y-3, PERF-3 to
// PERF-5). Decision 131's conditions: first paint, unavailable storage, the static bootstrap and the
// cache headers. Decision 132's: no-JS menu, Escape and focus return, Tab into the open menu,
// widening, scrolling with the menu open, a menu taller than the viewport and zoom. Results:
// build/e2e/.
import { mkdirSync, writeFileSync } from 'node:fs';
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { external } from '../src/config/site.ts';
import { securityPage } from '../src/content/pages.ts';

const PAGES = ['/', '/how-it-works/', '/playground/', '/security/', '/early-access/', '/design-partners/', '/faq/', '/privacy/', '/terms/', '/404.html',
  '/waitlist/check-email/', '/confirm/', '/manage/'];
const WIDTHS = [320, 375, 390, 640, 768, 1024, 1280, 1440];
const THEMES = ['dark', 'light'] as const;
const AXE_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

/** Byte budgets of plan 12.3 for MW.2 (compressed bytes as served). */
const JS_BUDGET: Record<string, number> = { '/': 25_000, '/how-it-works/': 30_000, '/playground/': 30_000 };
const DEFAULT_JS_BUDGET = 9_000;
const TOTAL_BUDGET = 150_000;
const FONT_BUDGET = 100_000;
const FONT_FILES = 2;

interface Watch {
  violations: string[];
  foreign: string[];
  errors: string[];
}

async function watch(page: Page): Promise<Watch> {
  const watched: Watch = { violations: [], foreign: [], errors: [] };
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      console.error(`CSP violation: ${event.violatedDirective} ${event.blockedURI}`);
    });
  });
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    (message.text().startsWith('CSP violation') ? watched.violations : watched.errors).push(message.text());
  });
  page.on('pageerror', (error) => watched.errors.push(error.message));
  page.on('request', (request) => {
    if (!request.url().startsWith('http://127.0.0.1:4323/')) watched.foreign.push(request.url());
  });
  return watched;
}

/**
 * What a reader would lose or have to scroll sideways for, at the current layout:
 * - page overflow: the document scrolls sideways (accidental page-level overflow);
 * - clipping: an element hides overflowing content on either axis (overflow hidden or clip with
 *   larger content), so the text in it is lost rather than scrolled;
 * - unlabelled scrolling: an element scrolls its own overflowing content but is not a named,
 *   keyboard-reachable region (a tabindex="0" element with aria-label or aria-labelledby), so a
 *   keyboard or screen-reader user may not find or reach the hidden part.
 * Intentional contained scrolling, such as code listings and Figure 4's table, is allowed because
 * it is named and focusable. An aria-labelledby name counts only if it points at elements with
 * text. SVG internals and visually hidden text are excluded.
 * Not detected: content that spills out of a box with overflow visible, clip-path
 * clipping and overflow towards the start side, which scrolling cannot reach. The renders at
 * 200 % text are for reviewing those.
 */
async function layoutProblems(page: Page): Promise<string[]> {
  return page.evaluate(() => {
    const problems: string[] = [];
    const root = document.documentElement;
    const overflow = root.scrollWidth - root.clientWidth;
    if (overflow > 0) problems.push(`page overflow ${overflow}px`);
    const name = (element: Element) => `${element.tagName.toLowerCase()}.${String(element.className).trim().split(/\s+/)[0] ?? ''}`;
    for (const element of document.querySelectorAll('body *')) {
      if (element.closest('svg, .visually-hidden')) continue;
      const style = getComputedStyle(element);
      const wider = element.scrollWidth > element.clientWidth + 1;
      const taller = element.scrollHeight > element.clientHeight + 1;
      const clips = (value: string) => value === 'hidden' || value === 'clip';
      const scrolls = (value: string) => value === 'auto' || value === 'scroll';
      if ((clips(style.overflowX) && wider) || (clips(style.overflowY) && taller)) {
        problems.push(`clipped ${name(element)} (${wider ? 'inline' : 'block'} axis)`);
      }
      if ((scrolls(style.overflowX) && wider) || (scrolls(style.overflowY) && taller)) {
        const named = (element.getAttribute('aria-labelledby') ?? '').split(/\s+/).filter(Boolean)
          .some((id) => Boolean(document.getElementById(id)?.textContent?.trim()));
        const labelled = Boolean(element.getAttribute('aria-label')?.trim()) || named;
        if (!labelled || element.getAttribute('tabindex') !== '0') problems.push(`unlabelled scrolling ${name(element)}`);
      }
    }
    return problems;
  });
}

async function setTheme(page: Page, theme: string): Promise<void> {
  await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
}

const axeResults: Record<string, unknown> = {};

test.describe('layout detector', () => {
  // The detector behind the reflow and enlarged-text tests must report each kind of loss and allow
  // named, focusable contained scrolling; otherwise a passing layout test would prove nothing.
  test('givenSyntheticLayouts_whenChecked_thenEachProblemIsReportedAndLabelledScrollingIsAllowed', async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 600 });
    const cases: [string, string, string[]][] = [
      ['inline clipping', '<div class="a" style="width:100px;overflow:hidden"><span style="display:inline-block;width:200px">x</span></div>', ['clipped div.a (inline axis)']],
      ['block clipping', '<div class="b" style="height:20px;overflow:hidden"><p style="height:80px">x</p></div>', ['clipped div.b (block axis)']],
      ['unlabelled scrolling', '<div class="c" style="width:100px;overflow-x:auto"><span style="display:inline-block;width:200px">x</span></div>', ['unlabelled scrolling div.c']],
      ['unfocusable named scrolling', '<div class="d" aria-label="Table" style="width:100px;overflow-x:auto"><span style="display:inline-block;width:200px">x</span></div>', ['unlabelled scrolling div.d']],
      ['page overflow', '<div class="e" style="width:400px">x</div>', ['page overflow 80px']],
      ['labelled contained scrolling', '<div class="f" role="region" tabindex="0" aria-label="Table" style="width:100px;overflow-x:auto"><span style="display:inline-block;width:200px">x</span></div>', []],
      ['scrolling named by a missing element', '<div class="h" role="region" tabindex="0" aria-labelledby="nowhere" style="width:100px;overflow-x:auto"><span style="display:inline-block;width:200px">x</span></div>', ['unlabelled scrolling div.h']],
      ['scrolling named by an element with text', '<p id="t">Table</p><div class="i" role="region" tabindex="0" aria-labelledby="t" style="width:100px;overflow-x:auto"><span style="display:inline-block;width:200px">x</span></div>', []],
      ['content that fits', '<div class="g" style="width:100px;overflow:hidden"><span>x</span></div>', []],
    ];
    for (const [kind, html, expected] of cases) {
      await page.setContent(`<!doctype html><html><body style="margin:0">${html}</body></html>`);
      expect(await layoutProblems(page), kind).toEqual(expected);
    }
  });
});

test.describe('every page', () => {
  for (const path of PAGES) {
    test(`givenPage_${path}_whenLoaded_thenNoCspViolationForeignRequestOrError`, async ({ page, browserName }) => {
      const watched = await watch(page);
      const response = await page.goto(path, { waitUntil: 'networkidle' });
      // Only the waitlist form's page may load the challenge script (plan 11.5; ADR-042 exception A).
      const scripts = path === '/early-access/' ? "script-src 'self' https://challenges.cloudflare.com;" : "script-src 'self';";
      expect(response?.headers()['content-security-policy']).toContain(scripts);
      expect(response?.headers()['x-robots-tag']).toBe('noindex, nofollow');
      // The test server leaves this header out for WebKit only (scripts/serve.ts, OPENER_POLICY).
      expect(response?.headers()['cross-origin-opener-policy']).toBe(browserName === 'webkit' ? undefined : 'same-origin');
      expect(response?.headers()['set-cookie']).toBeUndefined();
      expect(response?.headers()['cache-control']).toBe('no-cache');
      await expect(page.locator('meta[name="robots"]')).toHaveAttribute('content', 'noindex, nofollow');
      expect(watched.violations).toEqual([]);
      expect(watched.foreign).toEqual([]);
      expect(watched.errors).toEqual([]);
    });

    for (const theme of THEMES) {
      test(`givenPage_${path}_inTheme_${theme}_whenScannedWithAxe_thenNoSeriousOrCriticalViolation`, async ({ page }, info) => {
        await setTheme(page, theme);
        await page.goto(path, { waitUntil: 'networkidle' });
        // Open every disclosure, so their content is scanned too.
        await page.evaluate(() => document.querySelectorAll('details').forEach((element) => { element.open = true; }));
        const results = await new AxeBuilder({ page }).withTags(AXE_TAGS).analyze();
        const serious = results.violations.filter((violation) => violation.impact === 'serious' || violation.impact === 'critical');
        axeResults[`${info.project.name} ${theme} ${path}`] = { violations: results.violations.map((v) => ({ id: v.id, impact: v.impact, nodes: v.nodes.length })), passes: results.passes.length };
        expect(serious.map((violation) => `${violation.id}: ${violation.nodes.map((node) => node.target.join(' ')).join(', ')}`)).toEqual([]);
      });
    }

    test(`givenPage_${path}_atEightWidths_whenLaidOut_thenNoPageOverflowClippingOrUnlabelledScrolling`, async ({ page }) => {
      for (const width of WIDTHS) {
        await page.setViewportSize({ width, height: 900 });
        await page.goto(path);
        expect(await layoutProblems(page), `layout at ${width}px`).toEqual([]);
      }
    });

    test(`givenPage_${path}_whenLoaded_thenWithinTheByteBudgets`, async ({ page }, info) => {
      test.skip(info.project.name !== 'chromium', 'transfer sizes are measured in Chromium');
      // Every request's sizes are awaited before summing, so a late one cannot be left out.
      const pending: Promise<{ url: string; type: string; bytes: number }>[] = [];
      page.on('requestfinished', (request) => {
        pending.push(request.sizes().then((sizesOf) => ({ url: request.url(), type: request.resourceType(), bytes: sizesOf.responseBodySize })));
      });
      await page.goto(path, { waitUntil: 'networkidle' });
      await page.evaluate(() => document.fonts.ready.then(() => undefined));
      const sizes = await Promise.all(pending);
      const total = sizes.reduce((sum, entry) => sum + entry.bytes, 0);
      const js = sizes.filter((entry) => entry.type === 'script').reduce((sum, entry) => sum + entry.bytes, 0);
      const fonts = sizes.filter((entry) => entry.type === 'font').reduce((sum, entry) => sum + entry.bytes, 0);
      expect(total, 'total transfer').toBeLessThanOrEqual(TOTAL_BUDGET);
      expect(js, 'compressed JavaScript').toBeLessThanOrEqual(JS_BUDGET[path] ?? DEFAULT_JS_BUDGET);
      expect(fonts, 'fonts').toBeLessThanOrEqual(FONT_BUDGET);
      expect(sizes.filter((entry) => entry.type === 'font').length, 'font files').toBeLessThanOrEqual(FONT_FILES);
    });

    test(`givenPage_${path}_withTheReaderTextSizeDoubled_whenLaidOut_thenNoPageOverflowClippingOrUnlabelledScrolling`, async ({ page }) => {
      // Runs in the firefox-large-text project only (default font size 32 px; playwright.config.ts).
      for (const width of WIDTHS) {
        await page.setViewportSize({ width, height: 800 });
        await page.goto(path);
        expect(await page.evaluate(() => getComputedStyle(document.documentElement).fontSize)).toBe('32px');
        expect(await layoutProblems(page), `layout at ${width}px with the reader's text size doubled`).toEqual([]);
      }
    });

    test(`givenPage_${path}_withTextEnlargedTo200Percent_whenLaidOut_thenNoPageOverflowClippingOrUnlabelledScrolling`, async ({ page }) => {
      // Text-only enlargement (maintainer review F02): the root font size doubles at full width, as
      // a reader's text-size setting or text-only zoom does, so every breakpoint must follow the text.
      // At 320 px this is a 10rem layout, half the WCAG 1.4.10 reflow width, as a small phone with
      // its text size raised gives. Nothing may clip there either (maintainer decision 174). 305 px is
      // a 320 px window less a classic 15 px scrollbar, as on Windows, which the narrowest tier's
      // tighter panels leave room for.
      for (const width of [305, ...WIDTHS]) {
        await page.setViewportSize({ width, height: 800 });
        await page.goto(path);
        await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
        expect(await layoutProblems(page), `layout at ${width}px with 200 % text`).toEqual([]);
      }
    });

    test(`givenPage_${path}_withTextEnlargedOnTheNarrowestPages_whenLaidOut_thenFigureOnesTagSitsBelowItsFullWidthLabel`, async ({ page }) => {
      // The narrowest tier moves Figure 1's tag onto its own row (LifecycleFigure.astro). Without it
      // the tag squeezes the label to a word per line and, in Firefox, the bar's content runs past
      // the bar, which the layout detector does not see (overflow visible).
      for (const width of [305, 320, 375]) {
        await page.setViewportSize({ width, height: 800 });
        await page.goto(path);
        await page.evaluate(() => { document.documentElement.style.fontSize = '200%'; });
        const bars = await page.evaluate(() => [...document.querySelectorAll('.instrument__bar')].map((bar) => {
          const label = bar.querySelector('.instrument__label')!.getBoundingClientRect();
          const tag = bar.querySelector('.instrument__tag')!.getBoundingClientRect();
          return { tagBelowLabel: tag.top >= label.bottom - 1, spill: bar.scrollWidth - bar.clientWidth };
        }));
        for (const bar of bars) {
          expect(bar.tagBelowLabel, `Figure 1's tag beside its label at ${width}px with 200 % text`).toBe(true);
          expect(bar.spill, `Figure 1's bar content past the bar at ${width}px with 200 % text`).toBeLessThanOrEqual(1);
        }
      }
    });

    test(`givenPage_${path}_atBrowserZoom200And400_whenLaidOut_thenContentReflowsWithoutOverflowOrClipping`, async ({ page }) => {
      // Browser zoom on a 1280 x 800 window gives a 640 x 400 (200 %) and a 320 x 200 (400 %) CSS
      // viewport. Text-only enlargement is tested above.
      for (const viewport of [{ width: 640, height: 400 }, { width: 320, height: 200 }]) {
        await page.setViewportSize(viewport);
        await page.goto(path);
        expect(await layoutProblems(page), `layout at ${viewport.width} x ${viewport.height}`).toEqual([]);
      }
    });
  }
});

// Playwright requires the fixtures argument to be an object pattern, even when no fixture is used.
// eslint-disable-next-line no-empty-pattern
test.afterAll(async ({}, info) => {
  mkdirSync('build/e2e', { recursive: true });
  writeFileSync(`build/e2e/axe-${info.project.name}.json`, `${JSON.stringify(axeResults, null, 2)}\n`);
});

test.describe('fonts and theme', () => {
  test('givenHomePage_whenLoaded_thenBothSelfHostedFacesLoad', async ({ page }) => {
    await page.goto('/', { waitUntil: 'networkidle' });
    const loaded = await page.evaluate(async () => {
      await document.fonts.ready;
      return [...document.fonts].filter((face) => face.status === 'loaded').map((face) => face.family.replace(/"/g, ''));
    });
    expect(loaded).toContain('Atkinson Hyperlegible Next');
    expect(loaded).toContain('JetBrains Mono');
  });

  test('givenNoStoredChoice_whenLoaded_thenDarkDefaultWithoutDataTheme', async ({ page }) => {
    await page.goto('/');
    expect(await page.evaluate(() => document.documentElement.getAttribute('data-theme'))).toBeNull();
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(21, 20, 18)');
  });

  test('givenStoredLight_whenBodyIsFirstParsed_thenThemeAlreadyApplied', async ({ page }) => {
    await setTheme(page, 'light');
    await page.addInitScript(() => {
      new MutationObserver((_records, observer) => {
        if (document.body) {
          (window as unknown as { themeAtBody: string | null }).themeAtBody = document.documentElement.getAttribute('data-theme');
          observer.disconnect();
        }
      }).observe(document, { childList: true, subtree: true });
    });
    await page.goto('/');
    expect(await page.evaluate(() => (window as unknown as { themeAtBody: string | null }).themeAtBody)).toBe('light');
  });

  test('givenLightTheme_whenSelected_thenNoTransitionAndChoicePersists', async ({ page }) => {
    await page.goto('/');
    await page.getByRole('button', { name: 'Light' }).first().click();
    expect(await page.evaluate(() => getComputedStyle(document.body).transitionDuration)).toBe('0s');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(251, 250, 246)');
    await expect(page.getByRole('button', { name: 'Light' }).first()).toHaveAttribute('aria-pressed', 'true');
    await page.reload();
    expect(await page.evaluate(() => document.documentElement.getAttribute('data-theme'))).toBe('light');
  });

  test('givenSystemTheme_whenDevicePrefersLight_thenLightValuesApply', async ({ page }) => {
    await page.emulateMedia({ colorScheme: 'light' });
    await setTheme(page, 'system');
    await page.goto('/');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(251, 250, 246)');
  });

  test('givenStorageUnavailable_whenLoaded_thenDarkDefaultAndNoError', async ({ page }) => {
    const watched = await watch(page);
    await page.addInitScript(() => {
      Object.defineProperty(window, 'localStorage', { get() { throw new Error('storage blocked'); } });
    });
    await page.goto('/');
    expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgb(21, 20, 18)');
    expect(watched.errors).toEqual([]);
  });

  test('givenServedAssets_whenRequested_thenHashedAssetsAreImmutableAndTheBootstrapRevalidates', async ({ page, request }) => {
    await page.goto('/');
    const stylesheet = await page.locator('link[rel="stylesheet"]').first().getAttribute('href');
    expect(stylesheet).toMatch(/^\/_astro\//);
    expect((await request.get(stylesheet!)).headers()['cache-control']).toBe('public, max-age=31536000, immutable');
    expect((await request.get('/theme-init.js')).headers()['cache-control']).toBe('no-cache');
  });

  test('givenStaticAssets_whenBuilt_thenThemeBootstrapIsSynchronousAndFirstInHead', async ({ page }) => {
    await page.goto('/');
    const script = await page.evaluate(() => {
      const element = document.querySelector('head script[src="/theme-init.js"]') as HTMLScriptElement | null;
      return element ? { async: element.async, defer: element.defer, module: element.type === 'module', beforeCss: element.compareDocumentPosition(document.querySelector('link[rel="stylesheet"]')!) === Node.DOCUMENT_POSITION_FOLLOWING } : null;
    });
    expect(script).toEqual({ async: false, defer: false, module: false, beforeCss: true });
  });
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false });

  test('givenNoJavaScript_whenLoaded_thenNoDeadControlsAndContentComplete', async ({ page }) => {
    await page.goto('/');
    await expect(page.locator('theme-control')).toHaveCount(2);
    await expect(page.locator('theme-control').first()).toBeHidden();
    await expect(page.locator('copy-button').first()).toBeHidden();
    // Every verification sample is visible, with its heading, when tabs cannot be built.
    await expect(page.locator('[data-tab-panel]')).toHaveCount(4);
    for (const panel of await page.locator('[data-tab-panel]').all()) await expect(panel).toBeVisible();
    await page.locator('.transcript summary').click();
    await expect(page.locator('.transcript li')).toHaveCount(6);
  });

  test('givenNoJavaScript_whenMenuOpened_thenNoThemeLabelWithoutItsControl', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    await expect(page.locator('#site-menu .menu__theme')).toBeHidden();
  });

  test('givenNoJavaScript_whenMenuOpenedOnPhone_thenNavigationWorksAndEscapeCloses', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    await expect(page.locator('#site-menu')).toBeVisible();
    await expect(page.locator('#site-menu').getByRole('link', { name: 'Security' })).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.locator('#site-menu')).toBeHidden();
  });

  test('givenNoJavaScript_whenDetailsSwitchToggled_thenDetailLayerShows', async ({ page }) => {
    await page.goto('/');
    const detail = page.locator('.fig--wide .detail').first();
    await expect(detail).toBeHidden();
    await page.getByText('Show technical details').click();
    await expect(detail).toBeVisible();
  });
});

test.describe('keyboard', () => {
  test('givenHomePage_whenTabPressed_thenSkipLinkIsFirstAndMovesFocusToMain', async ({ page, browserName }) => {
    test.skip(browserName === 'webkit', 'WebKit does not move focus to links with Tab by default');
    await page.goto('/');
    await page.keyboard.press('Tab');
    await expect(page.locator('.skip-link')).toBeFocused();
    await page.keyboard.press('Enter');
    await expect(page.locator('#main')).toBeFocused();
  });

  test('givenPhoneMenu_whenOpenedWithKeyboard_thenEscapeClosesAndFocusReturns', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    const button = page.getByRole('button', { name: 'Menu' });
    await button.focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('#site-menu')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.locator('#site-menu')).toBeHidden();
    await expect(button).toBeFocused();
  });

  test('givenOpenMenu_whenTabPressed_thenFocusMovesThroughTheMenuInOrder', async ({ page, browserName }) => {
    test.skip(browserName === 'webkit', 'WebKit does not move focus to links with Tab by default');
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).focus();
    await page.keyboard.press('Enter');
    const menu = page.locator('#site-menu');
    await expect(menu).toBeVisible();
    // Every visible control of the menu, in document order, is a Tab stop (re-review N10).
    const order = menu.locator('a, button, input, [tabindex]:not([tabindex="-1"])');
    const expected = await order.evaluateAll((elements) => elements.filter((element) => (element as HTMLElement).offsetParent !== null && (element as HTMLElement).tabIndex >= 0).map((element) => element.textContent?.trim()));
    const reached: (string | undefined)[] = [];
    for (let step = 0; step < expected.length; step += 1) {
      await page.keyboard.press('Tab');
      reached.push(await page.evaluate(() => document.activeElement?.textContent?.trim()));
    }
    expect(reached).toEqual(expected);
    expect(await page.evaluate(() => document.getElementById('site-menu')?.contains(document.activeElement))).toBe(true);
  });

  test('givenOpenMenu_whenPageScrolled_thenMenuStaysInPlaceAndOpen', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    const menu = page.locator('#site-menu');
    const before = await menu.boundingBox();
    await page.mouse.move(195, 800);
    await page.mouse.wheel(0, 600);
    await page.evaluate(() => window.scrollBy(0, 600));
    await expect(menu).toBeVisible();
    const after = await menu.boundingBox();
    expect(after?.y).toBe(before?.y);
  });

  test('givenShortViewport_whenMenuOpened_thenMenuFitsAndScrollsToItsLastControl', async ({ page }) => {
    await page.setViewportSize({ width: 568, height: 320 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    const menu = page.locator('#site-menu');
    const box = await menu.boundingBox();
    expect((box?.y ?? 0) + (box?.height ?? 0)).toBeLessThanOrEqual(320);
    const close = menu.getByRole('button', { name: 'Close menu' });
    await close.scrollIntoViewIfNeeded();
    await expect(close).toBeInViewport();
  });

  test('givenOpenMenu_whenViewportWidens_thenMenuIsHiddenAndNavigationShows', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await page.getByRole('button', { name: 'Menu' }).click();
    await page.setViewportSize({ width: 1280, height: 900 });
    await expect(page.locator('#site-menu')).toBeHidden();
    await expect(page.locator('.header__nav')).toBeVisible();
  });

  test('givenVerificationTabs_whenArrowKeysPressed_thenSelectionMovesAndPanelsFollow', async ({ page }) => {
    await page.goto('/');
    const tabs = page.getByRole('tab');
    await tabs.first().focus();
    await page.keyboard.press('ArrowRight');
    await expect(tabs.nth(1)).toBeFocused();
    await expect(tabs.nth(1)).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('#verify-python')).toBeVisible();
    await expect(page.locator('#verify-node')).toBeHidden();
    await page.keyboard.press('End');
    await expect(tabs.nth(3)).toBeFocused();
    await page.keyboard.press('Home');
    await expect(tabs.first()).toHaveAttribute('aria-selected', 'true');
  });

  test('givenListing_whenFocused_thenItScrollsSidewaysWithTheKeyboard', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    const listing = page.locator('#listing-send-event');
    await listing.focus();
    await expect(listing).toBeFocused();
    await page.keyboard.press('ArrowRight');
    await page.keyboard.press('ArrowRight');
    await page.keyboard.press('End');
    expect(await listing.evaluate((element) => element.scrollWidth > element.clientWidth)).toBe(true);
  });
});

test.describe('copy and figures', () => {
  // The pages with copyable listings (the homepage and the playground; check-code covers every page).
  for (const path of ['/', '/playground/']) {
    test(`givenEveryCopyButtonOn_${path}_whenActivated_thenTheClipboardHoldsTheCheckedListingText`, async ({ page, context, browserName }) => {
      test.skip(browserName !== 'chromium', 'clipboard permissions are granted in Chromium only');
      await context.grantPermissions(['clipboard-read', 'clipboard-write']);
      await page.goto(path);
      const buttons = page.locator('copy-button');
      const count = await buttons.count();
      for (let index = 0; index < count; index += 1) {
        const button = buttons.nth(index);
        const target = await button.getAttribute('data-for');
        // A listing in a closed tab panel: select its tab first.
        const panel = await page.locator(`#${target}`).evaluate((element) => element.closest('[data-tab-panel]')?.id ?? null);
        if (panel !== null) await page.locator(`[role="tab"][aria-controls="${panel}"]`).click();
        await button.getByRole('button').click();
        await expect(button.getByRole('status')).toHaveText('Copied to clipboard.');
        const copied = await page.evaluate(() => navigator.clipboard.readText());
        const listing = page.locator(`#${target}`);
        expect(copied, `${target}: data-copy`).toBe(await listing.getAttribute('data-copy'));
        // The clipboard holds exactly the lines the listing shows (check-code ties both to the contract).
        const shown = await listing.locator('.line').evaluateAll((lines) => lines.map((line) => (line.textContent ?? '').replace(/\u00a0/g, ' ').replace(/ $/, '')).join('\n'));
        expect(copied.replace(/\n$/, ''), `${target}: shown lines`).toBe(shown);
      }
      expect(count, 'copy buttons on the page').toBeGreaterThan(0);
    });
  }

  test('givenCopyButton_whenActivated_thenExactSampleCopiedAndStatusAnnounced', async ({ page, context, browserName }) => {
    test.skip(browserName !== 'chromium', 'clipboard permissions are granted in Chromium only');
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    await page.goto('/');
    await page.getByRole('button', { name: 'Copy: Send an event' }).click();
    await expect(page.locator('#listing-send-event').locator('..').getByRole('status')).toHaveText('Copied to clipboard.');
    const copied = await page.evaluate(() => navigator.clipboard.readText());
    expect(copied).toBe(await page.locator('#listing-send-event').getAttribute('data-copy'));
    expect(copied.startsWith('curl --fail-with-body')).toBe(true);
  });

  for (const [composition, viewport] of [['wide', { width: 1440, height: 900 }], ['narrow', { width: 390, height: 844 }]] as const) {
    test(`givenFigureOne_${composition}_whenRendered_thenEndpointCCycleZeroAndReplayCycleOneAreDistinct`, async ({ page }) => {
      await page.setViewportSize(viewport);
      await page.goto('/');
      const figure = page.locator(`.fig--${composition}`);
      await expect(figure).toBeVisible();
      await expect(figure.getByText('Dead-lettered, cycle 0', { exact: true })).toBeVisible();
      await expect(figure.getByText('you replay: cycle 1', { exact: true })).toBeVisible();
      await expect(figure.getByText('Delivered, cycle 1', { exact: true })).toBeVisible();
      await expect(figure.getByText('final', { exact: true })).toBeVisible();
      await expect(figure.locator('.pill--final')).toHaveCount(1);
    });

    test(`givenFigureOne_${composition}_whenRendered_thenEveryPillLabelFitsInsideItsPill`, async ({ page }) => {
      await page.setViewportSize(viewport);
      await page.goto('/');
      await page.evaluate(() => document.fonts.ready.then(() => undefined));
      const misfits = await page.locator(`.fig--${composition}`).evaluate((svg) => {
        const problems: string[] = [];
        for (const pill of svg.querySelectorAll('rect.pill')) {
          let label = pill.nextElementSibling;
          while (label && !label.classList.contains('pill-text')) label = label.nextElementSibling;
          if (!label) {
            problems.push('a pill without a label');
            continue;
          }
          const outer = pill.getBoundingClientRect();
          const inner = label.getBoundingClientRect();
          if (inner.left < outer.left || inner.right > outer.right || inner.top < outer.top || inner.bottom > outer.bottom) problems.push(label.textContent ?? '');
        }
        const frame = svg.getBoundingClientRect();
        for (const text of svg.querySelectorAll('text')) {
          const box = text.getBoundingClientRect();
          if (box.width > 0 && (box.left < frame.left - 0.5 || box.right > frame.right + 0.5 || box.top < frame.top - 0.5 || box.bottom > frame.bottom + 0.5)) problems.push(`outside the figure: ${text.textContent}`);
        }
        return problems;
      });
      expect(misfits).toEqual([]);
    });
  }

  test('givenTouchDevice_whenFigureShown_thenNoInformationDependsOnHover', async ({ page }) => {
    await page.goto('/');
    // Lane emphasis is the only hover effect, and it is limited to devices that can hover.
    const rule = await page.evaluate(() => [...document.styleSheets].filter((sheet) => sheet.href?.startsWith(location.origin)).flatMap((sheet) => [...sheet.cssRules])
      .some((cssRule) => cssRule instanceof CSSMediaRule && cssRule.conditionText.includes('hover: hover') && cssRule.cssText.includes('.lane')));
    expect(rule).toBe(true);
  });

  test('givenWaitlistSubmission_whenSent_thenOnlyTheSameOriginApiGetsTheAddressAndNothingIsStored', async ({ page, context }) => {
    // MW.4: the address goes to the site's own API and nowhere else, and the browser keeps nothing of
    // it (no storage, no cookie). The challenge script is the local stub (e2e/waitlist.spec.ts).
    const sentinel = 'reader.sentinel@mail.example';
    await page.clock.setFixedTime(new Date('2026-12-28T00:00:00Z')); // the form closes by the visitor's clock
    const requests: string[] = [];
    await page.route('https://challenges.cloudflare.com/**', (route) => route.fulfill({ contentType: 'text/javascript',
      body: 'window.turnstile = { render(el, options) { setTimeout(() => options.callback("stub-pass-site"), 5); return "w1"; }, reset() {} };' }));
    await page.route('**/api/v1/waitlist', (route) => route.fulfill({ status: 202, contentType: 'application/json', body: '{"status":"check-your-inbox","mailDelayed":false}' }));
    page.on('request', (request) => requests.push(`${request.method()} ${request.url()} ${request.postData() ?? ''}`));
    await page.goto('/early-access/');
    await expect(page.locator('#waitlist form')).toHaveAttribute('method', 'dialog');
    await page.locator('#email').fill(sentinel);
    await page.locator('#statement').check();
    await page.locator('waitlist-form[data-ready]').waitFor();
    await page.locator('#waitlist button[type="submit"]').click();
    await page.waitForURL('**/waitlist/check-email/');
    const carrying = requests.filter((entry) => entry.includes(sentinel) || entry.includes('reader.sentinel'));
    expect(carrying).toEqual([expect.stringMatching(/^POST http:\/\/127\.0\.0\.1:4323\/api\/v1\/waitlist /)]);
    expect(page.url().includes('sentinel')).toBe(false);
    const stored = await page.evaluate(() => JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage }, cookie: document.cookie }));
    expect(stored.includes('reader.sentinel')).toBe(false);
    expect((await context.cookies()).length).toBe(0);
  });

  test('givenNoJavaScript_whenWaitlistFormInspected_thenInertWithoutActionAndNoAccessStatementShown', async ({ browser, baseURL }) => {
    const page = await (await browser.newContext({ javaScriptEnabled: false, baseURL })).newPage();
    const watched = await watch(page);
    await page.goto('/early-access/');
    await expect(page.locator('form fieldset')).toHaveAttribute('disabled', '');
    await expect(page.locator('#email')).toBeDisabled();
    expect(await page.locator('form').getAttribute('action')).toBeNull();
    await expect(page.locator('#waitlist').getByText('Joining the waitlist does not grant access.')).toBeVisible();
    // A context without JavaScript still parses noscript as raw text, so its content is read, not seen.
    expect(await page.locator('#waitlist noscript').textContent()).toContain('This form needs JavaScript.');
    await page.locator('form button').click({ force: true });
    expect(watched.foreign).toEqual([]);
  });

  // MW-Q29 (decision 490): vulnerabilities are reported through the repository's private form.
  test('givenSecurityPage_whenReportingSectionOpened_thenItLinksToThePrivateFormAndRequestsNothingFromIt', async ({ page }) => {
    const watched = await watch(page);
    await page.goto('/security/#reporting', { waitUntil: 'networkidle' });
    const section = page.locator('#reporting');
    await expect(section).toBeInViewport();
    for (const paragraph of securityPage.report) await expect(section.getByText(paragraph.text, { exact: true })).toBeVisible();
    // Never followed here: only its address is checked. No other link of the page leaves the site.
    await expect(section.getByRole('link', { name: securityPage.reportLink.text, exact: true })).toHaveAttribute('href', external.securityReport);
    await expect(page.locator('a[href*="//"]')).toHaveCount(1);
    expect(watched.foreign).toEqual([]);
  });

  test('givenSecurityPageOnAWideScreen_whenLaidOut_thenEverySectionsContentFillsTheWideColumnBesideItsHeading', async ({ page }) => {
    // A squeezed list neither overflows nor clips, so the layout detector above does not see it.
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto('/security/');
    const sections = await page.locator('.sec-page__section').evaluateAll((elements) => elements.map((section) => {
      const [whole, heading, content] = [section, section.firstElementChild!, section.lastElementChild!].map((element) => element.getBoundingClientRect());
      return { id: section.id, share: content!.width / whole!.width, beside: content!.left >= heading!.right && content!.top < heading!.bottom };
    }));
    expect(sections.map((section) => section.id)).toEqual([...securityPage.sections.map((section) => section.id), 'reporting']);
    for (const { id, share, beside } of sections) {
      expect(beside, `${id}: beside its heading`).toBe(true);
      // The reporting text keeps its reading measure inside the column, so it is only wider than a third.
      expect(share, `${id}: share of the section's width`).toBeGreaterThan(id === 'reporting' ? 1 / 3 : 1 / 2);
    }
  });

  // MW-Q28 (maintainer decision of 2026-12-16): the approved wording, exactly, wherever the plan's
  // copy puts the access line, and one access wording on the whole site.
  test('givenAccessLinePlaces_whenLoaded_thenEachShowsTheApprovedFreeBetaWording', async ({ page }) => {
    const wording = 'Free during the private beta. Access by invitation.';
    await page.goto('/');
    await expect(page.locator('.hero__note')).toHaveText(wording);
    await expect(page.locator('#beta-heading')).toHaveText(wording);
    await expect(page.locator('.faq__item', { hasText: 'Can I use it today?' }).locator('p')).toHaveText(wording);
    await page.goto('/faq/');
    await expect(page.locator('.faq-item', { hasText: 'Can I use it today?' }).locator('p')).toHaveText(wording);
    await page.goto('/early-access/');
    await expect(page.locator('.ea__access')).toHaveText(wording);
    // Joining is never presented as access: the no-access statement stays beside the form.
    await expect(page.locator('#waitlist').getByText('Joining the waitlist does not grant access.')).toBeVisible();
  });

  test('givenAnyPage_whenLoaded_thenNoOtherAccessWordingIsShown', async ({ page }) => {
    for (const path of PAGES) {
      await page.goto(path);
      const text = await page.locator('body').innerText();
      expect(text.includes('invitation only'), `${path}: the superseded access wording`).toBe(false);
    }
  });

  test('givenWaitlistForm_whenInspected_thenItAsksForNoPaymentDetails', async ({ page }) => {
    await page.goto('/early-access/');
    const fields = await page.locator('#waitlist form').locator('input, select, textarea').evaluateAll((elements) =>
      elements.map((element) => `${element.getAttribute('name')}:${element.getAttribute('type') ?? element.tagName.toLowerCase()}:${element.getAttribute('autocomplete') ?? ''}`));
    // Work email, the separate design-partner box (plan 6.4), a hidden honeypot and the required box about age
    // and country; no payment fields.
    expect(fields).toEqual(['email:email:email', 'design-partner:checkbox:', 'company:text:off', 'age-and-country:checkbox:']);
  });
});
