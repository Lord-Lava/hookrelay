// Unit tests of scripts/csp.ts (Section 9).
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { describe, test } from 'node:test';
import { headerProblems, inlineScripts, markupProblems, renderHeaders, styleAttributes } from '../scripts/csp.ts';

const TEMPLATE = "# comment\n/*\n  Content-Security-Policy: default-src 'none'; script-src 'self' __SCRIPT_HASHES__; style-src 'self' 'unsafe-hashes' __STYLE_ATTRIBUTE_HASHES__; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; object-src 'none'\n__ROBOTS__\n";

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

  test('givenTemplate_whenRendered_thenHashesInTheirDirectivesAndNoindexForPreview', () => {
    // When
    const headers = renderHeaders(TEMPLATE, ['sha256-a'], ['sha256-b'], true);

    // Then
    assert.match(headers, /script-src 'self' 'sha256-a';/);
    assert.match(headers, /style-src 'self' 'unsafe-hashes' 'sha256-b';/);
    assert.match(headers, /X-Robots-Tag: noindex/);
    assert.doesNotMatch(headers, /# comment|__/);
    assert.deepEqual(headerProblems(headers), []);
    assert.doesNotMatch(renderHeaders(TEMPLATE, [], [], false), /X-Robots-Tag/);
  });

  test('givenWeakScriptSource_whenHeadersChecked_thenFails', () => {
    for (const keyword of ["'unsafe-inline'", "'unsafe-eval'", "'strict-dynamic'", "'unsafe-hashes'", '*', 'https:']) {
      // Given
      const headers = renderHeaders(TEMPLATE.replace('__SCRIPT_HASHES__', keyword), [], [], false);

      // When / Then
      assert.ok(headerProblems(headers).some((problem) => problem.includes(`script-src allows ${keyword}`)), keyword);
    }
  });

  test('givenHeaderLineOverTheLimit_whenHeadersChecked_thenFails', () => {
    // Given: 40 hashes push the policy line past Cloudflare's 2,000 characters
    const headers = renderHeaders(TEMPLATE, Array.from({ length: 40 }, (_, index) => sha(String(index))), [], false);

    // When / Then
    assert.ok(headerProblems(headers).some((problem) => problem.includes('characters (Cloudflare allows 2000)')));
  });

  test('givenMissingDirective_whenHeadersChecked_thenFails', () => {
    const headers = renderHeaders(TEMPLATE.replace("frame-ancestors 'none'; ", ''), [], [], false);
    assert.ok(headerProblems(headers).some((problem) => problem.includes("lacks frame-ancestors 'none'")));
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
