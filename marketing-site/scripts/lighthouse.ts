// Lighthouse over every built page (plan PERF-1, PERF-2), in the pinned Playwright image
// (scripts/lighthouse-in-container.sh): the build is served by scripts/serve.ts with dist/_headers
// and gzip, and audited with Lighthouse's default (mobile) configuration in the image's Chromium,
// which playwright-core launches with a local debugging port; nothing is downloaded or uploaded.
// The is-crawlable audit is skipped because every page is noindex until the name is final (plan
// MW-D22); every other audit counts. A run that fails at runtime is repeated at most twice.
// The pages with motion (DESKTOP_ROUTES) are audited a second time with Lighthouse's desktop
// configuration, where Figure 1 is in view at load and plays during the measurement (MW.3).
//
// Usage: node scripts/lighthouse.ts [--self-test]
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { createServer as createNetServer } from 'node:net';
import path from 'node:path';
import { parseArgs } from 'node:util';
import lighthouse, { type Config } from 'lighthouse';
import desktopConfig from 'lighthouse/core/config/desktop-config.js';
import { chromium } from 'playwright-core';
import { lighthouseProblems, MINIMUM_SCORES, type LighthouseResult } from './lib/lighthouse-budget.ts';
import { serve } from './serve.ts';

const SITE = path.resolve(import.meta.dirname, '..');
const OUT = path.join(SITE, 'build', 'lighthouse');
export const ROUTES = ['/', '/how-it-works/', '/playground/', '/security/', '/early-access/', '/design-partners/', '/faq/', '/privacy/', '/terms/', '/404.html',
  '/waitlist/check-email/', '/confirm/', '/manage/'];
export const DESKTOP_ROUTES = ['/', '/how-it-works/', '/playground/'];

async function freePort(): Promise<number> {
  const server = createNetServer();
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const address = server.address();
  await new Promise<void>((resolve) => server.close(() => resolve()));
  if (address === null || typeof address === 'string') throw new Error('no free port');
  return address.port;
}

function overBudgetFixture(directory: string): void {
  rmSync(directory, { recursive: true, force: true });
  mkdirSync(directory, { recursive: true });
  writeFileSync(path.join(directory, '_headers'), '/*\n  X-Content-Type-Options: nosniff\n');
  writeFileSync(path.join(directory, 'index.html'), '<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Over budget</title>'
    + '<meta name="viewport" content="width=device-width, initial-scale=1"><meta name="description" content="Over budget."></head>'
    + '<body><main><h1>Over budget</h1><p id="out">x</p></main><script src="/heavy.js"></script></body></html>\n');
  writeFileSync(path.join(directory, 'heavy.js'), `const filler = '${'x'.repeat(10)}${Array.from({ length: 30000 }, (_, i) => (i * 7919).toString(36)).join('')}';\n`
    + 'const end = Date.now() + 2000; let n = 0; while (Date.now() < end) { n += 1; }\ndocument.getElementById("out").textContent = String(n + filler.length);\n');
}

async function audit(dist: string, routes: readonly string[], config?: Config, suffix = ''): Promise<{ problems: string[]; summary: object[] }> {
  const server = serve(dist, 0);
  await new Promise<void>((resolve) => (server.listening ? resolve() : server.once('listening', () => resolve())));
  const address = server.address();
  if (address === null || typeof address === 'string') throw new Error('the local server has no port');
  const origin = `http://127.0.0.1:${address.port}`;
  const port = await freePort();
  const browser = await chromium.launch({ channel: 'chromium', args: [`--remote-debugging-port=${port}`] });
  const problems: string[] = [];
  const summary: object[] = [];
  try {
    for (const route of routes) {
      let result: LighthouseResult | undefined;
      for (let attempt = 1; attempt <= 3; attempt += 1) {
        try {
          result = (await lighthouse(`${origin}${route}`, { port, output: 'json', logLevel: 'error',
            onlyCategories: Object.keys(MINIMUM_SCORES), skipAudits: ['is-crawlable'] }, config))?.lhr as unknown as LighthouseResult;
        } catch (error) {
          result = { runtimeError: { code: 'LIGHTHOUSE_ERROR', message: String(error) }, categories: {}, audits: {} };
        }
        if (!result?.runtimeError) break;
        console.log(`RETRY ${route}: attempt ${attempt} failed (${result.runtimeError.code})`);
      }
      const verdict = lighthouseProblems(`${route}${suffix}`, result!);
      problems.push(...verdict);
      const name = route === '/' ? 'index' : route.replace(/^\/|\/$/g, '').replace(/\//g, '_');
      writeFileSync(path.join(OUT, `${name}${suffix}.json`), `${JSON.stringify(result, null, 2)}\n`);
      const scores = Object.fromEntries(Object.keys(MINIMUM_SCORES).map((category) => [category, result!.categories[category]?.score ?? null]));
      const metrics = Object.fromEntries(['largest-contentful-paint', 'cumulative-layout-shift', 'total-blocking-time', 'total-byte-weight']
        .map((key) => [key, result!.audits[key]?.numericValue ?? null]));
      summary.push({ route: `${route}${suffix}`, scores, metrics, problems: verdict });
      console.log(`${verdict.length === 0 ? 'PASS' : 'FAIL'} ${route}${suffix} ${JSON.stringify(scores)} ${JSON.stringify(metrics)}`);
    }
  } finally {
    await browser.close();
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
  return { problems, summary };
}

async function main(): Promise<number> {
  const { values } = parseArgs({ options: { 'self-test': { type: 'boolean', default: false } } });
  mkdirSync(OUT, { recursive: true });
  if (values['self-test']) {
    const fixture = path.join(SITE, 'build', 'lighthouse-fixture');
    overBudgetFixture(fixture);
    const { problems } = await audit(fixture, ['/']);
    for (const problem of problems) console.log(`expected: ${problem}`);
    const caught = problems.some((problem) => /performance score|total-blocking-time/.test(problem));
    console.log(caught ? 'lighthouse self-test: the over-budget page failed, as it must' : 'lighthouse self-test: the over-budget page passed');
    return caught ? 0 : 1;
  }
  const mobile = await audit(path.join(SITE, 'dist'), ROUTES);
  const desktop = await audit(path.join(SITE, 'dist'), DESKTOP_ROUTES, desktopConfig, '-desktop');
  const problems = [...mobile.problems, ...desktop.problems];
  const summary = [...mobile.summary, ...desktop.summary];
  writeFileSync(path.join(OUT, 'summary.json'), `${JSON.stringify({ skippedAudits: ['is-crawlable'], pages: summary }, null, 2)}\n`);
  if (problems.length > 0) console.error(problems.join('\n'));
  return problems.length === 0 ? 0 : 1;
}

if (import.meta.main) process.exitCode = await main();
