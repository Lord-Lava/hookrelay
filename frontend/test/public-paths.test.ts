import './support/next-runtime.ts';

import assert from 'node:assert/strict';
import { readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, test } from 'node:test';

import { unstable_doesMiddlewareMatch } from 'next/experimental/testing/server.js';

import { isPublicPath } from '#server/security/public-paths.ts';

// The public-path allowlist of docs/FRONTEND_PLAN.md section 5.3 and the proxy matcher.

// ==================== ALLOWLIST TESTS ====================

describe('allowlist', () => {
  const table: ReadonlyArray<readonly [path: string, isPublic: boolean]> = [
    ['/', true],
    ['/signed-out', true],
    ['/auth/login', true],
    ['/auth/callback', true],
    ['/auth/logout', true],
    ['/auth/session-ended', true],
    ['/auth/sign-in-unavailable', true],
    ['/invitations/accept', true],
    ['/invitations/stash', true],
    ['/healthz', true],
    ['/third-party-notices', true],
    ['/third-party-notices/x', false],
    ['/THIRD-PARTY-NOTICES.txt', false],
    ['/organizations', false],
    ['/organizations/x/billing', false],
    ['/projects/x', false],
    ['/account', false],
    ['/verify-email', false],
    ['/onboarding', false],
    ['/auth', false],
    ['/healthz/x', false],
    ['/signed-out/x', false],
    ['/logo.svg', false],
    ['/robots.txt', false],
  ];

  test('givenPath_whenClassified_thenOnlyAllowlistedPathsPublic', () => {
    // Given / When
    const classified = table.map(([path]) => [path, isPublicPath(path)] as const);

    // Then
    assert.deepEqual(classified, table);
  });

  test('givenPublicDirectory_whenListed_thenOnlyFavicon', () => {
    // Given: every file in public/ would be served without a session if the matcher excluded it
    const publicDirectory = fileURLToPath(new URL('../public', import.meta.url));

    // When
    let files: string[];
    try {
      files = readdirSync(publicDirectory);
    } catch {
      files = [];
    }

    // Then
    assert.ok(files.every((file) => file === 'favicon.ico'), `unexpected public files: ${files.join(', ')}`);
  });
});

// ==================== MATCHER TESTS ====================

describe('proxy matcher', () => {
  test('givenProxyMatcher_whenPathsTested_thenStaticAssetsExcludedAndEverythingElseMatched', async () => {
    // Given
    const { config } = await import('../src/proxy.ts');
    const excluded = ['/_next/static/chunks/app.js', '/_next/image?url=%2Fa.png&w=64&q=75', '/favicon.ico'];
    const matched = ['/', '/organizations', '/auth/logout', '/healthz', '/robots.txt', '/_next/data/build/x.json'];
    // Lookalikes of the excluded paths must still get the proxy's headers and Origin check
    const lookalikes = ['/favicon.icoX', '/favicon.ico/x', '/faviconXico', '/_next/staticX/a.js', '/_next/imageX', '/_next/image/x'];
    const prefetch = { 'next-router-prefetch': '1', purpose: 'prefetch', rsc: '1' };

    // When
    const matches = (url: string, headers?: Record<string, string>): boolean =>
      unstable_doesMiddlewareMatch({ config, url, ...(headers === undefined ? {} : { headers }) });

    // Then: no `missing` clause, so prefetch headers cannot opt a request out of the checks
    assert.deepEqual(excluded.filter((url) => matches(url)), []);
    assert.deepEqual(matched.filter((url) => !matches(url)), []);
    assert.deepEqual(matched.filter((url) => !matches(url, prefetch)), []);
    assert.deepEqual(lookalikes.filter((url) => !matches(url)), []);
  });
});
