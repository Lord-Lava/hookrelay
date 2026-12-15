// Regression tests for the independent review's gate findings R1, R2 and R4 (2026-12-15): text split
// across inline elements, truncated claims, unchecked code, attributes, meta, CSS content and
// programme wording outside ProgrammeText must all fail.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { copyProblems } from '../scripts/check-copy.ts';
import { forbiddenProblems } from '../scripts/check-forbidden.ts';
import { programmeProblems } from '../scripts/check-programme.ts';
import { codeProblems } from '../scripts/check-code.ts';
import type { Statement } from '../src/content/programme.ts';

const claim = { id: 'at-least-once', text: 'Delivery is at least once: a delivery can arrive more than once, and X does not deliver exactly once.' };
const durable = { id: 'accepted-is-durable', text: 'A 202 means that the event and its intent to publish it were committed durably, in one transaction; it does not mean that any endpoint has been called yet.' };
const claims = [claim, durable];
const statement: Statement = { id: 'access-line', sentence: 'Private beta · Access by invitation only.', kind: 'access', decision: 'D', decided: '2026-12-15', reviewBy: '2027-03-15' };
const partners: Statement = { id: 'partners-ask-traffic', sentence: 'We ask you to send real but non-critical traffic.', kind: 'design-partner-terms', decision: 'D', decided: '2026-12-15', reviewBy: '2027-03-15' };
const registry = [claim.text, durable.text, statement.sentence, partners.sentence, 'Copy', 'Send an event', 'Retries follow a published schedule.'];

const page = (html: string): Record<string, string> => ({ '/x.html': html });

test('givenForbiddenPromiseSplitAcrossInlineElements_whenChecked_thenCopyAndForbiddenFail', () => {
  const html = '<p>We <em>deliver exactly once</em>.</p>';
  assert.equal(copyProblems(page(html), registry).length, 1);
  assert.equal(forbiddenProblems(page(html), claims).length > 0, true);
});

test('givenClaimWithItsQualificationCutOff_whenChecked_thenCopyFails', () => {
  const html = '<p><span data-claim="accepted-is-durable">A 202 means that the event and its intent to publish it were committed durably, in one transaction</span></p>';
  assert.equal(copyProblems(page(html), registry).length, 1);
});

test('givenFullClaimInItsSpan_whenChecked_thenAllGatesPass', () => {
  const html = `<p><span data-claim="at-least-once">${claim.text}</span></p>`;
  assert.deepEqual([copyProblems(page(html), registry), forbiddenProblems(page(html), claims)], [[], []]);
});

test('givenForbiddenTextInAWrongClaimSpan_whenChecked_thenForbiddenFails', () => {
  assert.equal(forbiddenProblems(page('<p><span data-claim="at-least-once">Guaranteed delivery in real time.</span></p>'), claims).length > 0, true);
});

test('givenRegisteredStringsJoinedInOneBlock_whenChecked_thenCopyPasses', () => {
  assert.deepEqual(copyProblems(page('<button aria-label="Copy: Send an event">Copy</button><p>Retries follow a published schedule. Copy</p>'), registry), []);
});

test('givenForbiddenTextInAttributeMetaOrNoscript_whenChecked_thenEachFails', () => {
  for (const html of ['<button aria-description="Free during the beta, SLA included">x</button>',
    '<meta property="og:description" content="Guaranteed exactly-once delivery, SOC 2 certified">',
    '<noscript>Guaranteed delivery</noscript>']) {
    assert.equal(copyProblems(page(html), registry).length > 0, true, html);
    assert.equal(forbiddenProblems(page(html), claims).length > 0, true, html);
  }
});

test('givenProgrammeSentenceOutsideProgrammeText_whenChecked_thenFails', () => {
  assert.equal(programmeProblems(page(`<p>${statement.sentence}</p>`), [statement], claims, {}).length, 1);
  assert.equal(programmeProblems(page(`<p>${partners.sentence}</p>`), [partners], claims, {}).length, 1);
});

test('givenProgrammeSentenceInAllowlistedTitle_whenChecked_thenPasses', () => {
  const html = `<title>${statement.sentence} | X</title>`;
  assert.deepEqual(programmeProblems(page(html), [statement], claims, { '/x.html': ['access-line'] }), []);
});

test('givenWaitlistOrPartnerSentenceOutsideProgrammeText_whenChecked_thenFails', () => {
  for (const html of ['<p>Join the waitlist today, no strings attached.</p>', '<p>Design partners give us 2 hours a month of their time.</p>']) {
    assert.equal(programmeProblems(page(html), [statement], claims, {}).length > 0, true, html);
  }
});

test('givenShortLabelNamingThePartnerProgramme_whenChecked_thenPasses', () => {
  assert.deepEqual(programmeProblems(page('<h1>Design partners</h1><h2>Waitlist</h2>'), [statement], claims, {}), []);
});

test('givenCodeNotFromTheContract_whenChecked_thenFails', () => {
  const files = { 'docs-site/samples/curl/x.sh': 'curl \\\n  --data x\n' };
  assert.equal(codeProblems(page('<p>Delivery is <code>exactly-once, SLA 99.99%</code></p>'), files, {}).length, 1);
  assert.equal(codeProblems(page('<pre data-source="docs-site/samples/curl/x.sh"><code><span>curl --edited</span></code></pre>'), files, {}).length, 1);
  assert.equal(codeProblems(page('<pre><code>anything</code></pre>'), files, {}).length, 1);
});

test('givenCodeFromTheContractOrAnAllowlistedIllustration_whenChecked_thenPasses', () => {
  const files = { 'docs-site/samples/curl/x.sh': '#!/bin/sh\ncurl \\\n  --data x\n', 'docs/receiving-webhooks.md': 'secret `whsec_ABC=`' };
  const html = '<pre data-source="docs-site/samples/curl/x.sh"><code><span class="line"><span>curl \\</span></span><span class="line"><span>  --data x</span></span></code></pre>'
    + '<p><code>whsec_ABC=</code></p><pre data-illustrative="response-202"><code>HTTP 202 Accepted</code></pre>';
  assert.deepEqual(codeProblems(page(html), files, { 'response-202': ['HTTP 202 Accepted'] }), []);
});

// Re-review findings N1 to N4 and N7 (2026-12-15).
const sourced = { 'docs-site/samples/curl/x.sh': 'curl \\\n  --data x\n', 'docs/receiving-webhooks.md': 'secret `whsec_ABC=` header webhook-id' };
const realLine = '<span class="line"><span>curl \\</span></span>';

test('givenTextBesideTheLinesOfASourcedListing_whenChecked_thenFails', () => {
  const html = `<pre data-source="docs-site/samples/curl/x.sh"><code>${realLine}We deliver exactly once</code></pre>`;
  assert.equal(codeProblems(page(html), sourced, {}).length, 1);
});

test('givenTextAttributeInsideCode_whenChecked_thenCopyAndForbiddenGatesSeeIt', () => {
  const html = `<pre data-source="docs-site/samples/curl/x.sh"><code><span class="line" title="Deliveries are guaranteed forever"><span>curl \\</span></span></code></pre>`;
  assert.equal(forbiddenProblems(page(html), claims).length > 0, true);
  assert.equal(copyProblems(page(html), registry).length, 1);
});

test('givenIllustrationWithOtherContent_whenChecked_thenFails', () => {
  const html = '<pre data-illustrative="response-202"><code><span class="line">HTTP 200 OK</span></code></pre>';
  assert.equal(codeProblems(page(html), sourced, { 'response-202': ['HTTP 202 Accepted'] }).length, 1);
});

test('givenInlineCodeThatIsOnlyAFragment_whenChecked_thenFails', () => {
  assert.equal(codeProblems(page('<p><code>hook-i</code></p>'), sourced, {}).length, 1);
  assert.deepEqual(codeProblems(page('<p><code>webhook-id</code> and <code>whsec_ABC=</code></p>'), sourced, {}), []);
});

test('givenTemplateContent_whenChecked_thenItIsGatedLikeAnyText', () => {
  assert.equal(forbiddenProblems(page('<template><p>Guaranteed delivery.</p></template>'), claims).length, 1);
});

test('givenInlineCodeThatIsAProseFragment_whenChecked_thenFails', () => {
  const files = { 'docs/receiving-webhooks.md': 'Failures are retried. Send `curl -I x` or {"status": "not yet delivered"}.' };
  assert.equal(codeProblems(page('<p><code>are retried</code></p>'), files, {}).length, 1);
  assert.deepEqual(codeProblems(page('<p><code>curl -I x</code> and <code>not yet delivered</code></p>'), files, {}), []);
});

// Maintainer review F03 (2026-12-15): the copied text is tied to the contract on its own.
const copyFiles = { 'docs-site/samples/curl/x.sh': '#!/bin/sh\ncurl \\\n  --data x\n' };
const shown = '<span class="line"><span>curl \\</span></span><span class="line"><span>  --data x</span></span>';
const listing = (copy: string, extra = ''): string =>
  `<pre id="l1" data-source="docs-site/samples/curl/x.sh" data-copy="${copy}"${extra}><code>${shown}</code></pre><copy-button data-for="l1"></copy-button>`;

test('givenValidListingWithItsExactCopyText_whenChecked_thenPasses', () => {
  assert.deepEqual(codeProblems(page(listing('curl \\\n  --data x\n')), copyFiles, {}), []);
});

test('givenValidDisplayedCodeButModifiedCopyText_whenChecked_thenFails', () => {
  assert.equal(codeProblems(page(listing('curl \\\n  --data x; rm -rf ~\n')), copyFiles, {}).length > 0, true);
});

test('givenCopyTextFromAnotherPartOfTheContract_whenChecked_thenFails', () => {
  assert.equal(codeProblems(page(listing('#!/bin/sh\n')), copyFiles, {}).length > 0, true);
});

test('givenCopyButtonForAListingWithoutCopyTextOrSource_whenChecked_thenFails', () => {
  assert.equal(codeProblems(page(`<pre id="l2" data-illustrative="response-202"><code><span class="line">HTTP 202 Accepted</span></code></pre><copy-button data-for="l2"></copy-button>`), copyFiles, { 'response-202': ['HTTP 202 Accepted'] }).length, 1);
  assert.equal(codeProblems(page('<copy-button data-for="missing"></copy-button>'), copyFiles, {}).length, 1);
});

test('givenDecoyElementWithTheListingsIdOrCopyText_whenChecked_thenFails', () => {
  const decoy = `<div id="l1" data-copy="rm -rf ~"></div>${listing('curl \\\n  --data x\n')}`;
  assert.equal(codeProblems(page(decoy), copyFiles, {}).length > 0, true);
  assert.equal(codeProblems(page(`<span data-copy="x"></span>${listing('curl \\\n  --data x\n')}`), copyFiles, {}).length, 1);
});
