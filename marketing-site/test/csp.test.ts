import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cspProblems } from '../scripts/check-csp.ts';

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
