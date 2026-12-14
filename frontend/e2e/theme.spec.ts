import { expect, test } from '@playwright/test';
import type { Page } from '@playwright/test';

import { expectFocusRing, tabTo } from './keyboard.ts';
import { deadLetteredDelivery, machineApi, projectWithKey } from './operations.ts';
import { everyRoute, seedEveryRoute } from './routes.ts';
import {
  accountMenu,
  DASHBOARD,
  expectNoSeriousAxeViolations,
  expectTheme,
  recordCspViolations,
  SESSION_COOKIE,
  setThemeCookie,
  signIn,
  signOut,
  THEME_COOKIE,
  userFor,
} from './support.ts';
import type { DashboardTheme } from './support.ts';

/**
 * The dark-first themes (maintainer decisions #70 and #71; docs/FRONTEND_PLAN.md §1.3 D-F16, design
 * C and E.20), in Chromium and Firefox: dark for every visitor by default; Dark, Light or System
 * chosen on the account page with the keyboard and kept across reloads and sign-out; the plain form
 * works without JavaScript; System follows the emulated `prefers-color-scheme` in CSS, without a
 * reload; and axe finds no serious or critical violation on every route in light, system-light and
 * system-dark (a11y.spec.ts scans every route, the route handlers' pages included, in the default,
 * dark). The route handlers' own pages carry no stylesheet and stay in the browser's light default.
 */

const ONE_YEAR_SECONDS = 31_536_000;

function themeGroup(page: Page) {
  return page.getByRole('group', { name: 'Theme' });
}

// ==================== CHOOSING A THEME ====================

test('givenSignedInUser_whenThemeChosenWithTheKeyboard_thenAppliedAndKeptAcrossReloadNavigationAndSignOut', async ({ page }, testInfo) => {
  // Given: a new browser on a device that prefers light still gets dark, the default
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ colorScheme: 'light', reducedMotion: 'reduce' });
  await signIn(page, userFor(testInfo, 'themeKeyboard'), '/account');
  await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
  await expectTheme(page, 'dark', 'dark');
  const group = themeGroup(page);
  await expect(group).toHaveAccessibleDescription(/^Dark is the default\./);
  const dark = group.getByRole('radio', { name: 'Dark' });
  const light = group.getByRole('radio', { name: 'Light' });
  await expect(dark).toBeChecked();

  // When: Tab reaches the group once, on its checked button; an arrow key moves to Light; nothing
  // changes before Save; Tab to Save and Enter
  await tabTo(page, dark);
  await expectFocusRing(dark);
  await page.keyboard.press('ArrowRight');
  await expect(light).toBeFocused();
  await expect(light).toBeChecked();
  await expectFocusRing(light);
  await expectTheme(page, 'dark', 'dark');
  // an unsaved choice is not restored by a reload (the form's autocomplete is off; Firefox restores
  // form state otherwise), so the checked button is always the saved theme
  await page.reload();
  await expect(dark).toBeChecked();
  await expectTheme(page, 'dark', 'dark');
  await tabTo(page, dark);
  await page.keyboard.press('ArrowRight');
  await expect(light).toBeChecked();
  const save = page.getByRole('button', { name: 'Save theme' });
  await tabTo(page, save);
  await page.keyboard.press('Enter');
  await page.waitForURL(`${DASHBOARD}/account#appearance`);

  // Then: light at once, the choice shown, the cookie a server-only one-year preference
  await expectTheme(page, 'light', 'light');
  await expect(themeGroup(page).getByRole('radio', { name: 'Light' })).toBeChecked();
  const cookie = (await page.context().cookies(DASHBOARD)).find((entry) => entry.name === THEME_COOKIE);
  expect(cookie?.value).toBe('light');
  expect(cookie?.httpOnly).toBe(true);
  expect(cookie?.secure).toBe(true);
  expect(cookie?.sameSite).toBe('Lax');
  expect(cookie?.path).toBe('/');
  expect(cookie?.domain).toBe('app.localhost');
  const remaining = (cookie?.expires ?? 0) - Date.now() / 1000;
  expect(remaining > ONE_YEAR_SECONDS - 600 && remaining <= ONE_YEAR_SECONDS + 60, `the theme cookie lasts one year (${Math.round(remaining)} s)`).toBe(true);

  // and after a reload, on another page, with the device now preferring dark, and after sign-out
  await page.reload();
  await expectTheme(page, 'light', 'light');
  await page.emulateMedia({ colorScheme: 'dark', reducedMotion: 'reduce' });
  await page.goto('/organizations');
  await expectTheme(page, 'light', 'light');
  await signOut(page);
  await expectTheme(page, 'light', 'light');
  const afterSignOut = await page.context().cookies(DASHBOARD);
  expect(afterSignOut.map((entry) => entry.name)).not.toContain(SESSION_COOKIE);
  expect(afterSignOut.find((entry) => entry.name === THEME_COOKIE)?.value).toBe('light');
  expect(violations).toEqual([]);
});

test.describe('without JavaScript', () => {
  test.use({ javaScriptEnabled: false });

  test('givenJavaScriptDisabled_whenSystemSavedWithThePlainForm_thenTheServerRendersItAndCssFollowsTheDevice', async ({ page }, testInfo) => {
    // Given: no script runs, so nothing but the server's HTML and the stylesheets can apply a theme
    await page.emulateMedia({ colorScheme: 'light', reducedMotion: 'reduce' });
    await signIn(page, userFor(testInfo, 'themeNoScript'), '/account');
    await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
    await expect(page.locator('[data-pending-content-focus]'), 'the shell has not hydrated').toHaveCount(0);
    await expectTheme(page, 'dark', 'dark');

    // When
    await themeGroup(page).getByRole('radio', { name: 'System' }).check();
    await page.getByRole('button', { name: 'Save theme' }).click();
    await page.waitForURL(`${DASHBOARD}/account#appearance`);

    // Then: the device prefers light, then dark
    await expectTheme(page, 'system', 'light');
    await expect(themeGroup(page).getByRole('radio', { name: 'System' })).toBeChecked();
    await page.emulateMedia({ colorScheme: 'dark', reducedMotion: 'reduce' });
    await expectTheme(page, 'system', 'dark');
  });
});

test('givenEachTheme_whenTheDevicePreferenceChanges_thenOnlySystemFollowsItWithoutAReload', async ({ page }, testInfo) => {
  // Given
  await signIn(page, userFor(testInfo, 'themeSystem'), '/account');
  await expect(page.getByRole('heading', { level: 1, name: 'Account' })).toBeVisible();
  const cases: ReadonlyArray<readonly [DashboardTheme, 'light' | 'dark', 'light' | 'dark']> = [
    ['dark', 'light', 'dark'],
    ['dark', 'dark', 'dark'],
    ['light', 'light', 'light'],
    ['light', 'dark', 'light'],
    ['system', 'light', 'light'],
    ['system', 'dark', 'dark'],
  ];

  for (const [theme, preference, shown] of cases) {
    // When
    await setThemeCookie(page.context(), theme);
    await page.emulateMedia({ colorScheme: preference === 'light' ? 'dark' : 'light', reducedMotion: 'reduce' });
    await page.goto('/account');
    await page.emulateMedia({ colorScheme: preference, reducedMotion: 'reduce' });

    // Then: the same document, restyled by the media query alone where the theme is system
    await expectTheme(page, theme, shown);
    await expect(themeGroup(page).getByRole('radio', { name: theme === 'system' ? 'System' : theme === 'dark' ? 'Dark' : 'Light' })).toBeChecked();
  }

  // and a route handler's own page (the sign-in errors, the loop breaker) has no stylesheet and
  // keeps the browser's default light rendering in every theme (design C.1)
  await setThemeCookie(page.context(), 'dark');
  await page.goto('/auth/callback?code=e2e-code&state=e2e-state');
  await expect(page.getByRole('heading', { level: 1, name: 'Sign-in expired, start again' })).toBeVisible();
  await expect(page.locator('meta[name="color-scheme"], link[rel="stylesheet"]')).toHaveCount(0);

  // and an invalid cookie is dark
  await page.context().addCookies([{ name: THEME_COOKIE, value: 'sepia', url: `${DASHBOARD}/`, secure: true, httpOnly: true, sameSite: 'Lax' }]);
  await page.goto('/account');
  await expectTheme(page, 'dark', 'dark');
  await expect(themeGroup(page).getByRole('radio', { name: 'Dark' })).toBeChecked();
});

// ==================== EVERY ROUTE IN EVERY THEME ====================

test('givenEveryRouteInLightSystemLightAndSystemDark_whenScannedWithAxe_thenNoSeriousOrCriticalViolations', async ({ page }, testInfo) => {
  test.setTimeout(900_000);
  // Given: the seeded routes of a11y.spec.ts (which scans them in dark, the default)
  const violations = await recordCspViolations(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const seed = await seedEveryRoute(page, userFor(testInfo, 'themeAxeOwner'), 'Every theme');
  const modes: ReadonlyArray<readonly [DashboardTheme, 'light' | 'dark']> = [
    ['light', 'light'],
    ['system', 'light'],
    ['system', 'dark'],
  ];

  for (const [theme, preference] of modes) {
    const mode = theme === 'system' ? `system-${preference}` : theme;
    await test.step(`every route in ${mode}`, async () => {
      await setThemeCookie(page.context(), theme);
      await page.emulateMedia({ colorScheme: preference, reducedMotion: 'reduce' });

      // When / Then: every page route in a freshly loaded document, in this theme
      for (const route of everyRoute(seed)) {
        await page.goto(route.path);
        await expect(page.getByRole('heading', { level: 1, name: route.heading })).toBeVisible();
        await expectTheme(page, theme, preference);
        await expectNoSeriousAxeViolations(page, testInfo, `${route.label} (${mode})`);
      }

      // the account menu open, and a modal dialog (its contrast measured on a copy in this theme)
      await page.goto(`/organizations/${seed.organizationId}`);
      await accountMenu(page).locator('summary').click();
      await expect(accountMenu(page)).toHaveAttribute('open');
      await expectNoSeriousAxeViolations(page, testInfo, `account menu open (${mode})`);
      await page.goto(`/projects/${seed.projectId}/deliveries/${seed.deliveryId}`);
      await page.getByRole('button', { name: 'Replay delivery' }).click();
      const dialog = page.getByRole('dialog');
      await expect(dialog).toBeVisible();
      await expectNoSeriousAxeViolations(page, testInfo, `replay dialog (${mode})`);
      await page.keyboard.press('Escape');
      await expect(dialog).toBeHidden();

      // and a public page in this theme
      await page.goto('/signed-out');
      await expectTheme(page, theme, preference);
      await expectNoSeriousAxeViolations(page, testInfo, `signed out (${mode})`);
    });
  }
  expect(violations).toEqual([]);
});

// ==================== STATUS GLYPHS ====================

test('givenStateBadges_whenRenderedInEachTheme_thenEveryStateHasAGlyphBesideItsText', async ({ page }, testInfo) => {
  // Given: a dead-lettered delivery's page (delivery status, attempt outcomes, cycle results)
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const setup = await projectWithKey(page, userFor(testInfo, 'themeGlyphOwner'), 'Glyphs');
  const api = await machineApi(setup.apiKey);
  const { deliveryId } = await deadLetteredDelivery(api);
  await api.dispose();

  for (const theme of ['dark', 'light'] as const) {
    // When
    await setThemeCookie(page.context(), theme);
    await page.goto(`/projects/${setup.projectId}/deliveries/${deliveryId}`);
    await expect(page.getByRole('heading', { level: 1, name: `Delivery ${deliveryId.slice(0, 8)}…` })).toBeVisible();
    await expectTheme(page, theme, theme);
    const badges = page.locator('main [data-status-glyph]');
    await expect(badges.first()).toBeVisible();

    // Then: at least the delivery's badge; each state badge has its shape and its text, the glyph
    // hidden from assistive technology
    expect(await badges.count()).toBeGreaterThan(0);
    const shapes = await badges.evaluateAll((elements) =>
      elements.map((element) => ({
        glyph: element.getAttribute('data-status-glyph'),
        svg: element.querySelectorAll('svg[aria-hidden="true"]').length,
        text: (element.textContent ?? '').trim() !== '',
      })),
    );
    expect(shapes.filter((shape) => shape.glyph === 'none' || shape.svg !== 1 || !shape.text)).toEqual([]);
    expect(shapes.map((shape) => shape.glyph)).toContain('cross');
  }
});
