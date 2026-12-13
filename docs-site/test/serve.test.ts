// Unit tests of the local header emulation of scripts/serve.ts.
import assert from 'node:assert/strict';
import path from 'node:path';
import { describe, test } from 'node:test';
import { compresses, fileFor, headersFor, parseHeaders } from '../scripts/serve.ts';

const HEADERS = '/*\n  X-Frame-Options: DENY\n  Cache-Control: public, max-age=0\n/_astro/*\n  ! Cache-Control\n  Cache-Control: immutable\n  X-Extra: a\n/_astro/x.js\n  X-Extra: b\n';

describe('local _headers emulation', () => {
  test('givenNestedRules_whenHeadersComputed_thenAppliedInOrderJoinedAndDetached', () => {
    // Given
    const rules = parseHeaders(HEADERS);

    // When
    const page = headersFor(rules, '/quickstart/');
    const asset = headersFor(rules, '/_astro/x.js');

    // Then
    assert.equal(page.get('cache-control'), 'public, max-age=0');
    assert.equal(asset.get('cache-control'), 'immutable');
    assert.equal(asset.get('x-frame-options'), 'DENY');
    assert.equal(asset.get('x-extra'), 'a, b');
  });

  test('givenPathLeavingDist_whenResolved_thenRefusedIncludingASiblingDirectory', () => {
    // Given: the served directory /site/dist and decoded request paths
    const dist = path.join(path.sep, 'site', 'dist');

    // Then: paths inside dist/ resolve; a sibling whose name starts with "dist", the parent and a
    // NUL byte do not
    assert.equal(fileFor(dist, '/quickstart/'), path.join(dist, 'quickstart/'));
    assert.equal(fileFor(dist, '/'), path.join(dist, '/'));
    assert.equal(fileFor(dist, '/..notes.txt'), path.join(dist, '..notes.txt'));
    for (const pathname of ['/../dist-secret/key.txt', '/../dist/../outside.txt', '/../package.json', '/a\0b']) {
      assert.equal(fileFor(dist, pathname), null, pathname);
    }
  });

  test('givenTextFileAndAcceptedGzip_whenServed_thenCompressedOnlyThen', () => {
    // When / Then: text is compressed for a client that accepts gzip, never otherwise
    assert.equal(compresses('dist/index.html', 'gzip, deflate, br'), true);
    assert.equal(compresses('dist/_astro/a.js', 'br;q=1.0, gzip;q=0.8'), true);
    assert.equal(compresses('dist/index.html', 'gzip;q=0'), false);
    assert.equal(compresses('dist/index.html', 'br'), false);
    assert.equal(compresses('dist/index.html', undefined), false);
    assert.equal(compresses('dist/pagefind/wasm.en.pagefind', 'gzip'), false);
  });

  test('givenHeaderBeforeAnyPath_whenParsed_thenThrows', () => {
    assert.throws(() => parseHeaders('  X-A: b\n'), /before the first path/);
  });
});
