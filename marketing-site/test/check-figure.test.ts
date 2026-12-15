// The Figure 1 gate (review M3): the built drawing, mark by mark, against the engine's run of S1.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { expectedMarks, figureProblems } from '../scripts/check-figure.ts';
import { simulate } from '../src/sim/engine.ts';
import { heroScenario, heroSeed } from '../src/sim/scenarios.ts';

const run = simulate({ seed: heroSeed, scenario: heroScenario });
const glyph = (kind: string) => `<g class="glyph glyph--${kind}" transform="translate(0 0)"><circle r="8" /></g>`;
const mark = (key: string, kind: string, cycle?: number, code?: string) =>
  `<g data-k="${key}"${cycle === undefined ? '' : ` data-cycle="${cycle}"`}>${glyph(kind)}${code === undefined ? '<text>x</text>' : `<text class="t-code detail" x="1">${code}</text>`}</g>`;

/** A composition shaped like the built one (both use the same keys and glyph classes). */
function svg(name: string, override: Record<string, string> = {}): string {
  const parts: Record<string, string> = {
    'a-1': mark('a-1', 'delivered', 0, '200'), 'a-pill': mark('a-pill', 'delivered'),
    'b-1': mark('b-1', 'retry', 0, '503'), 'b-2': mark('b-2', 'retry', 0, 'timeout'), 'b-3': mark('b-3', 'delivered', 0, '200'), 'b-pill': mark('b-pill', 'delivered'),
    'c-1': mark('c-1', 'dead', 0, '410'), 'c-pill': mark('c-pill', 'dead'),
    'c-replay': `<g data-k="c-replay">${glyph('replay')}<g class="step" data-k="step-6"><circle r="8.5" /></g><text>you replay</text></g>`,
    'c-2': mark('c-2', 'delivered', 1, '200'), 'c-final': mark('c-final', 'delivered'),
    ...override,
  };
  return `<svg class="fig fig--${name}" viewBox="0 0 10 10">${Object.values(parts).join('')}</svg>`;
}

const page = (wide: string, narrow: string) => `<html><body>${wide}${narrow}</body></html>`;

test('givenTheRunOfS1_whenReadAsMarks_thenTheLanesOfFigureOne', () => {
  const marks = expectedMarks(run);
  assert.deepEqual(marks.A, { marks: ['0:delivered'], ends: ['0:delivered'], codes: ['200'] });
  assert.deepEqual(marks.B, { marks: ['0:retry', '0:retry', '0:delivered'], ends: ['0:delivered'], codes: ['503', 'timeout', '200'] });
  assert.deepEqual(marks.C, { marks: ['0:dead', 'replay', '1:delivered'], ends: ['0:dead', '1:delivered'], codes: ['410', '200'] });
});

test('givenDrawingThatMatchesTheRun_whenChecked_thenNoProblem', () => {
  assert.deepEqual(figureProblems(page(svg('wide'), svg('narrow')), run), []);
});

test('givenDeadMarkOnTheReplayBranch_whenChecked_thenFails', () => {
  const replayWithCross = `<g data-k="c-replay">${glyph('dead')}<text>you replay</text></g>`;
  const problems = figureProblems(page(svg('wide', { 'c-replay': replayWithCross }), svg('narrow')), run);
  assert.equal(problems.length, 1);
  assert.match(problems[0]!, /wide, endpoint C/);
});

test('givenDeliveredMarkSwappedForAClock_whenChecked_thenFails', () => {
  const problems = figureProblems(page(svg('wide'), svg('narrow', { 'b-3': mark('b-3', 'retry', 0, '200') })), run);
  assert.match(problems.join(), /narrow, endpoint B/);
});

test('givenReplayAttemptDrawnInCycleZero_whenChecked_thenFails', () => {
  assert.equal(figureProblems(page(svg('wide', { 'c-2': mark('c-2', 'delivered', 0, '200') }), svg('narrow')), run).length, 1);
});

test('givenStrayGlyphOutsideEveryMark_whenChecked_thenFails', () => {
  // Re-review N3: a standalone cross on C's replay branch.
  const problems = figureProblems(page(svg('wide', { stray: glyph('dead') }), svg('narrow')), run);
  assert.deepEqual(problems, ['Figure 1 wide: 1 status glyph(s) outside every endpoint mark and pill']);
});

test('givenWrongStatusCodeLabel_whenChecked_thenFails', () => {
  const problems = figureProblems(page(svg('wide'), svg('narrow', { 'c-2': mark('c-2', 'delivered', 1, '410') })), run);
  assert.match(problems.join(), /narrow, endpoint C: draws codes "410 410"/);
});

test('givenMissingPillOrComposition_whenChecked_thenFails', () => {
  assert.equal(figureProblems(page(svg('wide', { 'c-final': '' }), svg('narrow')), run).length, 1);
  assert.match(figureProblems(page(svg('wide'), ''), run).join(), /narrow: not found/);
});
