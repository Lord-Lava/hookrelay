// Renders the shared Open Graph image (plan 12.2: rendered in the pinned Playwright image from an
// HTML template, 1200 x 630, text from the registry): the category label, the product name with its
// mark, and the headline (one sentence a line), in the dark theme's colours and the self-hosted sans face. Writes
// public/og/default.png, or with --check renders to a temporary file and fails unless it equals the
// committed image byte for byte (the e2e job runs the check, so the image never drifts from the
// registry, the tokens or the fonts). Run in the container: scripts/og-in-container.sh [--check].
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { chromium } from 'playwright-core';
import { brand, openGraph } from '../src/config/site.ts';
import { hero } from '../src/content/home.ts';
import { resolve, themes } from './lib-tokens.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const OUTPUT = path.join(SITE, 'public', openGraph.image);

function escape(text: string): string {
  return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** The template: no network, the font inlined as a data URL, every string from the registry. */
export function template(): string {
  const dark = themes().dark;
  const colour = (role: string): string => resolve(dark, role);
  const font = readFileSync(path.join(SITE, 'public', 'fonts', 'atkinson-hyperlegible-next-latin-wght.woff2')).toString('base64');
  const mark = readFileSync(path.join(SITE, 'src', 'assets', 'brand', 'mark.svg'), 'utf8');
  return `<!doctype html><html><head><meta charset="utf-8"><style>
@font-face { font-family: Sans; src: url(data:font/woff2;base64,${font}) format('woff2'); font-weight: 400 800; }
html, body { margin: 0; width: ${openGraph.width}px; height: ${openGraph.height}px; }
body { box-sizing: border-box; padding: 72px 80px; display: flex; flex-direction: column; justify-content: space-between;
  background: ${colour('surface-page')}; color: ${colour('text-primary')}; font-family: Sans; }
.top { display: flex; align-items: center; gap: 20px; font-size: 40px; font-weight: 700; }
.top svg { width: 64px; height: 64px; padding: 6px; border-radius: 10px; box-sizing: border-box;
  background: ${colour('text-primary')}; color: ${colour('surface-page')}; }
.category { font-size: 28px; font-weight: 600; color: ${colour('text-secondary')}; letter-spacing: 0.01em; }
h1 { margin: 16px 0 0; font-size: 80px; line-height: 1.04; font-weight: 800; letter-spacing: -0.03em; }
.rule { height: 4px; width: 160px; background: ${colour('accent-line')}; }
</style></head><body>
<div class="top">${mark}<span>${escape(brand.wordmark)}</span></div>
<div><div class="category">${escape(hero.category.text)}</div><h1>${hero.headline.text.split(/(?<=\.)\s+/).map(escape).join('<br>')}</h1></div>
<div class="rule"></div>
</body></html>`;
}

export async function render(file: string): Promise<void> {
  const browser = await chromium.launch();
  try {
    const page = await browser.newPage({ viewport: { width: openGraph.width, height: openGraph.height }, deviceScaleFactor: 1 });
    await page.setContent(template(), { waitUntil: 'load' });
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    await page.screenshot({ path: file, type: 'png' });
  } finally {
    await browser.close();
  }
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { check: { type: 'boolean', default: false } } });
  if (!values.check) {
    await render(OUTPUT);
    console.log(`og: wrote ${path.relative(SITE, OUTPUT)}`);
  } else {
    const fresh = path.join(mkdtempSync(path.join(tmpdir(), 'og-')), 'default.png');
    await render(fresh);
    if (!readFileSync(fresh).equals(readFileSync(OUTPUT))) {
      writeFileSync(path.join(SITE, 'build', 'og-fresh.png'), readFileSync(fresh));
      console.error(`og: ${path.relative(SITE, OUTPUT)} differs from a fresh render (written to build/og-fresh.png); run scripts/og-in-container.sh`);
      process.exit(1);
    }
    console.log(`og: ${path.relative(SITE, OUTPUT)} equals a fresh render`);
  }
}
