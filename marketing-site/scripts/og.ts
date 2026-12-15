// Renders the shared Open Graph image (plan 12.2: rendered in the pinned Playwright image from an
// HTML template, 1200 x 630, text from the registry): the category label, the product name with its
// mark, and the headline (one sentence a line), in the dark theme's colours and the self-hosted sans
// face. Writes public/og/default.png and tools/og/default.inputs.sha256: the SHA-256 of everything
// the image is rendered from (the template with the registry strings, tokens, font and mark inlined,
// the Playwright version and the pinned image) and the SHA-256 of the image itself. --check fails
// when either differs from the record, so the image cannot drift from the registry, the tokens or the
// fonts; it renders nothing, so its result does not depend on the machine's rasteriser (pixels
// differ between arm64 and amd64 Chromium). Render: scripts/og-in-container.sh; check (in the
// gates, no browser): node scripts/og.ts --check.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { createHash } from 'node:crypto';
import { brand, openGraph } from '../src/config/site.ts';
import { hero } from '../src/content/home.ts';
import { resolve, themes } from './lib-tokens.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const OUTPUT = path.join(SITE, 'public', openGraph.image);
const RECORD = path.join(SITE, 'tools', 'og', 'default.inputs.sha256');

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

/** The SHA-256 of the image's inputs: the template, the renderer's version and its image. */
export function inputHash(): string {
  const playwright = JSON.parse(readFileSync(path.join(SITE, 'node_modules', 'playwright-core', 'package.json'), 'utf8')) as { version: string };
  const image = /^image='([^']+)'$/m.exec(readFileSync(path.join(SITE, 'scripts', 'e2e-in-container.sh'), 'utf8'))?.[1] ?? '';
  return createHash('sha256').update(template()).update(`\nplaywright-core ${playwright.version}\n${image}\n`).digest('hex');
}

/** The SHA-256 of the committed image, recorded beside the input hash so a swapped file fails too. */
export function pngHash(): string {
  try {
    return createHash('sha256').update(readFileSync(OUTPUT)).digest('hex');
  } catch {
    return '';
  }
}

export async function render(file: string): Promise<void> {
  const { chromium } = await import('playwright-core');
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
    mkdirSync(path.dirname(RECORD), { recursive: true });
    writeFileSync(RECORD, `${inputHash()}  inputs\n${pngHash()}  ${path.relative(SITE, OUTPUT)}\n`);
    console.log(`og: wrote ${path.relative(SITE, OUTPUT)} and ${path.relative(SITE, RECORD)}`);
  } else {
    let lines: string[];
    try {
      lines = readFileSync(RECORD, 'utf8').trim().split('\n').map((line) => line.split(/\s+/)[0] ?? '');
    } catch {
      lines = [];
    }
    if (lines[1] !== pngHash()) {
      console.error(`og: ${path.relative(SITE, OUTPUT)} is not the image that was rendered (its SHA-256 differs from the record); run scripts/og-in-container.sh`);
      process.exit(1);
    }
    if (lines[0] !== inputHash()) {
      console.error(`og: the inputs of ${path.relative(SITE, OUTPUT)} changed (registry, tokens, font, mark or renderer); run scripts/og-in-container.sh and commit both files`);
      process.exit(1);
    }
    console.log(`og: ${path.relative(SITE, OUTPUT)} was rendered from the current inputs`);
  }
}
