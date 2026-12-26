// The reviewed npm override of package.json (docs/dependency-review.md, "Image and npm advisories of
// 2026-12-26"): svgo 4.1.0 asks for css-select ^6.0.0 and gets 7.0.0, whose domutils 4 has the fixes of
// GHSA-42h4-gpjh-8xhf and GHSA-67qx-9g9r-35qr. svgo is Astro's optional SVG optimizer; this site does not
// configure it, so only these tests run it: the default preset, and the style inliner, which selects
// elements through css-select.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';
import { optimize } from 'svgo';

const FAVICON = readFileSync(new URL('../public/favicon.svg', import.meta.url), 'utf8');
const STYLED = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><style>.a{fill:red}g>.b{fill:#00f}</style>'
  + '<path class="a" d="M0 0h4v4z"/><g><path class="b" d="M4 4h4v4z"/></g><circle id="c" r="2"/></svg>';

describe('svgo with the css-select override', () => {
  test('givenFavicon_whenOptimizedWithDefaultPreset_thenShapesAndColoursRemain', () => {
    // When
    const { data } = optimize(FAVICON, { path: 'favicon.svg' });

    // Then
    assert.match(data, /^<svg [^>]*viewBox="0 0 32 32"/);
    assert.match(data, /<rect [^>]*fill="#3730a3"/);
    assert.match(data, /<path [^>]*stroke="#fff"/);
  });

  test('givenClassAndChildSelectors_whenStylesInlined_thenEachRuleReachesOnlyItsElement', () => {
    // When
    const { data } = optimize(STYLED, { plugins: [{ name: 'inlineStyles', params: { onlyMatchedOnce: true } }] });

    // Then
    assert.match(data, /<path [^>]*style="fill:red"[^>]*d="M0 0h4v4z"|<path [^>]*d="M0 0h4v4z"[^>]*style="fill:red"/);
    assert.match(data, /<path [^>]*style="fill:#00f"[^>]*d="M4 4h4v4z"|<path [^>]*d="M4 4h4v4z"[^>]*style="fill:#00f"/);
    assert.match(data, /<circle id="c" r="2"\/>/);
    assert.doesNotMatch(data, /<style/);
  });
});
