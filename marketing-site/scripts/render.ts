// Renders the built site for visual review: the homepage at 1440 x 900, 1024, 768 and 390 x 844
// (first viewport and full page) and every other page at 1440 and 390 (full page), in the dark and
// the light theme. Every page is also rendered at 320 px with its text enlarged to 200 % (full page),
// and the homepage at 320 px (full page) and at 1280 x 800 with 200 % text (first viewport), the
// cases of maintainer review F02 and decision 174. Every render has both fonts loaded and reduced
// motion (the static frames). Run in the pinned Playwright image by scripts/render-in-container.sh,
// which serves dist/ with its _headers first. Fails on a CSP violation, a console error, a request
// that leaves 127.0.0.1 or a face that did not load. Writes renders.md and render-log.txt next to
// the images.
//
// Usage: node scripts/render.ts --out DIR [--base http://127.0.0.1:4322] [--pages /,/faq/]
import { mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { chromium } from 'playwright-core';

const { values } = parseArgs({
  options: {
    out: { type: 'string' },
    base: { type: 'string', default: 'http://127.0.0.1:4322' },
    pages: { type: 'string', default: '/,/how-it-works/,/playground/,/security/,/early-access/,/design-partners/,/faq/,/privacy/,/terms/,/404.html' },
  },
});
if (values.out === undefined) throw new Error('--out is required');
const out = values.out;
mkdirSync(out, { recursive: true });

interface Shot { name: string; width: number; height: number; fullPage: boolean; mobile: boolean; scale: number; text?: number }
const HOME_SHOTS: Shot[] = [
  { name: '1440x900', width: 1440, height: 900, fullPage: false, mobile: false, scale: 2 },
  { name: '1440-full', width: 1440, height: 900, fullPage: true, mobile: false, scale: 1 },
  { name: '1024x768', width: 1024, height: 768, fullPage: false, mobile: false, scale: 2 },
  { name: '1024-full', width: 1024, height: 768, fullPage: true, mobile: false, scale: 1 },
  { name: '768x1024', width: 768, height: 1024, fullPage: false, mobile: false, scale: 2 },
  { name: '768-full', width: 768, height: 1024, fullPage: true, mobile: false, scale: 1 },
  { name: '390x844', width: 390, height: 844, fullPage: false, mobile: true, scale: 2 },
  { name: '390-full', width: 390, height: 844, fullPage: true, mobile: true, scale: 2 },
  { name: '320-full', width: 320, height: 800, fullPage: true, mobile: true, scale: 2 },
  { name: '1280x800-text200', width: 1280, height: 800, fullPage: false, mobile: false, scale: 1, text: 2 },
  { name: '320-text200-full', width: 320, height: 800, fullPage: true, mobile: true, scale: 2, text: 2 },
];
const PAGE_SHOTS: Shot[] = [
  { name: '1440-full', width: 1440, height: 900, fullPage: true, mobile: false, scale: 1 },
  { name: '390-full', width: 390, height: 844, fullPage: true, mobile: true, scale: 2 },
  { name: '320-text200-full', width: 320, height: 800, fullPage: true, mobile: true, scale: 2, text: 2 },
];
const themes = ['dark', 'light'] as const;
const problems: string[] = [];
const rows: string[] = [];

const browser = await chromium.launch();
for (const page of values.pages.split(',')) {
  const shots = page === '/' ? HOME_SHOTS : PAGE_SHOTS;
  for (const theme of themes) {
    for (const shot of shots) {
      const context = await browser.newContext({
        viewport: { width: shot.width, height: shot.height },
        deviceScaleFactor: shot.scale,
        isMobile: shot.mobile,
        hasTouch: shot.mobile,
        colorScheme: theme,
        reducedMotion: 'reduce',
      });
      await context.addInitScript((value) => window.localStorage.setItem('hr-theme', value), theme);
      const tab = await context.newPage();
      tab.on('console', (message) => {
        if (message.type() === 'error') problems.push(`${page} ${theme} ${shot.name}: console: ${message.text()}`);
      });
      tab.on('request', (request) => {
        if (!request.url().startsWith(values.base)) problems.push(`${page}: foreign request ${request.url()}`);
      });
      await tab.addInitScript(() => {
        document.addEventListener('securitypolicyviolation', (event) => {
          console.error(`CSP violation: ${event.violatedDirective} ${event.blockedURI}`);
        });
      });
      await tab.goto(new URL(page, values.base).toString(), { waitUntil: 'networkidle' });
      // Text-only enlargement, as the e2e layout tests apply it: the root font size, not the zoom.
      if (shot.text !== undefined) await tab.evaluate((scale) => { document.documentElement.style.fontSize = `${scale * 100}%`; }, shot.text);
      // A face must load wherever the page sets text in it (the mono face only where code or figure
      // labels use it; the browser does not fetch a face no text needs).
      const { loaded, used } = await tab.evaluate(async () => {
        await document.fonts.ready;
        const families = new Set<string>();
        for (const element of document.querySelectorAll('body *')) {
          if (!element.childNodes.length || ![...element.childNodes].some((node) => node.nodeType === 3 && node.textContent?.trim())) continue;
          families.add(getComputedStyle(element).fontFamily.split(',')[0]!.replace(/"/g, '').trim());
        }
        return { loaded: [...document.fonts].filter((face) => face.status === 'loaded').map((face) => face.family.replace(/"/g, '')), used: [...families] };
      });
      for (const family of ['Atkinson Hyperlegible Next', 'JetBrains Mono']) {
        if (used.includes(family) && !loaded.includes(family)) problems.push(`${page} ${theme} ${shot.name}: ${family} is used but not loaded`);
      }
      if (!loaded.includes('Atkinson Hyperlegible Next')) problems.push(`${page} ${theme} ${shot.name}: Atkinson Hyperlegible Next not loaded`);
      const slug = page === '/' ? 'home' : page.replace(/^\/|\/$/g, '').replace(/\.html$/, '').replace(/\//g, '-');
      const file = `${slug}-${theme}-${shot.name}.png`;
      await tab.screenshot({ path: path.join(out, file), fullPage: shot.fullPage });
      const text = shot.text === undefined ? '' : `, ${shot.text * 100} % text`;
      rows.push(`| \`${file}\` | ${page} | ${theme} | ${shot.width} px${shot.fullPage ? ', full page' : ` x ${shot.height}, first viewport`}${text} | ${shot.scale}x |`);
      await context.close();
    }
  }
}
await browser.close();
writeFileSync(path.join(out, 'render-log.txt'), `${problems.length ? problems.join('\n') : 'no problems: no CSP violation, console error or foreign request; Atkinson Hyperlegible Next loaded on every render, and JetBrains Mono on every render whose text uses it'}\n`);
writeFileSync(path.join(out, 'renders.md'), ['| File | Page | Theme | Viewport | Scale |', '|---|---|---|---|---|', ...rows, ''].join('\n'));
console.log(`${rows.length} renders`);
if (problems.length > 0) {
  console.error(problems.join('\n'));
  process.exit(1);
}
