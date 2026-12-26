// The Lighthouse verdict (scripts/lib/lighthouse-budget.ts): scores of plan PERF-1 and the lab
// metrics of PERF-2.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { lighthouseProblems, type LighthouseResult } from '../scripts/lib/lighthouse-budget.ts';

function result(scores: number, metrics: { lcp: number; cls: number; tbt: number; bytes: number }): LighthouseResult {
  return {
    categories: { performance: { score: scores }, accessibility: { score: scores }, 'best-practices': { score: scores }, seo: { score: scores } },
    audits: {
      'largest-contentful-paint': { numericValue: metrics.lcp },
      'cumulative-layout-shift': { numericValue: metrics.cls },
      'total-blocking-time': { numericValue: metrics.tbt },
      'total-byte-weight': { numericValue: metrics.bytes },
    },
  };
}

test('givenScoresAndMetricsWithinBudget_whenJudged_thenNoProblem', () => {
  assert.deepEqual(lighthouseProblems('/', result(0.99, { lcp: 1500, cls: 0.01, tbt: 20, bytes: 120_000 })), []);
});

test('givenLowScoreSlowLcpShiftAndHeavyPage_whenJudged_thenEachReported', () => {
  const problems = lighthouseProblems('/', result(0.9, { lcp: 2600, cls: 0.2, tbt: 400, bytes: 300_000 }));
  assert.equal(problems.length, 8);
});

test('givenRuntimeError_whenJudged_thenReportedAlone', () => {
  assert.deepEqual(lighthouseProblems('/', { runtimeError: { code: 'NO_FCP', message: 'x' }, categories: {}, audits: {} }),
    ['lighthouse /: could not audit the page (NO_FCP: x)']);
});
