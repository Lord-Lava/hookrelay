import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';
import { DASHBOARD, required, signIn, stateFile, users } from './support.ts';
import { realShapes, stableOutline } from './synthetic.ts';

/**
 * The marketing site's captures (scripts/verify-docs-quickstart.py --screenshot-set marketing): the
 * screens of marketing-site/screenshots/captures.json in both themes and both viewports, from the
 * seeded synthetic organization, with the dashboard tour's determinism (frozen clock, UTC, en-GB, no
 * motion; tour.spec.ts). Whole viewport, never the browser's own frame. Each capture is taken twice, at
 * 2x and reduced to 1x, and first the document is searched for values of a real one's shape. The
 * anchors of the callouts are measured on the page, never typed. captures.json in the output directory
 * holds what the manifest needs; the harness reduces the images and writes the manifest.
 */
interface Target {
  role?: 'button' | 'combobox' | 'dialog' | 'heading' | 'table';
  name?: string;
  text?: string;
}

interface Capture {
  id: string;
  route: string;
  ready: Target;
  press?: string;
  anchors: Record<string, Target>;
}

const LIST = path.resolve(import.meta.dirname, '../../marketing-site/screenshots/captures.json');
const THEMES = ['dark', 'light'] as const;
const VIEWPORTS = { desktop: { width: 1440, height: 900 }, mobile: { width: 390, height: 844 } } as const;
const THEME_COOKIE = '__Host-hr_theme';

test.use({ deviceScaleFactor: 2 });

function find(page: Page, target: Target): Locator {
  const main = page.getByRole('main');
  if (target.text !== undefined) return main.getByText(target.text).filter({ visible: true }).first();
  // A modal dialog is found on the page: the rest of the document is inert behind it.
  const scope = target.role === 'dialog' ? page : main;
  return scope.getByRole(target.role!, target.name === undefined ? {} : { name: target.name, exact: true }).first();
}

/** The part of an element inside the viewport, in CSS pixels; null when none of it is. */
async function visibleBox(locator: Locator, viewport: { width: number; height: number }) {
  if (await locator.count() === 0) return null;
  const box = await locator.boundingBox();
  if (box === null || box.x < 0 || box.y < 0 || box.x >= viewport.width || box.y >= viewport.height) return null;
  const round = (value: number) => Math.round(value * 10) / 10;
  return {
    x: round(box.x), y: round(box.y),
    width: round(Math.min(box.width, viewport.width - box.x)), height: round(Math.min(box.height, viewport.height - box.y)),
  };
}

test('givenMarketingSeed_whenCaptured_thenEveryScreenInBothThemesAndViewports', { tag: '@marketing-capture' }, async ({ page, context, browser }) => {
  // Given
  test.setTimeout(600_000);
  const seeded = JSON.parse(readFileSync(stateFile('tour.json'), 'utf8')) as Record<string, string>;
  const { captures } = JSON.parse(readFileSync(LIST, 'utf8')) as { captures: Capture[] };
  const directory = path.join(required('DOCS_E2E_OUTPUT_DIR'), 'screens');
  mkdirSync(directory, { recursive: true });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.clock.setFixedTime(new Date(seeded['time']!));
  await signIn(page, users()['tour']!, `/organizations/${seeded['organizationId']}`);
  const taken: object[] = [];

  // When
  for (const theme of THEMES) {
    await context.addCookies([{ name: THEME_COOKIE, value: theme, url: DASHBOARD, secure: true, httpOnly: true, sameSite: 'Lax' }]);
    for (const [viewport, size] of Object.entries(VIEWPORTS)) {
      await page.setViewportSize(size);
      for (const capture of captures) {
        await page.goto(capture.route.replace(/\{(\w+)\}/g, (_, name: string) => seeded[name] ?? `missing-${name}`));
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        await expect(page.locator('html')).toHaveCSS('color-scheme', theme);
        if (capture.press !== undefined) await page.getByRole('main').getByRole('button', { name: capture.press, exact: true }).click();
        await expect(find(page, capture.ready), capture.id).toBeVisible();
        await page.waitForLoadState('networkidle');
        await page.evaluate(() => document.fonts.ready.then(() => undefined));
        // A boolean per kind: the message never holds the value.
        expect(realShapes(await page.content()), `${capture.id}: values of a real one's shape in the document`).toEqual([]);

        const anchors: Record<string, object> = {};
        for (const [name, target] of Object.entries(capture.anchors)) {
          const box = await visibleBox(find(page, target), size);
          if (box !== null) anchors[name] = box;
        }
        const file = `${capture.id}-${theme}-${viewport}`;
        for (const [density, scale] of [['1x', 'css'], ['2x', 'device']] as const) {
          await page.screenshot({ path: path.join(directory, `${file}-${density}.png`), animations: 'disabled', caret: 'hide', scale });
        }
        taken.push({
          id: capture.id, route: capture.route, title: await page.title(), theme, viewport, ...size, anchors, file,
          outline: createHash('sha256').update(stableOutline(await page.locator('body').ariaSnapshot())).digest('hex'),
        });
      }
    }
  }

  // Then
  expect(taken).toHaveLength(captures.length * THEMES.length * Object.keys(VIEWPORTS).length);
  writeFileSync(path.join(directory, 'captures.json'), `${JSON.stringify({ browser: `chromium ${browser.version()}`, captures: taken })}\n`);
});
