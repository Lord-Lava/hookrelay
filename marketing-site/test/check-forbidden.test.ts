// scripts/check-forbidden.ts: the forbidden list of plan A.3.2 over the built pages; registered
// claim sentences are exempt as a whole, so their honest negatives pass.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { forbiddenProblems } from '../scripts/check-forbidden.ts';

const claims = [{ id: 'at-least-once', text: 'Delivery is at least once: a delivery can arrive more than once, and X does not deliver exactly once.' }];

test('givenExactlyOnceInCopy_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<p>Delivered exactly once.</p>' }, claims).length, 1);
});

test('givenRegisteredNegativeClaim_whenChecked_thenPasses', () => {
  assert.deepEqual(forbiddenProblems({ '/a.html': `<p><span data-claim="at-least-once">${claims[0]!.text}</span></p>` }, claims), []);
});

test('givenExponentialInCopy_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<p>Retries with exponential backoff.</p>' }, claims).length, 1);
});

test('givenSlaOrPriceOrComplianceInCopy_whenChecked_thenEachFails', () => {
  for (const text of ['A 99.9 % SLA.', 'From $29 per month.', 'SOC 2 compliant.', 'Guaranteed delivery.', 'Now generally production-ready.', 'Install our SDK.',
    'Under 50 ms latency.', 'Hosted on Azure in Central India.', 'Fork it and contribute.', 'Endpoint health and failure alerts.', 'A free tier for small teams.', 'Ships 60 % faster.']) {
    assert.equal(forbiddenProblems({ '/a.html': `<p>${text}</p>` }, claims).length > 0, true, text);
  }
});

// MW-Q28's limits: no unlimited use, no lifetime or grandfathered offer, no payment details.
test('givenUnlimitedLifetimeOrPaymentWording_whenChecked_thenEachFails', () => {
  for (const text of ['Unlimited events during the beta.', 'Free for life.', 'Lifetime access for early teams.', 'Early teams are grandfathered in.',
    'Grandfathered pricing for the waitlist.', 'Add a credit card to join.', 'Payment details are required.', 'Enter your billing details.']) {
    assert.equal(forbiddenProblems({ '/a.html': `<p>${text}</p>` }, claims).length > 0, true, text);
  }
});

test('givenApprovedFreeBetaLine_whenChecked_thenPasses', () => {
  const html = '<p><span data-programme="access-line">Free during the private beta. Access by invitation.</span></p>';
  assert.deepEqual(forbiddenProblems({ '/a.html': html }, claims), []);
});

test('givenOrdinaryProductCopy_whenChecked_thenPasses', () => {
  assert.deepEqual(forbiddenProblems({ '/a.html': '<p>Retries follow a published schedule.</p><p>Security, described plainly.</p><p>each wait varies by up to ±50 %</p>' }, claims), []);
});

test('givenSvgDescThatIsExactlyAClaim_whenChecked_thenPasses', () => {
  assert.deepEqual(forbiddenProblems({ '/a.html': `<svg><desc>${claims[0]!.text}</desc></svg>` }, claims), []);
});

test('givenClaimInsideLongerUnmarkedText_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': `<svg><desc>${claims[0]!.text} Also exactly once.</desc></svg>` }, claims).length, 1);
});

test('givenForbiddenWordInSourcedListing_whenChecked_thenLeftToTheContractCheck', () => {
  const html = '<pre data-source="docs-site/samples/java/WebhookVerifier.java"><code>import java.time.Instant;</code></pre>';
  assert.deepEqual(forbiddenProblems({ '/a.html': html }, claims), []);
});

test('givenForbiddenWordInIllustrationOrInlineCode_whenChecked_thenFails', () => {
  assert.equal(forbiddenProblems({ '/a.html': '<pre data-illustrative="response-202"><code>delivered exactly once</code></pre>' }, claims).length, 1);
  assert.equal(forbiddenProblems({ '/a.html': '<p>See <code>guaranteed</code>.</p>' }, claims).length, 1);
});
