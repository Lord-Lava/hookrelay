// Records short clips of the animated hero (MW.3 checkpoint): desktop and phone, dark and light,
// the hero autoplaying from load to its rest frame; one desktop clip of the controls (pause, steps
// with the details layer on, play from the start); and one under reduced motion. Chromium of the
// pinned Playwright image, offline, against scripts/serve.ts.
// Usage: node scripts/record-hero.ts --out DIR [--base http://127.0.0.1:4322]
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

async function state(page: Page): Promise<string | undefined> {
  return page.locator('hero-lifecycle').evaluate((element) => (element as HTMLElement).dataset.state);
}

async function untilPlaying(page: Page, timeout = 10_000): Promise<void> {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    if ((await state(page)) === 'playing') return;
    await page.waitForTimeout(100);
  }
  throw new Error('the hero did not start playing');
}

async function untilRest(page: Page, timeout = 30_000): Promise<void> {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    if ((await state(page)) === 'rest' && (await page.evaluate(() => document.getAnimations().length)) === 0) return;
    await page.waitForTimeout(250);
  }
  throw new Error('the hero did not reach its rest frame');
}

interface Clip {
  name: string;
  viewport: { width: number; height: number };
  theme: 'dark' | 'light';
  reducedMotion?: boolean;
  phone?: boolean;
  script: (page: Page) => Promise<void>;
}

async function autoplay(page: Page): Promise<void> {
  // The page opens on the hero; a phone shows the figure's key frame first and plays it once it is
  // scrolled into view, a desktop as soon as a third of the figure shows.
  await page.waitForTimeout(1200);
  await page.locator('hero-lifecycle .instrument').evaluate((element) => element.querySelector('.instrument__stage')!.scrollIntoView({ behavior: 'smooth', block: 'center' }));
  await untilPlaying(page);
  await untilRest(page);
  await page.waitForTimeout(1500);
}

const clips: Clip[] = [
  { name: 'hero-desktop-dark', viewport: DESKTOP, theme: 'dark', script: autoplay },
  { name: 'hero-desktop-light', viewport: DESKTOP, theme: 'light', script: autoplay },
  { name: 'hero-phone-dark', viewport: PHONE, theme: 'dark', phone: true, script: autoplay },
  { name: 'hero-phone-light', viewport: PHONE, theme: 'light', phone: true, script: autoplay },
  {
    name: 'hero-desktop-dark-controls', viewport: DESKTOP, theme: 'dark',
    script: async (page) => {
      await page.locator('hero-lifecycle .instrument').evaluate((element) => element.scrollIntoView({ block: 'start' }));
      await page.waitForTimeout(5200);
      await page.locator('[data-action="toggle"]').click();
      await page.waitForTimeout(1500);
      await page.getByText('Show technical details').click();
      await page.waitForTimeout(1200);
      for (let step = 0; step < 3; step += 1) {
        await page.locator('[data-action="next"]').click();
        await page.waitForTimeout(1600);
      }
      await page.locator('[data-action="previous"]').click();
      await page.waitForTimeout(1600);
      await page.locator('.transcript summary').click();
      await page.waitForTimeout(1500);
      await page.locator('[data-action="restart"]').click();
      await untilRest(page);
      await page.waitForTimeout(1500);
    },
  },
  {
    name: 'hero-desktop-dark-reduced-motion', viewport: DESKTOP, theme: 'dark', reducedMotion: true,
    script: async (page) => {
      await page.locator('hero-lifecycle .instrument').evaluate((element) => element.scrollIntoView({ block: 'start' }));
      await page.waitForTimeout(2000);
      for (let step = 0; step < 5; step += 1) {
        await page.locator('[data-action="previous"]').click();
        await page.waitForTimeout(1300);
      }
      for (let step = 0; step < 5; step += 1) {
        await page.locator('[data-action="next"]').click();
        await page.waitForTimeout(1300);
      }
      await page.waitForTimeout(1000);
    },
  },
];

async function record(browser: Browser, clip: Clip): Promise<void> {
  const context = await browser.newContext({
    viewport: clip.viewport, deviceScaleFactor: clip.phone ? 2 : 1, isMobile: clip.phone ?? false, hasTouch: clip.phone ?? false,
    reducedMotion: clip.reducedMotion ? 'reduce' : 'no-preference', recordVideo: { dir: raw, size: clip.viewport },
  });
  await context.addInitScript((theme) => window.localStorage.setItem('hr-theme', theme), clip.theme);
  const page = await context.newPage();
  await page.goto(`${values.base}/`, { waitUntil: 'networkidle' });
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
