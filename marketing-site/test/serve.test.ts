import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { headersFor, parseHeaders } from '../scripts/serve.ts';

const rules = parseHeaders(readFileSync(new URL('../public/_headers', import.meta.url), 'utf8'));

test('givenHeadersFile_whenPageServed_thenStrictCspAndNoindexApply', () => {
  const headers = headersFor(rules, '/');
  const csp = headers.get('Content-Security-Policy') ?? '';
  assert.match(csp, /script-src 'self';/);
  assert.match(csp, /style-src 'self';/);
  assert.match(csp, /font-src 'self';/);
  assert.doesNotMatch(csp, /unsafe-inline|unsafe-eval|unsafe-hashes/);
  assert.equal(headers.get('X-Robots-Tag'), 'noindex, nofollow');
  assert.match(csp, /upgrade-insecure-requests/);
  assert.match(csp, /frame-ancestors 'none'/);
});
