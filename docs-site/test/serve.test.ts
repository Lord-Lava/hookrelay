// Unit tests of the local header emulation of scripts/serve.ts.
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { BLANK_DOCUMENT, compresses, fileFor, headersFor, MAX_ACCEPT_ENCODING_LENGTH, parseHeaders, serve } from '../scripts/serve.ts';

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

  test('givenQualityValuesAndCase_whenAcceptEncodingParsed_thenOnlyAnAcceptableGzipCounts', () => {
    // Given / When / Then: tokens are trimmed, the coding is case-insensitive, and gzip counts only
    // with no q or a valid q above zero (RFC 9110 section 12.4.2)
    for (const [value, expected] of [
      ['GZIP', true], [' gzip ;  q=0.5 ', true], ['identity, gzip;q=0.001', true], ['gzip;q=1', true],
      ['gzip;Q=0.5', true], ['gzip;q=1.000', true], ['gzip;q=0.000', false], ['gzip;q=', false],
      ['gzip;q=1.5', false], ['gzip;q=0.5x', false], ['gzip;q =0.5', false], ['gzip;q= 0.5', false],
      ['gzip;level=9', false], ['gzip;q=0.5;level=9', false], ['x-gzip', false], ['gzip-ish', false],
      ['*', false], ['', false],
    ] as const) {
      assert.equal(compresses('dist/index.html', value), expected, JSON.stringify(value));
    }
  });

  test('givenAdversarialAcceptEncoding_whenParsed_thenCorrectResultWithinAndBeyondTheBound', () => {
    // Given: values of the shape that made the earlier regular expression backtrack polynomially
    // ("gzip", many spaces and a character that cannot follow), at and around the length bound;
    // a longer value is declined (no compression) instead of being parsed
    const padded = (length: number, tail: string) => `gzip${' '.repeat(length - 4 - tail.length)}${tail}`;
    for (const [value, expected] of [
      [padded(MAX_ACCEPT_ENCODING_LENGTH, ''), true],
      [padded(MAX_ACCEPT_ENCODING_LENGTH + 1, ''), false],
      [padded(MAX_ACCEPT_ENCODING_LENGTH, 'x'), false],
      [padded(MAX_ACCEPT_ENCODING_LENGTH, ';q=0.5'), true],
      [padded(MAX_ACCEPT_ENCODING_LENGTH, ';q=0'), false],
      [`gzip${' '.repeat(20_000)}x`, false],
    ] as const) {
      // When / Then
      assert.equal(compresses('dist/index.html', value), expected, `${value.length} characters, ending ${JSON.stringify(value.slice(-6))}`);
    }
  });

  test('givenHeaderBeforeAnyPath_whenParsed_thenThrows', () => {
    assert.throws(() => parseHeaders('  X-A: b\n'), /before the first path/);
  });
});

describe('local server requests', () => {
  /** Serves a small dist/ on a free loopback port for `use`, then stops the server and removes it. */
  async function withServer(use: (origin: string) => Promise<void>, options: { blankPath?: string } = {}): Promise<void> {
    const dist = mkdtempSync(path.join(tmpdir(), 'serve-'));
    writeFileSync(path.join(dist, '_headers'), '/*\n  X-Test: served\n');
    writeFileSync(path.join(dist, 'index.html'), '<p>home</p>');
    writeFileSync(path.join(dist, '404.html'), '<p>not found</p>');
    writeFileSync(path.join(dist, 'robots.txt'), 'User-agent: *\n');
    mkdirSync(path.join(dist, 'guide'));
    writeFileSync(path.join(dist, 'guide', 'index.html'), '<p>guide</p>');
    const server = serve(dist, 0, options);
    try {
      await new Promise<void>((resolve) => (server.listening ? resolve() : server.once('listening', () => resolve())));
      await use(`http://127.0.0.1:${(server.address() as AddressInfo).port}`);
    } finally {
      await new Promise<void>((resolve) => server.close(() => resolve()));
      rmSync(dist, { recursive: true, force: true });
    }
  }

  /** Status, chosen headers and body of one request (identity encoding unless asked otherwise). */
  async function get(origin: string, route: string, init: RequestInit = {}): Promise<{ status: number; body: string; headers: Headers }> {
    const response = await fetch(`${origin}${route}`, { headers: { 'accept-encoding': 'identity' }, ...init });
    return { status: response.status, body: await response.text(), headers: response.headers };
  }

  test('givenFilesAndDirectories_whenRequested_thenTheFileOrTheDirectoryIndexWithTheRules', async () => {
    await withServer(async (origin) => {
      for (const [route, body] of [['/', '<p>home</p>'], ['/guide', '<p>guide</p>'], ['/guide/', '<p>guide</p>'],
        ['/robots.txt', 'User-agent: *\n']] as const) {
        // When
        const response = await get(origin, route);

        // Then
        assert.equal(response.status, 200, route);
        assert.equal(response.body, body, route);
        assert.equal(response.headers.get('x-test'), 'served', route);
      }
    });
  });

  test('givenMissingPathOrTheHeadersFile_whenRequested_then404WithTheNotFoundPage', async () => {
    await withServer(async (origin) => {
      for (const route of ['/missing', '/guide/missing.html', '/_headers', '/_headers/']) {
        // When
        const response = await get(origin, route);

        // Then: the rules file is never served
        assert.equal(response.status, 404, route);
        assert.equal(response.body, '<p>not found</p>', route);
      }
    });
  });

  test('givenBlankPathOption_whenRequested_thenAnEmptyDocumentUnderTheSiteRulesAndOtherwise404', async () => {
    // Given: the Lighthouse runner's same-origin blank page (scripts/lighthouse.ts, LIGHTHOUSE_BLANK_PATH)
    const blankPath = '/__lighthouse-blank__/';
    await withServer(async (origin) => {
      // When
      const response = await get(origin, blankPath);

      // Then: the document Lighthouse starts from carries the same rules as every page, COOP included
      assert.equal(response.status, 200);
      assert.equal(response.body, BLANK_DOCUMENT);
      assert.equal(response.headers.get('content-type'), 'text/html; charset=utf-8');
      assert.equal(response.headers.get('x-test'), 'served');
    }, { blankPath });
    await withServer(async (origin) => {
      // Then: without the option the path is an ordinary missing page (the e2e server has no blank page)
      assert.equal((await get(origin, blankPath)).status, 404);
    });
  });

  test('givenPathLeavingDist_whenRequested_then400', async () => {
    await withServer(async (origin) => {
      assert.equal((await get(origin, '/..%2f..%2fsecret')).status, 400);
    });
  });

  test('givenHeadRequestAndGzipClient_whenRequested_thenHeadersWithoutBodyAndCompressedText', async () => {
    await withServer(async (origin) => {
      // When
      const head = await get(origin, '/', { method: 'HEAD' });
      const compressed = await fetch(`${origin}/`, { headers: { 'accept-encoding': 'gzip' } });

      // Then
      assert.equal(head.status, 200);
      assert.equal(head.body, '');
      assert.equal(head.headers.get('content-type'), 'text/html; charset=utf-8');
      assert.equal(compressed.headers.get('content-encoding'), 'gzip');
      assert.equal(compressed.headers.get('vary'), 'Accept-Encoding');
      assert.equal(await compressed.text(), '<p>home</p>');
    });
  });
});
