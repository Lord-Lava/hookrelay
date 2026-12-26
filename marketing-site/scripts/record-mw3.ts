// Records the MW.3 review clips of the interactive experiences beyond the hero (scripts/record-hero.ts
// records the hero): the delivery simulator's scenarios and the signature lab, each on desktop and at
// 390 px in both themes; the page-level pause; keyboard use; theme switching; and the simulator under
// reduced motion. Chromium of the pinned Playwright image, offline, against scripts/serve.ts; every
// clip is driven by the page's own controls. Writes OUT/<clip>.webm.
// Usage: node scripts/record-mw3.ts --out DIR [--base http://127.0.0.1:4322]
import { mkdirSync, readdirSync, renameSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { chromium, type Browser, type Page } from 'playwright-core';

const { values } = parseArgs({ options: { out: { type: 'string' }, base: { type: 'string', default: 'http://127.0.0.1:4322' } } });
if (values.out === undefined) throw new Error('--out is required');
const out = values.out;
const raw = path.join(out, 'raw');
mkdirSync(raw, { recursive: true });

const DESKTOP = { width: 1280, height: 800 };
const PHONE = { width: 390, height: 844 };
type Theme = 'dark' | 'light';

interface Clip {
  name: string;
  path: string;
  viewport: { width: number; height: number };
  theme: Theme;
  phone?: boolean;
  reducedMotion?: boolean;
  script: (page: Page) => Promise<void>;
}

const pause = (page: Page, ms: number): Promise<void> => page.waitForTimeout(ms);

async function into(page: Page, selector: string, block: 'start' | 'center' = 'start'): Promise<void> {
  await page.evaluate(([target, where]) => document.querySelector(target!)?.scrollIntoView({ behavior: 'smooth', block: where as ScrollLogicalPosition }), [selector, block]);
  await pause(page, 1200);
}

/** Plays the chosen scenario from its first step to its last with the simulator's own Play. */
async function playScenario(page: Page, index: number): Promise<void> {
  const sim = page.locator('delivery-simulator');
  await sim.locator('[data-sim-scenario]').selectOption(String(index));
  await pause(page, 1200);
  await sim.locator('[data-action="toggle"]').click();
  const end = Date.now() + 40_000;
  await pause(page, 600);
  while (Date.now() < end && (await sim.evaluate((element) => (element as HTMLElement).dataset.state)) === 'playing') await pause(page, 250);
  await pause(page, 1800);
}

// The simulator's scenarios (authorisation section 11): successful delivery, mixed outcomes,
// persistent failure, retry exhaustion, a duplicate submission, an idempotency conflict, a manual
// replay and a replay that fails again.
const SCENARIOS = [0, 1, 2, 5, 7, 8, 9, 10];

async function simulatorTour(page: Page): Promise<void> {
  await page.locator('delivery-simulator[data-ready]').waitFor();
  await into(page, 'delivery-simulator');
  for (const index of SCENARIOS) await playScenario(page, index);
}

async function labTour(page: Page): Promise<void> {
  const lab = page.locator('signature-lab');
  await lab.locator('[data-lab-instrument]').waitFor();
  await into(page, 'signature-lab');
  await pause(page, 1500);
  await lab.getByRole('button', { name: 'Change one byte of the body' }).click();
  await pause(page, 2500);
  await into(page, 'signature-lab [data-lab-verdict]', 'center');
  await pause(page, 1500);
  await lab.getByRole('button', { name: 'Reset' }).click();
  await pause(page, 2000);
  await lab.getByRole('button', { name: 'Change the signature' }).click();
  await pause(page, 2500);
  await lab.getByRole('button', { name: 'Reset' }).click();
  await pause(page, 1500);
  await lab.getByRole('radio', { name: 'Vector B', exact: true }).check();
  await pause(page, 2500);
}

/** The header's "Pause animations", pressed as a visitor does (no scroll to the sticky header). */
async function pressPageControl(page: Page): Promise<void> {
  const box = (await page.locator('.header__motion button').boundingBox())!;
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
}

const clips: Clip[] = [];
const foreign: string[] = [];
for (const theme of ['dark', 'light'] as const) {
  for (const [label, viewport, phone] of [['desktop', DESKTOP, false], ['phone', PHONE, true]] as const) {
    clips.push({ name: `simulator-${label}-${theme}`, path: '/playground/', viewport, theme, phone, script: simulatorTour });
    clips.push({ name: `lab-${label}-${theme}`, path: '/playground/', viewport, theme, phone, script: labTour });
  }
}
clips.push(
  {
    name: 'page-pause-desktop-dark', path: '/', viewport: DESKTOP, theme: 'dark',
    script: async (page) => {
      await into(page, 'hero-lifecycle .instrument');
      await pause(page, 3000);
      await pressPageControl(page);
      await pause(page, 3000);
      await pressPageControl(page);
      await pause(page, 4000);
      await page.goto(`${values.base}/playground/`, { waitUntil: 'networkidle' });
      await into(page, 'delivery-simulator');
      const sim = page.locator('delivery-simulator');
      await sim.locator('[data-sim-scenario]').selectOption('1');
      await sim.locator('[data-action="toggle"]').click();
      await pause(page, 3000);
      await pressPageControl(page);
      await pause(page, 3000);
      await pressPageControl(page);
      await pause(page, 4000);
    },
  },
  {
    name: 'keyboard-desktop-dark', path: '/', viewport: DESKTOP, theme: 'dark',
    script: async (page) => {
      for (let index = 0; index < 9; index += 1) {
        await page.keyboard.press('Tab');
        await pause(page, 450);
      }
      await page.locator('hero-lifecycle [data-action="toggle"]').focus();
      await pause(page, 800);
      await page.keyboard.press('Space');
      await pause(page, 1200);
      for (let index = 0; index < 2; index += 1) {
        await page.keyboard.press('Tab');
        await pause(page, 500);
        await page.keyboard.press('Enter');
        await pause(page, 1200);
      }
      await page.goto(`${values.base}/playground/`, { waitUntil: 'networkidle' });
      await page.locator('delivery-simulator [data-sim-scenario]').focus();
      await into(page, 'delivery-simulator');
      await page.keyboard.press('ArrowDown');
      await pause(page, 1200);
      await page.keyboard.press('Tab');
      await pause(page, 600);
      await page.locator('delivery-simulator [data-action="next"]').focus();
      await page.keyboard.press('Enter');
      await pause(page, 1000);
      await page.locator('signature-lab').getByRole('radio', { name: 'Vector A', exact: true }).focus();
      await into(page, 'signature-lab');
      for (let index = 0; index < 2; index += 1) {
        await page.keyboard.press('ArrowRight');
        await pause(page, 1200);
      }
    },
  },
  {
    name: 'theme-switching-desktop', path: '/', viewport: DESKTOP, theme: 'dark',
    script: async (page) => {
      await pause(page, 1500);
      await page.getByRole('button', { name: 'Light' }).first().click();
      await pause(page, 1500);
      await page.getByRole('button', { name: 'System' }).first().click();
      await pause(page, 1500);
      await page.getByRole('button', { name: 'Dark' }).first().click();
      await pause(page, 1200);
      await page.goto(`${values.base}/playground/`, { waitUntil: 'networkidle' });
      await into(page, 'delivery-simulator');
      await page.getByRole('button', { name: 'Light' }).first().click();
      await pause(page, 1500);
      await into(page, 'signature-lab');
      await page.getByRole('button', { name: 'Dark' }).first().click();
      await pause(page, 1500);
    },
  },
  {
    name: 'simulator-desktop-dark-reduced-motion', path: '/playground/', viewport: DESKTOP, theme: 'dark', reducedMotion: true,
    script: async (page) => {
      const sim = page.locator('delivery-simulator');
      await sim.locator('[data-sim-scenario]').selectOption('1');
      await into(page, 'delivery-simulator');
      for (let step = 0; step < 6; step += 1) {
        await sim.locator('[data-action="previous"]').click();
        await pause(page, 1000);
      }
      await sim.locator('[data-action="toggle"]').click();
      await pause(page, 8000);
    },
  },
);

async function record(browser: Browser, clip: Clip): Promise<void> {
  const context = await browser.newContext({
    viewport: clip.viewport, deviceScaleFactor: clip.phone ? 2 : 1, isMobile: clip.phone ?? false, hasTouch: clip.phone ?? false,
    colorScheme: clip.theme, reducedMotion: clip.reducedMotion ? 'reduce' : 'no-preference', recordVideo: { dir: raw, size: clip.viewport },
  });
  await context.addInitScript((theme) => window.localStorage.setItem('hr-theme', theme), clip.theme);
  const page = await context.newPage();
  page.on('request', (request) => {
    if (!request.url().startsWith(values.base)) foreign.push(`${clip.name}: ${request.url()}`);
  });
  await page.goto(`${values.base}${clip.path}`, { waitUntil: 'networkidle' });
  await clip.script(page);
  const video = await page.video()!.path();
  await context.close();
  renameSync(video, path.join(out, `${clip.name}.webm`));
  console.log(`recorded ${clip.name}.webm`);
}

const browser = await chromium.launch();
try {
  for (const clip of clips) await record(browser, clip);
} finally {
  await browser.close();
}
console.log(`${readdirSync(raw).length} files left in raw/`);
if (foreign.length > 0) {
  console.error(`requests that left ${values.base}:\n${foreign.join('\n')}`);
  process.exit(1);
}
