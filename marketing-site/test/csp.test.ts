import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { cspProblems, foreignSources, loadStatementProblems } from '../scripts/check-csp.ts';
import { registryStrings } from '../scripts/registry.ts';

const HEADERS = readFileSync(new URL('../public/_headers', import.meta.url), 'utf8');
const SELF_ONLY = "/*\n  Content-Security-Policy: default-src 'none'; script-src 'self'; img-src 'self' data:\n";

test('givenInlineScript_whenChecked_thenReported', () => {
  assert.deepEqual(cspProblems('<script>alert(1)</script>'), ['inline <script>']);
});

test('givenStyleAttribute_whenChecked_thenReported', () => {
  assert.deepEqual(cspProblems('<p style="color:red">x</p>'), ['style attribute']);
});

test('givenForeignFont_whenChecked_thenReported', () => {
  assert.deepEqual(cspProblems('<link rel="preload" href="https://fonts.example/x.woff2">'), ['foreign resource https://fonts.example/x.woff2']);
});

test('givenExternalSameOriginScript_whenChecked_thenAccepted', () => {
  assert.deepEqual(cspProblems('<script src="/theme-init.js"></script><link rel="stylesheet" href="/_astro/a.css">'), []);
});

test('givenJsonLdDataBlock_whenChecked_thenAcceptedWhileOtherInlineScriptsFail', () => {
  assert.deepEqual(cspProblems('<script type="application/ld+json">{"@type":"WebSite"}</script>'), []);
  assert.deepEqual(cspProblems('<script type="module">alert(1)</script>'), ['inline <script>']);
});

test('givenScriptWithOnlyADataTypeAttribute_whenChecked_thenStillAnInlineScript', () => {
  assert.deepEqual(cspProblems('<script data-type="application/ld+json">alert(1)</script>'), ['inline <script>']);
});

// ==================== WHAT THE PAGES SAY THEY LOAD ====================

test('givenSiteHeaders_whenForeignSourcesListed_thenOnlyTheChallengeHost', () => {
  assert.deepEqual(foreignSources(HEADERS), ['https://challenges.cloudflare.com']);
  assert.deepEqual(foreignSources(SELF_ONLY), []);
});

for (const sentence of [
  'This site sets no cookie, runs no analytics script and loads nothing from another server.',
  'No page loads a script from a third party.',
  'We make no third-party requests.',
  'Pages never contact other servers.',
  'Every page works without external scripts.',
  'Everything loads from our own server.',
  'Pages load files only from this site.',
  'This site is third-party-free.',
  'Nothing is loaded from elsewhere.',
  'Pages load no third-party code.',
  'We do not contact any third-party service.',
  'This site loads nothing from a different server.',
  'No page loads anything from outside this site.',
  'Zero third-party requests.',
  'Every page is served entirely from our own server.',
  'All files are served by this site.',
  'Your browser talks only to this site.',
  'Nothing is loaded from another server. The exception is Cloudflare.',
  'Pages load nothing from another server, except the font.',
  'Nothing loads from another server, not even from Cloudflare.',
]) {
  test(`givenForeignScriptInTheCsp_whenAPageSays_${sentence}_thenReported`, () => {
    assert.equal(loadStatementProblems([sentence], HEADERS).length, 1);
    assert.deepEqual(loadStatementProblems([sentence], SELF_ONLY), [], 'true while the CSP names no other host');
  });
}

for (const sentence of [
  'Pages load nothing from another server, except the form’s page: it loads Cloudflare’s spam check.',
  'A replay sends the event to the same endpoint, not to another one.',
  'Figures on this site illustrate documented behaviour; they are not product screens.',
]) {
  test(`givenForeignScriptInTheCsp_whenAPageSays_${sentence}_thenAccepted`, () => {
    assert.deepEqual(loadStatementProblems([sentence], HEADERS), []);
  });
}

test('givenSourceWithoutAHost_whenAnAbsoluteStatementIsMade_thenNoExceptionCanExcuseIt', () => {
  const headers = SELF_ONLY.replace("script-src 'self'", "script-src 'self' https:");
  assert.equal(loadStatementProblems(['Pages load nothing from another server, except Cloudflare’s check.'], headers).length, 1);
});

test('givenCopyRegistry_whenChecked_thenNoStatementContradictsTheCsp', () => {
  assert.deepEqual(loadStatementProblems(registryStrings(), HEADERS), []);
});
