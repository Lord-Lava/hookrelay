// Renders the built site for visual review (MW.2 Stage 1): every page at 1440 x 900, 1440 full page
// and 390 x 844, in the dark and the light theme, with fonts loaded. Run in the pinned Playwright
// image by scripts/render-in-container.sh, which serves dist/ first. Fails on a CSP violation, a
// console error or a request that leaves 127.0.0.1.
//
// Usage: node scripts/render.ts --out DIR [--base http://127.0.0.1:4322] [--pages /,/beta/]
import { mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { chromium } from 'playwright-core';

const { values } = parseArgs({
  options: {
    out: { type: 'string' },
    base: { type: 'string', default: 'http://127.0.0.1:4322' },
    pages: { type: 'string', default: '/' },
  },
});
if (values.out === undefined) throw new Error('--out is required');
const out = values.out;
mkdirSync(out, { recursive: true });

const shots = [
  { name: '1440x900', width: 1440, height: 900, fullPage: false, mobile: false },
  { name: '1440-full', width: 1440, height: 900, fullPage: true, mobile: false },
  { name: '390x844', width: 390, height: 844, fullPage: false, mobile: true },
  { name: '390-full', width: 390, height: 844, fullPage: true, mobile: true },
];
const themes = ['dark', 'light'] as const;
const problems: string[] = [];
const written: string[] = [];

const browser = await chromium.launch();
for (const page of values.pages.split(',')) {
  for (const theme of themes) {
    for (const shot of shots) {
      const context = await browser.newContext({
        viewport: { width: shot.width, height: shot.height },
        deviceScaleFactor: 2,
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
      await tab.evaluate(async () => { await document.fonts.ready; });
      const loaded = await tab.evaluate(() => [...document.fonts].filter((face) => face.status === 'loaded').map((face) => face.family));
      if (!loaded.some((family) => family.includes('Atkinson'))) problems.push(`${page} ${theme} ${shot.name}: Atkinson not loaded`);
      const slug = page === '/' ? 'home' : page.replace(/^\/|\/$/g, '').replace(/\//g, '-');
      const file = path.join(out, `${slug}-${theme}-${shot.name}.png`);
      await tab.screenshot({ path: file, fullPage: shot.fullPage });
      written.push(path.basename(file));
      await context.close();
    }
  }
}
await browser.close();
writeFileSync(path.join(out, 'render-log.txt'), `${[...written, '', ...(problems.length ? problems : ['no problems'])].join('\n')}\n`);
console.log(written.join('\n'));
if (problems.length > 0) {
  console.error(problems.join('\n'));
  process.exit(1);
}
