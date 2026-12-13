// Lighthouse over every built page (docs/DEVELOPER_DOCS_PLAN.md Sections 8.2 and 10; D-DD15 as
// amended on 2026-12-12), in the docs-site-e2e job.
//
// Usage (from docs-site/, in the pinned Playwright image: scripts/lighthouse-in-container.sh):
//   node scripts/lighthouse.ts                 every route of public-sources.json
//   node scripts/lighthouse.ts --self-test     an over-budget fixture page, which must fail
//
// The built site is served by scripts/serve.ts with its generated _headers (and gzip, as the host
// compresses), and audited with Lighthouse's default (mobile) configuration in the Chromium of the
// pinned Playwright image, which playwright-core launches with a local debugging port: Lighthouse
// downloads no browser and the container has no network. Each page must reach the scores and stay
// within the byte budget of scripts/lib/lighthouse-budget.ts. Results are written to
// build/lighthouse/ (one JSON result per page and a summary) and never uploaded: this runner uses
// Lighthouse's Node API, which has no upload, and no Lighthouse CI server or public storage exists.
//
// An unreleased preview is noindex by design (Section 8.3), so Lighthouse's is-crawlable audit is
// skipped for a preview build only; every other audit counts. Section 10 budgets compressed
// JavaScript, so the JavaScript bytes are each script's gzip-compressed body (what the server sends);
// Lighthouse's own transfer sizes also count each response's HTTP/1.1 headers, the 1.9 KB policy
// header included, which HTTP/2 compresses on the host. The total transfer budget uses Lighthouse's
// transfer sizes, headers included.
import { randomBytes } from 'node:crypto';
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { createServer, type Server } from 'node:net';
import { gzipSync } from 'node:zlib';
import path from 'node:path';
import { parseArgs } from 'node:util';
import lighthouse from 'lighthouse';
import { chromium } from 'playwright-core';
import { lighthouseProblems, MINIMUM_SCORES, type LighthouseResult } from './lib/lighthouse-budget.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { loadPublicSources } from './lib/sources.ts';
import { serve } from './serve.ts';

const OUT = path.join(SITE_ROOT, 'build', 'lighthouse');

/** A free local TCP port. */
async function freePort(): Promise<number> {
  const server: Server = createServer();
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const address = server.address();
  await new Promise<void>((resolve) => server.close(() => resolve()));
  if (address === null || typeof address === 'string') throw new Error('lighthouse: no free port');
  return address.port;
}

/** The audits skipped for a build: is-crawlable for a preview (see the header). */
export function skippedAudits(preview: boolean): string[] {
  return preview ? ['is-crawlable'] : [];
}

/**
 * An over-budget page for the self-test, written to a throwaway directory: 300 KB of script that
 * also blocks the main thread for two seconds.
 */
export function writeOverBudgetFixture(directory: string): void {
  rmSync(directory, { recursive: true, force: true });
  mkdirSync(directory, { recursive: true });
  writeFileSync(path.join(directory, '_headers'), '/*\n  X-Content-Type-Options: nosniff\n');
  writeFileSync(path.join(directory, '404.html'), '<!doctype html><html lang="en"><head><title>Not found</title></head><body></body></html>\n');
  writeFileSync(path.join(directory, 'robots.txt'), 'User-agent: *\nAllow: /\n');
  writeFileSync(path.join(directory, 'index.html'), '<!doctype html><html lang="en"><head><meta charset="utf-8">'
    + '<meta name="viewport" content="width=device-width, initial-scale=1"><title>Over budget</title>'
    + '<meta name="description" content="A page over the performance budget."></head>'
    + '<body><main><h1>Over budget</h1><p id="out">Loading</p></main><script src="/heavy.js"></script></body></html>\n');
  // Random bytes in base64 compress badly, so the transferred size stays above the budget.
  const filler = randomBytes(225_000).toString('base64');
  writeFileSync(path.join(directory, 'heavy.js'), `const filler = '${filler}';\n`
    + 'const end = Date.now() + 2000; let spins = 0; while (Date.now() < end) { spins += 1; }\n'
    + "document.getElementById('out').textContent = String(spins + filler.length);\n");
}

/** The gzip-compressed size of the file a same-origin URL names under dist/, or null for another URL. */
export function compressedBodyBytes(dist: string, origin: string, url: string): number | null {
  if (!url.startsWith(`${origin}/`)) return null;
  const file = path.join(dist, decodeURIComponent(new URL(url).pathname));
  if (path.relative(dist, file).startsWith('..')) return null;
  const content = readRegularFile(file);
  return content === null ? null : gzipSync(content).length;
}

async function audit(dist: string, routes: string[], preview: boolean): Promise<{ problems: string[]; summary: object[] }> {
  const server = serve(dist, 0);
  await new Promise<void>((resolve) => (server.listening ? resolve() : server.once('listening', () => resolve())));
  const address = server.address();
  if (address === null || typeof address === 'string') throw new Error('lighthouse: the local server has no port');
  const origin = `http://127.0.0.1:${address.port}`;
  const debuggingPort = await freePort();
  // channel 'chromium': the image's full Chromium in its new headless mode (Lighthouse's supported mode).
  const browser = await chromium.launch({ channel: 'chromium', args: [`--remote-debugging-port=${debuggingPort}`] });
  const problems: string[] = [];
  const summary: object[] = [];
  try {
    for (const route of routes) {
      const runner = await lighthouse(`${origin}${route}`, {
        port: debuggingPort, output: 'json', logLevel: 'error',
        onlyCategories: Object.keys(MINIMUM_SCORES), skipAudits: skippedAudits(preview),
      });
      if (runner === undefined) {
        problems.push(`lighthouse: ${route}: no result`);
        continue;
      }
      const result = runner.lhr as unknown as LighthouseResult;
      const pageProblems = lighthouseProblems(route, result, (url) => compressedBodyBytes(dist, origin, url));
      problems.push(...pageProblems);
      const name = route === '/' ? 'index' : route.replace(/^\/|\/$/g, '').replace(/[/.]/g, '_');
      writeFileSync(path.join(OUT, `${name}.json`), JSON.stringify(runner.lhr, null, 2) + '\n');
      const scores = Object.fromEntries(Object.keys(MINIMUM_SCORES).map((category) => [category, result.categories[category]?.score ?? null]));
      summary.push({ route, scores, problems: pageProblems });
      console.log(`${pageProblems.length === 0 ? 'PASS' : 'FAIL'} ${route} ${JSON.stringify(scores)}`);
    }
  } finally {
    await browser.close();
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
  return { problems, summary };
}

export async function main(argv: string[] = process.argv.slice(2)): Promise<number> {
  const { values } = parseArgs({ args: argv, options: {
    dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') },
    'self-test': { type: 'boolean', default: false },
  } });
  mkdirSync(OUT, { recursive: true });
  if (values['self-test']) {
    const fixture = path.join(SITE_ROOT, 'build', 'lighthouse-fixture');
    writeOverBudgetFixture(fixture);
    const { problems } = await audit(fixture, ['/'], false);
    for (const problem of problems) console.log(`expected: ${problem}`);
    const caught = problems.some((problem) => /performance score/.test(problem))
      && problems.some((problem) => /bytes of JavaScript/.test(problem));
    return report('lighthouse self-test', caught ? [] : ['lighthouse self-test: the over-budget page passed the budget']);
  }
  const release = readRegularFile(path.join(values.dist, 'release.json'));
  if (release === null) {
    return report('lighthouse', [`lighthouse: ${values.dist} has no release.json; build the site first`]);
  }
  const preview = (JSON.parse(release.toString('utf8')) as { preview: boolean }).preview;
  const sources = loadPublicSources();
  const routes = [...sources.pages.map((page) => page.route), ...sources.generatedRoutes];
  const { problems, summary } = await audit(path.resolve(values.dist), routes, preview);
  writeFileSync(path.join(OUT, 'summary.json'), JSON.stringify({ preview, skippedAudits: skippedAudits(preview), pages: summary }, null, 2) + '\n');
  return report('lighthouse', problems);
}

if (import.meta.main) {
  process.exitCode = await main();
}
