// scripts/check-forbidden.ts: the forbidden list of plan A.3.2 over the built pages; registered
// claim sentences are exempt as a whole, so their honest negatives pass.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { forbiddenProblems } from '../scripts/check-forbidden.ts';

const claims = ['Delivery is at least once: a delivery can arrive more than once, and X does not deliver exactly once.'];

test('givenExactlyOnceInCopy_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<p>Delivered exactly once.</p>' }, claims).length, 1);
});

test('givenRegisteredNegativeClaim_whenChecked_thenPasses', () => {
  assert.deepEqual(forbiddenProblems({ '/a.html': `<p><span data-claim="at-least-once">${claims[0]}</span></p>` }, claims), []);
});

test('givenExponentialInCopy_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<p>Retries with exponential backoff.</p>' }, claims).length, 1);
});

test('givenSlaOrPriceOrComplianceInCopy_whenChecked_thenEachFails', () => {
  for (const text of ['A 99.9 % SLA.', 'From $29 per month.', 'SOC 2 compliant.', 'Guaranteed delivery.', 'Now generally production-ready.', 'Install our SDK.']) {
    assert.equal(forbiddenProblems({ '/a.html': `<p>${text}</p>` }, claims).length > 0, true, text);
  }
});

test('givenOrdinaryProductCopy_whenChecked_thenPasses', () => {
  assert.deepEqual(forbiddenProblems({ '/a.html': '<p>Retries follow a published schedule.</p><p>Security, described plainly.</p>' }, claims), []);
});
