// scripts/check-copy.ts: the built pages show no sentence outside the copy registry.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { copyProblems } from '../scripts/check-copy.ts';

const registry = ['Build your product. Not its webhook infrastructure.', 'Copy', 'Send an event', 'A 202 means that the event was committed.'];

test('givenOnlyRegisteredText_whenChecked_thenNoProblem', () => {
  const html = '<h1>Build your product. Not its webhook infrastructure.</h1><button aria-label="Copy: Send an event">Copy</button>'
    + '<p><span>A 202 means that the event was committed.</span></p>';
  assert.deepEqual(copyProblems({ '/index.html': html }, registry), []);
});

test('givenUnregisteredSentence_whenChecked_thenReportedWithItsPage', () => {
  const html = '<p>Delivered in under a second, guaranteed.</p>';
  assert.deepEqual(copyProblems({ '/index.html': html }, registry), ['/index.html: unregistered text "Delivered in under a second, guaranteed."']);
});

test('givenParaphraseOfRegisteredClaim_whenChecked_thenReported', () => {
  const problems = copyProblems({ '/a.html': '<p>A 202 means the event was committed.</p>' }, registry);
  assert.equal(problems.length, 1);
});

test('givenPunctuationOnlyFragment_whenChecked_thenIgnored', () => {
  assert.deepEqual(copyProblems({ '/a.html': '<p>Copy<span>: </span>—</p>' }, registry), []);
});
