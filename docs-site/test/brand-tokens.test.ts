// The documentation site's colours come from the brand registry (maintainer decision MW-Q24:
// colours first): scripts/build-brand.py writes src/styles/brand-tokens.css from
// brand/tokens/docs-starlight.json and checks its contrast pairs in both themes; the axe suite of
// e2e/site.spec.ts checks every built page in light and dark. These tests keep the stylesheet
// loaded, and keep it to Starlight's colour scale: the typefaces wait for the performance budget
// (Section 10 allows no web font), so no font variable may appear here.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

const config = readFileSync(new URL('../astro.config.mjs', import.meta.url), 'utf8');
const css = readFileSync(new URL('../src/styles/brand-tokens.css', import.meta.url), 'utf8');

describe('the registry colours', () => {
  test('givenAstroConfig_whenCustomCssRead_thenRegistryColoursLoadedBeforeTheSiteStyles', () => {
    // When
    const customCss = /customCss:\s*\[([^\]]*)\]/.exec(config)?.[1];

    // Then: the site's own rules may still use the variables the registry sets
    assert.ok(customCss, 'no customCss in astro.config.mjs');
    assert.deepEqual([...customCss.matchAll(/'([^']+)'/g)].map((match) => match[1]), ['./src/styles/brand-tokens.css', './src/styles/site.css']);
  });

  test('givenBrandTokensStylesheet_whenRead_thenStarlightColourScaleOnlyUnderItsSelectors', () => {
    // Given
    const body = css.replace(/\/\*[\s\S]*?\*\//g, '');

    // When
    const selectors = [...body.matchAll(/([^{}]+)\{/g)].map((match) => (match[1] ?? '').trim().replace(/\s+/g, ' '));
    const declarations = [...body.matchAll(/(--[a-z0-9-]+):\s*([^;]+);/g)].map((match) => [match[1], match[2]?.trim()] as const);
    const rest = body.replace(/([^{}]+)\{/g, '').replace(/(--[a-z0-9-]+):\s*([^;]+);/g, '').replace(/\}/g, '');

    // Then: unlayered (so it overrides Starlight's base layer), colours only, no font
    assert.deepEqual(selectors, [':root, ::backdrop', ":root[data-theme='light'], [data-theme='light'] ::backdrop"]);
    assert.ok(declarations.length >= 40, `only ${declarations.length} declarations`);
    for (const [name, value] of declarations) {
      assert.match(name ?? '', /^--sl-color-(?:white|black|gray-[1-7]|accent(?:-low|-high)?|(?:orange|green|blue|red)(?:-low|-high)?)$/);
      assert.match(value ?? '', /^#[0-9a-f]{6}$/);
    }
    assert.equal(rest.trim(), '', 'a declaration that is not a custom property');
    assert.doesNotMatch(body, /@layer|--sl-font|font-family|@font-face/);
  });
});
