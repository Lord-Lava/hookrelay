import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { headersFor, loopbackPolicy, parseHeaders, serve } from '../scripts/serve.ts';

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

test('givenHashedBuildAsset_whenServed_thenCachedForAYearAsImmutable', () => {
  assert.equal(headersFor(rules, '/_astro/Base.BAPFegdA.css').get('Cache-Control'), 'public, max-age=31536000, immutable');
});

test('givenPageOrThemeBootstrap_whenServed_thenRevalidatedOnEveryUse', () => {
  for (const pathname of ['/', '/how-it-works/', '/404.html', '/theme-init.js']) {
    assert.equal(headersFor(rules, pathname).get('Cache-Control'), 'no-cache', pathname);
  }
});

test('givenHeadersFile_whenRulesMatchOnePath_thenNoHeaderIsSetTwice', () => {
  // Cloudflare Pages joins the values of a header set by two matching rules with a comma.
  for (const pathname of ['/', '/how-it-works/', '/404.html', '/theme-init.js', '/_astro/x.js', '/fonts/a.woff2', '/robots.txt']) {
    const names = rules.filter((rule) => new RegExp(`^${rule.pattern.split('*').map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('.*')}$`).test(pathname))
      .flatMap((rule) => rule.headers.map(([name]) => name.toLowerCase()));
    assert.equal(new Set(names).size, names.length, pathname);
  }
});

test('givenCommittedPolicy_whenServedOnLoopback_thenOnlyUpgradeInsecureRequestsIsDropped', () => {
  const policy = headersFor(rules, '/').get('Content-Security-Policy') ?? '';
  const local = loopbackPolicy(policy);
  assert.doesNotMatch(local, /upgrade-insecure-requests/);
  assert.deepEqual(local.split('; '), policy.split(/;\s*/).filter((directive) => directive !== 'upgrade-insecure-requests'));
});

test('givenPathOutsideTheServedDirectory_whenRequested_thenRefused', async () => {
  const { mkdtempSync, mkdirSync, writeFileSync } = await import('node:fs');
  const { tmpdir } = await import('node:os');
  const path = await import('node:path');
  const base = mkdtempSync(path.join(tmpdir(), 'serve-'));
  mkdirSync(path.join(base, 'dist'));
  mkdirSync(path.join(base, 'dist-old'));
  writeFileSync(path.join(base, 'dist', '_headers'), '/*\n  X-Test: 1\n');
  writeFileSync(path.join(base, 'dist', '404.html'), 'missing');
  writeFileSync(path.join(base, 'dist-old', 'secret.txt'), 'outside');
  const server = serve(path.join(base, 'dist'), 0);
  await new Promise((resolve) => server.on('listening', resolve));
  const { port } = server.address() as { port: number };
  const { request } = await import('node:http');
  const status = await new Promise<number>((resolve, reject) => {
    // An encoded slash survives URL parsing, so the decoded path climbs into the sibling dist-old/.
    request({ host: '127.0.0.1', port, path: '/..%2Fdist-old/secret.txt' }, (response) => {
      response.resume();
      resolve(response.statusCode ?? 0);
    }).on('error', reject).end();
  });
  server.close();
  assert.equal(status, 400);
});
