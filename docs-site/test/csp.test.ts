// Unit tests of scripts/csp.ts (Section 9).
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { headerProblems, inlineScripts, markupProblems, renderHeaders, styleAttributes } from '../scripts/csp.ts';

const TEMPLATE = readFileSync(new URL('../src/headers.template', import.meta.url), 'utf8');
const SCRIPTS = ['sha256-a'];
const STYLES = ['sha256-b'];

/** The repository's template rendered with the fixture hashes, then one edit applied. */
function headers(edit: (text: string) => string = (text) => text, preview = true): string {
  return edit(renderHeaders(TEMPLATE, SCRIPTS, STYLES, preview));
}

function problems(text: string, preview = true): string[] {
  return headerProblems(text, SCRIPTS, STYLES, preview);
}

function sha(text: string): string {
  return `sha256-${createHash('sha256').update(text).digest('base64')}`;
}

describe('csp', () => {
  test('givenInlineScriptsAndStyleAttributes_whenHashed_thenDistinctHashesOfTheirExactText', () => {
    // Given
    const pages = { 'a.html': '<script>run()</script><script src="/x.js"></script><p style="--x:1">', 'b.html': '<script>run()</script>' };

    // When
    const scripts = inlineScripts(pages);
    const styles = styleAttributes(pages);

    // Then
    assert.deepEqual(scripts.map((script) => script.hash), [sha('run()')]);
    assert.deepEqual(scripts[0]!.pages, ['a.html', 'b.html']);
    assert.deepEqual(styles.map((style) => style.hash), [sha('--x:1')]);
  });

  test('givenTemplate_whenRendered_thenEqualsTheReviewedPolicy', () => {
    // When
    const rendered = headers();

    // Then
    assert.match(rendered, /script-src 'self' 'wasm-unsafe-eval' 'sha256-a';/);
    assert.match(rendered, /style-src 'self' 'unsafe-hashes' 'sha256-b';/);
    assert.match(rendered, /X-Robots-Tag: noindex/);
    assert.doesNotMatch(rendered, /^#|__/m);
    assert.deepEqual(problems(rendered), []);
    assert.deepEqual(problems(headers((text) => text, false), false), []);
  });

  test('givenWeakenedSourceLists_whenHeadersChecked_thenEachFails', () => {
    const cases: [string, (text: string) => string, string][] = [
      ['a blob and a CDN script source', (text) => text.replace("script-src 'self'", "script-src 'self' blob: https://cdn.jsdelivr.net"), 'script-src allows blob: https://cdn.jsdelivr.net'],
      ['any connect target', (text) => text.replace("connect-src 'self'", 'connect-src *'), 'connect-src allows *'],
      ['inline styles', (text) => text.replace(/style-src [^;]*/, "style-src 'unsafe-inline'"), "style-src allows 'unsafe-inline'"],
      ['an unsafe script keyword', (text) => text.replace("script-src 'self'", "script-src 'self' 'unsafe-inline'"), "script-src allows 'unsafe-inline'"],
      ['a hash the review did not approve', (text) => text.replace("'sha256-a'", "'sha256-a' 'sha256-z'"), "script-src allows 'sha256-z'"],
      ['a dropped reviewed hash', (text) => text.replace(" 'sha256-a'", ''), "script-src lacks 'sha256-a'"],
      ['a missing directive', (text) => text.replace("frame-ancestors 'none'; ", ''), 'lacks frame-ancestors'],
      ['an extra directive', (text) => text.replace('upgrade-insecure-requests', "upgrade-insecure-requests; report-uri https://x.example"), 'directive report-uri is not in the reviewed policy'],
      ['a repeated directive', (text) => text.replace("img-src 'self' data:", "img-src 'self' data:; img-src *"), 'directive img-src is set twice'],
    ];
    for (const [name, edit, expected] of cases) {
      // When
      const found = problems(headers(edit));

      // Then
      assert.ok(found.some((problem) => problem.includes(expected)), `${name}: ${found.join(' | ')}`);
    }
  });

  test('givenRemovedOrChangedSecurityHeaders_whenHeadersChecked_thenEachFails', () => {
    const cases: [string, (text: string) => string, string][] = [
      ['no HSTS', (text) => text.replace(/^ {2}Strict-Transport-Security:.*\n/m, ''), 'header strict-transport-security is missing'],
      ['no nosniff', (text) => text.replace(/^ {2}X-Content-Type-Options:.*\n/m, ''), 'header x-content-type-options is missing'],
      ['a weaker HSTS', (text) => text.replace('max-age=31536000; includeSubDomains', 'max-age=60'), 'strict-transport-security is "max-age=60"'],
      ['framing allowed', (text) => text.replace('X-Frame-Options: DENY', 'X-Frame-Options: SAMEORIGIN'), 'x-frame-options is "SAMEORIGIN"'],
      ['an extra header', (text) => text.replace('/_astro/*', '  Access-Control-Allow-Origin: *\n/_astro/*'), 'header access-control-allow-origin is not in the reviewed policy'],
      ['a missing noindex on a preview', (text) => text.replace(/^ {2}X-Robots-Tag:.*\n/m, ''), 'header x-robots-tag is missing'],
      ['an extra rule', (text) => `${text}/api/*\n  X-Extra: 1\n`, 'exactly the rules'],
      ['a changed asset rule', (text) => text.replace('immutable', 'no-store'), 'must only replace Cache-Control'],
    ];
    for (const [name, edit, expected] of cases) {
      const found = problems(headers(edit));
      assert.ok(found.some((problem) => problem.includes(expected)), `${name}: ${found.join(' | ')}`);
    }
  });

  test('givenReleaseBuildWithNoindex_whenHeadersChecked_thenFails', () => {
    // Given: a preview's headers used for a release build
    assert.ok(problems(headers(), false).some((problem) => problem.includes('header x-robots-tag is not in the reviewed policy')));
  });

  test('givenHeaderLineOverTheLimit_whenHeadersChecked_thenFails', () => {
    // Given: 40 hashes push the policy line past Cloudflare's 2,000 characters
    const many = Array.from({ length: 40 }, (_, index) => sha(String(index)));
    const rendered = renderHeaders(TEMPLATE, many, STYLES, true);

    // When / Then
    assert.ok(headerProblems(rendered, many, STYLES, true).some((problem) => problem.includes('characters (Cloudflare allows 2000)')));
  });

  test('givenMarkupNoHashCanAllow_whenChecked_thenFails', () => {
    const cases: [string, string][] = [
      ['inline event handler', '<button onclick="go()">'],
      ['javascript: URL', '<a href="javascript:go()">'],
      ['inline <style>', '<style>p{}</style>'],
      ['meta element', '<meta http-equiv="Content-Security-Policy" content="default-src *">'],
    ];
    for (const [rule, html] of cases) {
      assert.ok(markupProblems({ 'x.html': html }).some((problem) => problem.includes(rule.split(' ')[0]!)), rule);
    }
  });
});
