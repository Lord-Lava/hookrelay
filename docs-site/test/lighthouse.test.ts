// Unit tests of the Lighthouse budget (scripts/lib/lighthouse-budget.ts) and the runner's helpers
// (scripts/lighthouse.ts), with synthetic Lighthouse results. The real runs, including the
// over-budget fixture page that must fail, are scripts/lighthouse-in-container.sh in docs-site-e2e.
import assert from 'node:assert/strict';
import path from 'node:path';
import { describe, test } from 'node:test';
import { gzipSync } from 'node:zlib';
import { readFileSync } from 'node:fs';
import { BYTE_BUDGET, lighthouseProblems, type LighthouseResult } from '../scripts/lib/lighthouse-budget.ts';
import { auditSettings, auditWithRetries, compressedBodyBytes, LIGHTHOUSE_BLANK_PATH, lighthouseFlags, MAX_EXTRA_ATTEMPTS, skippedAudits,
  writeOverBudgetFixture } from '../scripts/lighthouse.ts';
import { tree } from './support.ts';

function result(change: (value: LighthouseResult) => void = () => {}): LighthouseResult {
  const value: LighthouseResult = {
    requestedUrl: 'http://127.0.0.1:1/',
    categories: { performance: { score: 0.99 }, accessibility: { score: 1 }, 'best-practices': { score: 1 }, seo: { score: 1 } },
    audits: {
      'network-requests': { details: { items: [
        { url: 'http://127.0.0.1:1/', transferSize: 20_000, resourceType: 'Document' },
        { url: 'http://127.0.0.1:1/_astro/a.js', transferSize: 30_000, resourceType: 'Script' },
        { url: 'http://127.0.0.1:1/pagefind/pagefind.js', transferSize: 500_000, resourceType: 'Script' },
      ] } },
    },
  };
  change(value);
  return value;
}

function items(value: LighthouseResult): { url: string; transferSize: number; resourceType: string }[] {
  return value.audits['network-requests']!.details!.items as { url: string; transferSize: number; resourceType: string }[];
}

describe('Lighthouse budget', () => {
  test('givenScoresAndBytesWithinTheBudget_whenJudged_thenNoProblems', () => {
    // Pagefind's on-demand index does not count against the first load
    assert.deepEqual(lighthouseProblems('/', result()), []);
  });

  test('givenPagefindPathOnAnotherOriginOrDeeperInTheUrl_whenJudged_thenItCounts', () => {
    // Given: only the audited origin's /pagefind/ prefix is the on-demand search index
    const elsewhere = result((value) => {
      items(value).push({ url: 'https://cdn.example.com/pagefind/pagefind-ui.js', transferSize: 30_000, resourceType: 'Script' });
      items(value).push({ url: 'http://127.0.0.1:1/_astro/pagefind/x.js', transferSize: 1_000, resourceType: 'Script' });
    });

    // When
    const problems = lighthouseProblems('/', elsewhere);

    // Then: 30000 + 30000 + 1000 bytes of script exceed the 40 KB budget
    assert.deepEqual(problems, [`lighthouse: /: 61000 bytes of JavaScript transferred, the budget is ${BYTE_BUDGET.scriptTransferBytes}`]);
  });

  test('givenPageOverTheBudget_whenJudged_thenEveryOverrunFails', () => {
    // Given: a slow page with heavy script, a font and a large image
    const heavy = result((value) => {
      value.categories.performance = { score: 0.7 };
      items(value).push({ url: 'http://127.0.0.1:1/_astro/b.js', transferSize: 120_000, resourceType: 'Script' },
        { url: 'http://127.0.0.1:1/f.woff2', transferSize: 10_000, resourceType: 'Font' },
        { url: 'http://127.0.0.1:1/i.png', transferSize: 210_000, resourceType: 'Image' });
    });

    // When
    const problems = lighthouseProblems('/x/', heavy);

    // Then
    assert.deepEqual(problems, [
      'lighthouse: /x/: performance score 70 is below 95',
      `lighthouse: /x/: 390000 bytes transferred on first load, the budget is ${BYTE_BUDGET.totalTransferBytes}`,
      `lighthouse: /x/: 150000 bytes of JavaScript transferred, the budget is ${BYTE_BUDGET.scriptTransferBytes}`,
      'lighthouse: /x/: 1 web fonts loaded, the budget is none',
      `lighthouse: /x/: the image http://127.0.0.1:1/i.png has 210000 bytes, the budget is ${BYTE_BUDGET.imageTransferBytes}`,
    ]);
  });

  test('givenMissingScoreOrRuntimeError_whenJudged_thenFails', () => {
    assert.deepEqual(lighthouseProblems('/', result((value) => delete value.categories.seo)), ['lighthouse: /: no seo score']);
    assert.match(lighthouseProblems('/', result((value) => {
      value.runtimeError = { code: 'NO_FCP', message: 'The page did not paint' };
    }))[0]!, /could not audit the page \(NO_FCP/);
  });

  test('givenCompressedScriptBodies_whenJudged_thenTheyCountInsteadOfTransferSizes', () => {
    // Given: transfer sizes that include headers above the budget, compressed bodies within it
    const value = result((entry) => {
      items(entry)[1]!.transferSize = 45_000;
    });

    // When / Then
    assert.equal(lighthouseProblems('/', value).length, 1);
    assert.deepEqual(lighthouseProblems('/', value, (url) => (url.endsWith('/a.js') ? 30_000 : null)), []);
  });
});

describe('Lighthouse runner', () => {
  test('givenNoindexOrIndexableBuild_whenAuditsSkipped_thenOnlyIsCrawlableForANoindexBuild', () => {
    // A preview, an archived copy and every release build before the launch are noindex by design
    assert.deepEqual(skippedAudits(false), ['is-crawlable']);
    assert.deepEqual(skippedAudits(true), []);
  });

  test('givenReleaseJsonOfEachKindOfBuild_whenAuditSettingsRead_thenTheSkippedAuditFollowsIndexableNotPreview', () => {
    // Given: a preview, a release before the launch, and a launched release (the run reads dist/release.json)
    const preview = { tag: null, preview: true, archive: false, indexable: false };
    const prelaunch = { tag: 'v0.3.3', preview: false, archive: false, indexable: false };
    const launched = { tag: 'v0.3.3', preview: false, archive: false, indexable: true };

    // Then
    assert.deepEqual(auditSettings(preview), { indexable: false, skippedAudits: ['is-crawlable'] });
    assert.deepEqual(auditSettings(prelaunch), { indexable: false, skippedAudits: ['is-crawlable'] });
    assert.deepEqual(auditSettings(launched), { indexable: true, skippedAudits: [] });
    assert.throws(() => auditSettings({ tag: null, preview: true }), /does not say whether the build is indexable/);
  });

  test('givenAuditedOrigin_whenLighthouseFlagsBuilt_thenTheBlankPageIsASameOriginDocument', () => {
    // Given: pages served with Cross-Origin-Opener-Policy: same-origin. From about:blank, the audited
    // navigation swaps browsing context group and renderer, whose navigationStart the trace can miss
    // (NO_NAVSTART); from a same-origin page under the same policy it stays in the traced renderer.
    const origin = 'http://127.0.0.1:4321';

    // When
    const flags = lighthouseFlags(origin, 9222, true);

    // Then
    assert.equal(flags.blankPage, `${origin}${LIGHTHOUSE_BLANK_PATH}`);
    assert.equal(new URL(flags.blankPage).origin, origin);
    assert.equal(flags.port, 9222);
    assert.deepEqual(flags.skipAudits, []);
    assert.deepEqual(lighthouseFlags(origin, 9222, false).skipAudits, ['is-crawlable']);
  });

  test('givenOverBudgetFixture_whenWritten_thenItsScriptIsOverTheCompressedBudget', () => {
    // Given
    const directory = path.join(tree({}), 'fixture');

    // When
    writeOverBudgetFixture(directory);

    // Then: a page Lighthouse must fail (scripts/lighthouse.ts --self-test runs it in CI)
    assert.ok(gzipSync(readFileSync(path.join(directory, 'heavy.js'))).length > BYTE_BUDGET.scriptTransferBytes);
    assert.match(readFileSync(path.join(directory, 'index.html'), 'utf8'), /<script src="\/heavy\.js">/);
  });

  test('givenUrlOutsideTheSiteOrDist_whenBodySizeMeasured_thenNull', () => {
    // Given
    const dist = tree({ 'a.js': 'x'.repeat(1000) });

    // When / Then
    assert.ok((compressedBodyBytes(dist, 'http://127.0.0.1:9', 'http://127.0.0.1:9/a.js') ?? 0) > 0);
    assert.equal(compressedBodyBytes(dist, 'http://127.0.0.1:9', 'http://127.0.0.1:9/%2E%2E/etc/passwd'), null);
    assert.equal(compressedBodyBytes(dist, 'http://127.0.0.1:9', 'https://cdn.example/a.js'), null);
  });

  // ==================== RUNTIME FAILURES ====================

  /** Runs that return the given outcomes in turn; an Error is thrown, a result returned. */
  function runs(outcomes: (LighthouseResult | Error | undefined)[]): { run: () => Promise<LighthouseResult | undefined>; calls: () => number } {
    let calls = 0;
    return {
      run: async () => {
        const outcome = outcomes[Math.min(calls, outcomes.length - 1)];
        calls += 1;
        if (outcome instanceof Error) throw outcome;
        return outcome;
      },
      calls: () => calls,
    };
  }

  const noNavstart = (): LighthouseResult => ({ runtimeError: { code: 'NO_NAVSTART', message: 'Something went wrong with recording the trace' },
    categories: {}, audits: {} });

  test('givenRuntimeErrorThenSuccess_whenAudited_thenRetriedOnceAndPasses', async () => {
    // Given: a trace-recording failure, then a good run
    const { run, calls } = runs([noNavstart(), result()]);
    const log: string[] = [];

    // When
    const { result: audited, attempts } = await auditWithRetries('/api/endpoints/delete-endpoint/', run, (line) => log.push(line));

    // Then: the retry is logged with the page and the code, and the page passes
    assert.equal(calls(), 2);
    assert.equal(attempts, 2);
    assert.deepEqual(lighthouseProblems('/api/endpoints/delete-endpoint/', audited), []);
    assert.equal(log.length, 1);
    assert.match(log[0]!, /^RETRY \/api\/endpoints\/delete-endpoint\/: attempt 1 of 3 .*\(NO_NAVSTART\)/);
  });

  test('givenThreeRuntimeErrors_whenAudited_thenFailsNamingThePageAndTheCode', async () => {
    // Given: every attempt fails at runtime (one throws, one returns no categories, one NO_NAVSTART)
    const { run, calls } = runs([Object.assign(new Error('Protocol timeout'), { code: 'PROTOCOL_TIMEOUT' }),
      { categories: {}, audits: {} }, noNavstart()]);
    const log: string[] = [];

    // When
    const { result: audited, attempts } = await auditWithRetries('/api/schemas/', run, (line) => log.push(line));

    // Then: no fourth attempt, two retries logged, and the page fails with its last code
    assert.equal(calls(), 1 + MAX_EXTRA_ATTEMPTS);
    assert.equal(attempts, 3);
    assert.deepEqual(log.map((line) => /\(([A-Z_]+)\)/.exec(line)?.[1]), ['PROTOCOL_TIMEOUT', 'NO_CATEGORIES']);
    assert.deepEqual(lighthouseProblems('/api/schemas/', audited),
      ['lighthouse: /api/schemas/: Lighthouse could not audit the page (NO_NAVSTART: Something went wrong with recording the trace)']);
  });

  test('givenNoResultOrANonErrorThrown_whenAudited_thenRetriedAsRuntimeFailures', async () => {
    // Given: a run that returns no result, then one that throws null, then a good run
    let calls = 0;
    const nothing: unknown = null;
    const run = async (): Promise<LighthouseResult | undefined> => {
      calls += 1;
      if (calls === 1) return undefined;
      if (calls === 2) throw nothing;
      return result();
    };
    const log: string[] = [];

    // When
    const { result: audited, attempts } = await auditWithRetries('/api/', run, (line) => log.push(line));

    // Then: both runtime failures are retried and logged with their codes, and the page passes
    assert.equal(attempts, 3);
    assert.deepEqual(log.map((line) => /\(([A-Z_]+)\)/.exec(line)?.[1]), ['NO_RESULT', 'LIGHTHOUSE_ERROR']);
    assert.deepEqual(lighthouseProblems('/api/', audited), []);
  });

  test('givenLowScore_whenAudited_thenNotRetriedAndFailsOnTheFirstMeasurement', async () => {
    // Given: a result with scores, one of them below the budget, then a run that would pass
    const low = result((value) => { value.categories.performance = { score: 0.6 }; });
    const { run, calls } = runs([low, result()]);
    const log: string[] = [];

    // When
    const { result: audited, attempts } = await auditWithRetries('/', run, (line) => log.push(line));

    // Then
    assert.equal(calls(), 1);
    assert.equal(attempts, 1);
    assert.deepEqual(log, []);
    assert.deepEqual(lighthouseProblems('/', audited), ['lighthouse: /: performance score 60 is below 95']);
  });
});
