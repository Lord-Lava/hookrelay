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
// Each audit starts from a same-origin blank page, not from about:blank (lighthouseFlags). Every page
// of the site is served with Cross-Origin-Opener-Policy: same-origin (Section 9). Lighthouse first
// navigates its new page to its blankPage setting (about:blank by default), starts tracing, then
// navigates to the audited URL; from about:blank, that navigation enters a new browsing context group
// and commits in a new renderer process. Lighthouse anchors the trace on the main frame's
// navigationStart, which Blink emits in that new renderer, and Chromium's tracing session can miss the
// new renderer's first events: the result is then NO_NAVSTART ("Something went wrong with recording
// the trace over your page load"). This is the reproduction of Lighthouse issue #15382 (comment of
// 2026-11-27: the same page fails with NO_NAVSTART only when it sends COOP same-origin; maintainer's
// reply of 2026-12-09: a missing navigationStart after a COOP renderer swap is a Chromium tracing
// problem). It was the cause of the flakes of PR #104 and of run 49213776406. From a blank page on the
// audited origin under the same headers, the navigation stays in the browsing context group and the
// renderer that the trace already records. Lighthouse loads blankPage before it enables its network
// monitor and before tracing starts, so the blank page adds nothing to the measured load
// (lighthouse/core/gather/navigation-runner.js, _setup). The server answers LIGHTHOUSE_BLANK_PATH
// with an empty document and the site's _headers rules (scripts/serve.ts, blankPath).
//
// A run that still fails at runtime (a runtimeError, a result without categories, no result, or an
// error Lighthouse throws) is repeated on a fresh page at most twice, with each retry logged; a result
// with scores is judged on its first measurement, so a low score is never retried
// (auditWithRetries). A page whose every attempt fails at runtime fails with the page and the code.
//
// A build that is noindex by design skips Lighthouse's is-crawlable audit, and only such a build: an
// unreleased preview (Section 8.3), an archived copy, and every release build before the launch
// (src/launch.ts; DD.5 deploys noindex until DD.6, the reviewed rule of DD.2's note for DD.5). The
// build's release.json says which (`indexable`), so the audit and the served headers always agree;
// every other audit counts. Section 10 budgets compressed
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
import { builtTag, loadPublicSources, pagesInRelease } from './lib/sources.ts';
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

/**
 * The path of the blank page each audit starts from (see the header). Not a route of the site: the
 * runner's server answers it with an empty document under the site's own _headers rules.
 */
export const LIGHTHOUSE_BLANK_PATH = '/__lighthouse-blank__/';

/** The audits skipped for a build: is-crawlable for a build that is noindex by design (see the header). */
export function skippedAudits(indexable: boolean): string[] {
  return indexable ? [] : ['is-crawlable'];
}

/**
 * The Lighthouse flags of one audit on `origin` through the browser's debugging `port`: Section 10's
 * categories, the build's skipped audits, and a blank page on the audited origin (see the header).
 */
export interface AuditSettings {
  indexable: boolean;
  skippedAudits: string[];
}

/** What a run audits, from the build's release.json: its indexable flag decides the skipped audit, never its preview flag. */
export function auditSettings(release: Readonly<Record<string, unknown>>): AuditSettings {
  if (typeof release.indexable !== 'boolean') throw new Error('does not say whether the build is indexable; rebuild the site');
  return { indexable: release.indexable, skippedAudits: skippedAudits(release.indexable) };
}

export function lighthouseFlags(origin: string, port: number, indexable: boolean): {
  port: number; output: 'json'; logLevel: 'error'; onlyCategories: string[]; skipAudits: string[]; blankPage: string;
} {
  return { port, output: 'json', logLevel: 'error', onlyCategories: Object.keys(MINIMUM_SCORES),
    skipAudits: skippedAudits(indexable), blankPage: `${origin}${LIGHTHOUSE_BLANK_PATH}` };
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

/**
 * How many more times a page is audited when a run fails at runtime. The same-origin blank page removes
 * the cause of the NO_NAVSTART runs (see the header); this bound stays for the runtime errors that say
 * nothing about the page (a protocol timeout, a crashed renderer), unchanged at two. A result with
 * scores is judged as it is, on its first measurement: a low score is never retried.
 */
export const MAX_EXTRA_ATTEMPTS = 2;

/** One Lighthouse run of a page: its result, or undefined when Lighthouse returned none. May throw. */
export type LighthouseRun = () => Promise<LighthouseResult | undefined>;

/**
 * The runtime failure of one run as a result with a runtimeError (an error Lighthouse threw, no
 * result, or a result without any category), or null when the run produced a result to judge.
 */
export function runtimeFailure(outcome: { result?: LighthouseResult; error?: unknown }): LighthouseResult | null {
  const failed = (code: string, message: string): LighthouseResult => ({
    ...outcome.result, runtimeError: { code, message }, categories: outcome.result?.categories ?? {}, audits: outcome.result?.audits ?? {},
  });
  if ('error' in outcome) {
    // Anything may be thrown, null and strings included; only an object can carry a code and a message.
    const error = typeof outcome.error === 'object' && outcome.error !== null
      ? outcome.error as { code?: unknown; message?: unknown } : {};
    return failed(typeof error.code === 'string' ? error.code : 'LIGHTHOUSE_ERROR',
      typeof error.message === 'string' ? error.message : String(outcome.error));
  }
  if (outcome.result === undefined) return failed('NO_RESULT', 'Lighthouse returned no result');
  if (outcome.result.runtimeError) return outcome.result;
  if (Object.keys(outcome.result.categories ?? {}).length === 0) return failed('NO_CATEGORIES', 'the result has no category');
  return null;
}

/**
 * Audits one page, again on a fresh page (each Lighthouse run opens its own Chrome target) when a run
 * fails at runtime, at most MAX_EXTRA_ATTEMPTS more times, logging each retry with the page and the
 * error code. Returns the first result that has scores, or the last runtime failure.
 */
export async function auditWithRetries(route: string, run: LighthouseRun,
  log: (line: string) => void = (line) => console.log(line)): Promise<{ result: LighthouseResult; attempts: number }> {
  let failure: LighthouseResult | null = null;
  for (let attempt = 1; attempt <= 1 + MAX_EXTRA_ATTEMPTS; attempt += 1) {
    let outcome: { result?: LighthouseResult; error?: unknown };
    try {
      outcome = { result: await run() };
    } catch (error) {
      outcome = { error };
    }
    failure = runtimeFailure(outcome);
    if (failure === null) return { result: outcome.result!, attempts: attempt };
    const code = failure.runtimeError!.code;
    if (attempt <= MAX_EXTRA_ATTEMPTS) {
      log(`RETRY ${route}: attempt ${attempt} of ${1 + MAX_EXTRA_ATTEMPTS} could not audit the page (${code}); auditing it again on a fresh page`);
    }
  }
  return { result: failure!, attempts: 1 + MAX_EXTRA_ATTEMPTS };
}

async function audit(dist: string, routes: string[], indexable: boolean): Promise<{ problems: string[]; summary: object[] }> {
  if (readRegularFile(path.join(dist, LIGHTHOUSE_BLANK_PATH, 'index.html')) !== null) {
    throw new Error(`lighthouse: ${LIGHTHOUSE_BLANK_PATH} is a route of the build; the runner's blank page would hide it`);
  }
  const server = serve(dist, 0, { blankPath: LIGHTHOUSE_BLANK_PATH });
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
      // Each run connects to the browser and opens a new page of its own (Lighthouse's Node API).
      const { result, attempts } = await auditWithRetries(route, async () => (await lighthouse(`${origin}${route}`,
        lighthouseFlags(origin, debuggingPort, indexable)))?.lhr as unknown as LighthouseResult | undefined);
      const pageProblems = lighthouseProblems(route, result, (url) => compressedBodyBytes(dist, origin, url));
      problems.push(...pageProblems);
      const name = route === '/' ? 'index' : route.replace(/^\/|\/$/g, '').replace(/[/.]/g, '_');
      writeFileSync(path.join(OUT, `${name}.json`), JSON.stringify(result, null, 2) + '\n');
      const scores = Object.fromEntries(Object.keys(MINIMUM_SCORES).map((category) => [category, result.categories[category]?.score ?? null]));
      summary.push({ route, scores, attempts, problems: pageProblems });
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
    const { problems } = await audit(fixture, ['/'], true);
    for (const problem of problems) console.log(`expected: ${problem}`);
    const caught = problems.some((problem) => /performance score/.test(problem))
      && problems.some((problem) => /bytes of JavaScript/.test(problem));
    return report('lighthouse self-test', caught ? [] : ['lighthouse self-test: the over-budget page passed the budget']);
  }
  const release = readRegularFile(path.join(values.dist, 'release.json'));
  if (release === null) {
    return report('lighthouse', [`lighthouse: ${values.dist} has no release.json; build the site first`]);
  }
  const releaseFile = JSON.parse(release.toString('utf8')) as Record<string, unknown>;
  let settings: AuditSettings;
  try {
    settings = auditSettings(releaseFile);
  } catch (error) {
    return report('lighthouse', [`lighthouse: ${values.dist}/release.json ${(error as Error).message}`]);
  }
  const sources = loadPublicSources();
  // The pages of the build's release only (their since and until, Section 8.3).
  const routes = [...pagesInRelease(sources, builtTag(values.dist)).map((page) => page.route), ...sources.generatedRoutes];
  const { problems, summary } = await audit(path.resolve(values.dist), routes, settings.indexable);
  writeFileSync(path.join(OUT, 'summary.json'), JSON.stringify({ preview: releaseFile.preview, ...settings, pages: summary }, null, 2) + '\n');
  return report('lighthouse', problems);
}

if (import.meta.main) {
  process.exitCode = await main();
}
