// The dashboard section of the homepage with the screenshots switched on (fixture images; run by
// playwright.screenshots.config.ts only).
import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

const SECTION = '#dashboard';

function imageRequests(page: Page): string[] {
  const requested: string[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/screenshots/')) requested.push(new URL(request.url()).pathname);
  });
  return requested;
}

async function open(page: Page, theme?: string): Promise<void> {
  if (theme !== undefined) await page.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
  await page.goto('/', { waitUntil: 'networkidle' });
}

const shown = (page: Page) => page.locator(`${SECTION} img:visible`);
const loaded = (page: Page) => expect.poll(() => shown(page).evaluateAll((images) =>
  images.every((image) => (image as HTMLImageElement).complete && (image as HTMLImageElement).naturalWidth > 0))).toBe(true);

test.describe('dashboard screenshots', () => {
  for (const theme of ['dark', 'light'] as const) {
    test(`givenTheme_${theme}_whenSectionReached_thenOnlyThatThemesOpenTabIsFetched`, async ({ page }) => {
      // Given: nothing is fetched while the section is far below
      const requested = imageRequests(page);
      await open(page, theme);
      expect(requested).toEqual([]);

      // When
      await page.locator(SECTION).scrollIntoViewIfNeeded();
      await shown(page).first().scrollIntoViewIfNeeded();
      await loaded(page);

      // Then
      expect(new Set(requested).size).toBe(1);
      // The desktop WebKit project has a 2x display.
      expect(requested[0]).toContain(`-${theme}-desktop-${await page.evaluate(() => window.devicePixelRatio)}x.`);
    });
  }

  test('givenPhone_whenSectionReached_thenThePhoneCaptureIsShownWithItsOwnMarkers', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await open(page);
    await shown(page).first().scrollIntoViewIfNeeded();
    await loaded(page);
    expect(await shown(page).first().evaluate((image) => (image as HTMLImageElement).currentSrc)).toContain('-dark-mobile-');
    await expect(page.locator(`${SECTION} .shot__markers:visible`)).toHaveClass(/shot__only--mobile/);
    // A callout whose element is not on the phone's capture is left out, and the link opens that capture.
    await expect(page.locator(`${SECTION} .shot__callouts li:visible`)).toHaveCount(1);
    await expect(page.locator(`${SECTION} a[data-zoom]:visible`)).toHaveAttribute('href', /-dark-mobile-2x\./);
  });

  test('givenTabs_whenArrowKeysPressed_thenThePanelFollows', async ({ page }) => {
    await open(page);
    const tabs = page.locator(`${SECTION} [role="tab"]`);
    await tabs.first().focus();
    await page.keyboard.press('ArrowRight');
    await expect(tabs.nth(1)).toBeFocused();
    await expect(page.locator(`${SECTION} [role="tabpanel"]:visible`)).toHaveAttribute('id', (await tabs.nth(1).getAttribute('aria-controls'))!);
    await expect(shown(page)).toHaveCount(1);
    // Every panel starts at the same place, so changing tabs moves nothing.
    const gap = () => page.locator(`${SECTION} [role="tabpanel"]:visible`).evaluate((panel) => getComputedStyle(panel).marginBlockStart);
    const second = await gap();
    await page.keyboard.press('Home');
    expect(await gap()).toBe(second);
  });

  test('givenSlowImage_whenItArrives_thenNothingMoves', async ({ page }) => {
    // Given: the image waits until the test lets it through
    let release = (): void => undefined;
    const held = new Promise<void>((resolve) => { release = resolve; });
    await page.route('**/screenshots/**', async (route) => { await held; await route.continue(); });
    await open(page);
    await shown(page).first().scrollIntoViewIfNeeded();
    const caption = page.locator(`${SECTION} .shot__caption:visible`);
    const place = () => caption.evaluate((element) => element.getBoundingClientRect().top + window.scrollY);
    const before = await place();

    // When
    release();
    await loaded(page);

    // Then
    expect(Math.abs(await place() - before)).toBeLessThanOrEqual(1);
  });

  test('givenZoomLink_whenOpenedWithTheKeyboard_thenDialogScrollsClosesWithEscapeAndReturnsFocus', async ({ page }) => {
    await open(page);
    const link = page.locator(`${SECTION} a[data-zoom]:visible`);
    const dialog = page.locator(`${SECTION} dialog`);
    await expect(link).toHaveAccessibleName(/^Open the full-size image\s?: Deliveries$/);
    await link.focus();
    await page.keyboard.press('Enter');
    await expect(dialog).toBeVisible();
    await expect(dialog).toHaveAccessibleName('Full-size image');
    await expect(dialog.getByRole('button', { name: 'Close' })).toBeFocused();
    await expect(dialog.locator('img')).toHaveAttribute('alt', (await shown(page).first().getAttribute('alt'))!);
    // The image is wider than the dialog and scrolls inside its named, focusable region.
    const frame = dialog.getByRole('region', { name: 'Full-size image' });
    await expect(frame).toHaveAttribute('tabindex', '0');
    expect(await frame.evaluate((element) => element.scrollWidth > element.clientWidth)).toBe(true);
    await page.keyboard.press('Escape');
    await expect(dialog).toBeHidden();
    await expect(link).toBeFocused();
    // The button closes it too.
    await link.click();
    await dialog.getByRole('button', { name: 'Close' }).click();
    await expect(dialog).toBeHidden();
    await expect(link).toBeFocused();
  });

  test('givenOpenDialog_whenScannedWithAxe_thenNoViolation', async ({ page }) => {
    // The scan is the last step: Playwright's Firefox crashes the page when a role is looked up after axe
    // scanned an open dialog. The journey above, without axe, is unaffected.
    await open(page);
    await page.locator(`${SECTION} a[data-zoom]:visible`).click();
    await expect(page.locator(`${SECTION} dialog img`)).toBeVisible();
    const results = await new AxeBuilder({ page }).include(`${SECTION} dialog`).analyze();
    expect(results.violations.map(({ id }) => id)).toEqual([]);
  });

  test('givenCaptions_whenRead_thenEachSaysTheDataIsSyntheticAndWhatWasCaptured', async ({ page }) => {
    await open(page);
    for (const text of await page.locator(`${SECTION} .shot__caption`).allTextContents()) {
      expect(text).toMatch(/^Synthetic data\. Captured from .+ v0\.0\.0 on 1 January 2026\.$/);
    }
  });

  test.describe('without JavaScript', () => {
    test.use({ javaScriptEnabled: false });
    test('givenNoJavaScript_whenLoaded_thenEveryScreenIsShownUnderItsHeadingAndLinksToItsImage', async ({ page, request }) => {
      await page.goto('/');
      const panels = page.locator(`${SECTION} [data-tab-panel]`);
      expect(await panels.count()).toBeGreaterThan(1);
      for (const panel of await panels.all()) {
        await expect(panel.getByRole('heading', { level: 3 })).toBeVisible();
        const image = await request.get((await panel.locator('a[data-zoom]:visible').getAttribute('href'))!);
        expect(image.headers()['content-type']).toBe('image/png');
      }
    });
  });
});
