import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { headersFor, isWebKit, loopbackPolicy, OPENER_POLICY, parseHeaders, serve } from '../scripts/serve.ts';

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
  // Cloudflare joins the values of a header set by two matching rules with a comma, unless the later
  // rule detaches it first ("! Name").
  for (const pathname of ['/', '/how-it-works/', '/early-access/', '/confirm/', '/404.html', '/theme-init.js', '/_astro/x.js', '/fonts/a.woff2', '/robots.txt']) {
    const live = new Set<string>();
    for (const rule of rules.filter((candidate) => new RegExp(`^${candidate.pattern.split('*').map((part) => part.replace(/[.+?^${}()|[\]\\]/g, '\\$&')).join('.*')}$`).test(pathname))) {
      for (const name of rule.unset) live.delete(name.toLowerCase());
      for (const [name] of rule.headers) {
        assert.ok(!live.has(name.toLowerCase()), `${pathname}: ${name} set twice`);
        live.add(name.toLowerCase());
      }
    }
  }
});

test('givenFormRoute_whenServed_thenOnlyItAllowsTurnstileAndEveryRouteHasOnePolicy', () => {
  const form = headersFor(rules, '/early-access/').get('Content-Security-Policy') ?? '';
  assert.match(form, /script-src 'self' https:\/\/challenges\.cloudflare\.com;/);
  assert.match(form, /frame-src https:\/\/challenges\.cloudflare\.com;/);
  assert.doesNotMatch(form, /unsafe-inline|unsafe-eval|unsafe-hashes|,/);
  // Every other directive equals the site-wide policy's.
  const site = headersFor(rules, '/').get('Content-Security-Policy') ?? '';
  const strip = (policy: string) => policy.split(/;\s*/).filter((directive) => !/^(?:script-src|frame-src) /.test(directive));
  assert.deepEqual(strip(form), strip(site));
  for (const pathname of ['/', '/confirm/', '/manage/', '/waitlist/check-email/', '/how-it-works/', '/early-access/index.html', '/early-access/x/']) {
    const policy = headersFor(rules, pathname).get('Content-Security-Policy') ?? '';
    // Quoted keywords and data: only, so no host at all, with or without a scheme, Turnstile's included.
    const sources = policy.split(';').flatMap((directive) => directive.trim().split(/\s+/).slice(1));
    assert.deepEqual(sources.filter((source) => source !== 'data:' && !/^'[^']*'$/.test(source)), [], pathname);
    assert.match(policy, /frame-src 'none'/, pathname);
  }
});

test('givenDetachLine_whenParsed_thenHeaderRemovedBeforeTheRuleSetsItAgain', () => {
  const parsed = parseHeaders('/*\n  X-A: 1\n  X-B: 2\n/p/\n  ! X-A\n  X-A: 3\n  X-B: 4\n');
  assert.deepEqual([...headersFor(parsed, '/p/').entries()], [['X-B', '2, 4'], ['X-A', '3']]);
  assert.deepEqual([...headersFor(parsed, '/q/').entries()], [['X-A', '1'], ['X-B', '2']]);
});

test('givenCommittedPolicy_whenServedOnLoopback_thenOnlyUpgradeInsecureRequestsIsDropped', () => {
  const policy = headersFor(rules, '/').get('Content-Security-Policy') ?? '';
  const local = loopbackPolicy(policy);
  assert.doesNotMatch(local, /upgrade-insecure-requests/);
  assert.deepEqual(local.split('; '), policy.split(/;\s*/).filter((directive) => directive !== 'upgrade-insecure-requests'));
});

const USER_AGENTS = {
  webkit: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.2 Safari/605.1.15',
  chromium: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36',
  firefox: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:151.0) Gecko/20100101 Firefox/151.0',
};

test('givenUserAgent_whenClassified_thenOnlyWebKitIsWebKit', () => {
  assert.deepEqual(Object.entries(USER_AGENTS).filter(([, agent]) => isWebKit(agent)).map(([name]) => name), ['webkit']);
  assert.equal(isWebKit(''), false);
});

for (const webkitWithoutOpenerPolicy of [false, true]) {
  test(`givenServerWithWebkitWithoutOpenerPolicy_${webkitWithoutOpenerPolicy}_whenEachBrowserAsks_thenOnlyThatOptionAndOnlyWebKitLoseTheHeader`, async (t) => {
    const { mkdtempSync, rmSync, writeFileSync } = await import('node:fs');
    const { tmpdir } = await import('node:os');
    const path = await import('node:path');
    const dist = mkdtempSync(path.join(tmpdir(), 'serve-'));
    t.after(() => rmSync(dist, { recursive: true }));
    // The committed header file, so this also fails if the site stops sending the header.
    writeFileSync(path.join(dist, '_headers'), readFileSync(new URL('../public/_headers', import.meta.url)));
    writeFileSync(path.join(dist, 'index.html'), 'home');
    const server = serve(dist, 0, { webkitWithoutOpenerPolicy });
    t.after(() => server.close());
    await new Promise((resolve) => server.on('listening', resolve));
    const { port } = server.address() as { port: number };
    for (const [name, agent] of Object.entries(USER_AGENTS)) {
      const response = await fetch(`http://127.0.0.1:${port}/`, { headers: { 'user-agent': agent, connection: 'close' } });
      await response.text();
      assert.equal(response.headers.get(OPENER_POLICY), webkitWithoutOpenerPolicy && name === 'webkit' ? null : 'same-origin', name);
      assert.equal(response.headers.get('Cross-Origin-Resource-Policy'), 'same-origin', name);
    }
  });
}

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
