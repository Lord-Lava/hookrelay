// Records a short screen recording of the built site for review (MW.2 deliverable): navigation,
// theme switching, keyboard focus and the implemented microinteractions (lane emphasis, the
// technical-details switch, the transcript, copy, tabs, the phone menu). Chromium of the pinned
// Playwright image, offline, against scripts/serve.ts. Writes OUT/mw2-walkthrough.webm.
// Usage: node scripts/record.ts --out DIR [--base http://127.0.0.1:4322]
import { mkdirSync, renameSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { chromium, type Page } from 'playwright-core';

const { values } = parseArgs({ options: { out: { type: 'string' }, base: { type: 'string', default: 'http://127.0.0.1:4322' } } });
if (values.out === undefined) throw new Error('--out is required');
const out = values.out;
const raw = path.join(out, 'raw');
mkdirSync(raw, { recursive: true });

const pause = (page: Page, ms: number): Promise<void> => page.waitForTimeout(ms);

async function scrollTo(page: Page, selector: string): Promise<void> {
  await page.evaluate((target) => document.querySelector(target)?.scrollIntoView({ behavior: 'smooth', block: 'start' }), selector);
  await pause(page, 1400);
}

const browser = await chromium.launch();
const desktop = await browser.newContext({ viewport: { width: 1280, height: 800 }, recordVideo: { dir: raw, size: { width: 1280, height: 800 } } });
await desktop.grantPermissions(['clipboard-read', 'clipboard-write']);
const page = await desktop.newPage();
await page.goto(`${values.base}/`, { waitUntil: 'networkidle' });
await pause(page, 1800);
// Keyboard focus through the header.
for (let index = 0; index < 7; index += 1) {
  await page.keyboard.press('Tab');
  await pause(page, 450);
}
// Theme: light, then system, then dark.
await page.getByRole('button', { name: 'Light' }).first().click();
await pause(page, 1200);
await page.getByRole('button', { name: 'Dark' }).first().click();
await pause(page, 900);
// Figure 1: lane emphasis on hover, the details switch, the transcript.
await scrollTo(page, '.instrument');
for (const lane of ['a', 'b', 'c']) {
  await page.locator(`.fig--wide [data-lane="${lane}"] .bullet`).hover({ force: true });
  await pause(page, 900);
}
await page.mouse.move(10, 10);
await page.getByText('Show technical details').click();
await pause(page, 1600);
await page.locator('.transcript summary').click();
await pause(page, 1600);
// The chapters.
for (const selector of ['.why__grid', '#acceptance', '#retries', '#failures', '#duplicates', '#signatures']) await scrollTo(page, selector);
await page.getByRole('tab', { name: 'Python' }).click();
await pause(page, 900);
await page.keyboard.press('ArrowRight');
await pause(page, 900);
await scrollTo(page, '#acceptance');
await page.getByRole('button', { name: 'Copy: Send an event' }).click();
await pause(page, 1400);
await scrollTo(page, '.closing');
// Navigation to the content pages.
for (const name of ['How it works', 'Playground', 'Security', 'FAQ']) {
  await page.locator('.header__nav').getByRole('link', { name }).click();
  await page.waitForLoadState('networkidle');
  await pause(page, 1300);
  await page.mouse.wheel(0, 700);
  await pause(page, 900);
}
await page.locator('.header__cta').click();
await page.waitForLoadState('networkidle');
await pause(page, 2000);
const desktopVideo = await page.video()!.path();
await desktop.close();

const phone = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2,
  recordVideo: { dir: raw, size: { width: 390, height: 844 } } });
const mobile = await phone.newPage();
await mobile.goto(`${values.base}/`, { waitUntil: 'networkidle' });
await pause(mobile, 1500);
await mobile.mouse.wheel(0, 500);
await pause(mobile, 1200);
await mobile.evaluate(() => window.scrollTo({ top: 0, behavior: 'smooth' }));
await pause(mobile, 900);
await mobile.getByRole('button', { name: 'Menu' }).click();
await pause(mobile, 1500);
await mobile.locator('#site-menu').getByRole('button', { name: 'Light' }).click();
await pause(mobile, 1200);
await mobile.keyboard.press('Escape');
await pause(mobile, 1200);
const phoneVideo = await mobile.video()!.path();
await phone.close();
await browser.close();

// Each page's video file is named after the page, so the files are renamed from their page objects.
renameSync(desktopVideo, path.join(out, 'mw2-walkthrough-desktop.webm'));
renameSync(phoneVideo, path.join(out, 'mw2-walkthrough-phone.webm'));
console.log(`recorded 2 videos; ${readdirSync(raw).length} files left in raw/`);
