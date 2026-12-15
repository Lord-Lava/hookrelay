// scripts/check-links.ts: every internal link and fragment of the built pages resolves; no link
// leaves the site.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { linkProblems } from '../scripts/check-links.ts';

const pages = {
  '/index.html': '<a href="/faq/">FAQ</a><a href="#main">Skip</a><main id="main"></main><a href="/how-it-works/#retries">Retries</a>',
  '/faq/index.html': '<h1 id="top">FAQ</h1>',
  '/how-it-works/index.html': '<section id="retries"></section>',
};

test('givenResolvingLinks_whenChecked_thenNoProblem', () => {
  assert.deepEqual(linkProblems(pages, ['/third-party-notices.txt']), []);
});

test('givenMissingPageOrFragment_whenChecked_thenEachReported', () => {
  const problems = linkProblems({ ...pages, '/index.html': '<a href="/beta/">Beta</a><a href="/faq/#nope">x</a>' }, []);
  assert.deepEqual(problems, ['/index.html: /beta/ does not resolve', '/index.html: /faq/#nope has no target id "nope"']);
});

test('givenExternalLink_whenChecked_thenReported', () => {
  assert.deepEqual(linkProblems({ '/index.html': '<a href="https://example.com/">x</a>' }, []), ['/index.html: external link https://example.com/']);
});
