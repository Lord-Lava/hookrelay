import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// The dashboard's typefaces are the brand registry's (maintainer decision MW-Q24; brand/README.md
// "Typefaces"): scripts/build-brand.py copies brand/assets/fonts/ into src/styles/fonts/ byte for
// byte, because the image's build context is frontend/. A changed binary or licence, or a file added
// beside them (another weight, a subset), fails here: the committed files are hashed against
// src/styles/fonts/SHA256SUMS, which must equal the registry's. src/styles/fonts.css declares the
// faces under the family names that the registry's font stacks name first.

const FONTS = new URL('../src/styles/fonts/', import.meta.url);
const REGISTRY_FONTS = new URL('../../brand/assets/fonts/', import.meta.url);
const fontsCss = readFileSync(new URL('../src/styles/fonts.css', import.meta.url), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
const generatedCss = readFileSync(new URL('../src/styles/tokens.generated.css', import.meta.url), 'utf8');
const ownCss = readFileSync(new URL('../src/styles/tokens.css', import.meta.url), 'utf8');

const SANS = 'atkinson-hyperlegible-next-latin-wght.woff2';
const MONO = 'jetbrains-mono-latin-wght.woff2';

function recordedChecksums(): Map<string, string> {
  const lines = readFileSync(new URL('SHA256SUMS', FONTS), 'utf8')
    .split('\n')
    .filter((line) => line.trim() !== '' && !line.startsWith('#'));
  return new Map(
    lines.map((line) => {
      const match = /^([0-9a-f]{64}) {2}([A-Za-z0-9._-]+)$/.exec(line);
      assert.ok(match, `malformed line in SHA256SUMS: ${line}`);
      return [match[2] ?? '', match[1] ?? ''];
    }),
  );
}

/** The @font-face rules of fonts.css as property maps. */
function fontFaces(): Map<string, string>[] {
  return [...fontsCss.matchAll(/@font-face\s*\{([^}]*)\}/g)].map(
    (rule) => new Map([...(rule[1] ?? '').matchAll(/([a-z-]+):\s*([^;]+);/g)].map((match) => [match[1] ?? '', (match[2] ?? '').replace(/\s+/g, ' ').trim()])),
  );
}

/** The families of a registry font stack (`--hr-font-sans`), unquoted. */
function stack(name: string): string[] {
  const value = new RegExp(`--hr-${name}:\\s*([^;]+);`).exec(generatedCss)?.[1];
  assert.ok(value, `no --hr-${name} in tokens.generated.css`);
  return value.split(',').map((family) => family.trim().replace(/^"|"$/g, ''));
}

// ==================== FONT CHECKSUM TESTS ====================

describe('the committed typefaces', () => {
  test('givenCommittedFonts_whenHashed_thenMatchRecordedChecksums', () => {
    // Given
    const recorded = recordedChecksums();

    // When
    const actual = new Map([...recorded.keys()].map((name) => [name, createHash('sha256').update(readFileSync(new URL(name, FONTS))).digest('hex')]));

    // Then
    assert.deepEqual([...recorded.keys()].sort(), ['AtkinsonHyperlegibleNext-OFL.txt', 'JetBrainsMono-OFL.txt', SANS, MONO].sort());
    assert.deepEqual(actual, recorded);
  });

  test('givenFontsDirectory_whenListed_thenExactlyTheRecordedFilesAndSha256Sums', () => {
    // Given: a file added next to the fonts (another weight, a subset) would ship without a checksum
    const recorded = [...recordedChecksums().keys()];

    // When
    const listed = readdirSync(FONTS).sort();

    // Then
    assert.deepEqual(listed, [...recorded, 'SHA256SUMS'].sort());
  });

  test('givenDashboardChecksums_whenComparedWithTheRegistry_thenTheSameFiles', () => {
    // Then: the copies are the registry's files (scripts/build-brand.py --check also compares the bytes)
    assert.equal(readFileSync(new URL('SHA256SUMS', FONTS), 'utf8'), readFileSync(new URL('SHA256SUMS', REGISTRY_FONTS), 'utf8'));
  });

  test('givenCommittedLicences_whenRead_thenSilOpenFontLicence11WithoutReservedFontName', () => {
    for (const [file, copyright] of [
      ['AtkinsonHyperlegibleNext-OFL.txt', /^Copyright 2020-2024 The Atkinson Hyperlegible Next Project Authors \(https:\/\/github\.com\/googlefonts\/atkinson-hyperlegible-next\)\n/],
      ['JetBrainsMono-OFL.txt', /^Copyright 2020 The JetBrains Mono Project Authors \(https:\/\/github\.com\/JetBrains\/JetBrainsMono\)\n/],
    ] as const) {
      // When
      const licence = readFileSync(new URL(file, FONTS), 'utf8');

      // Then
      assert.match(licence, copyright, file);
      assert.match(licence, /SIL Open Font License, Version 1\.1/, file);
      assert.doesNotMatch(licence.split('\n')[0] ?? '', /Reserved Font Name/, file);
    }
  });
});

// ==================== FONT LOADING TESTS ====================

describe('the @font-face rules', () => {
  test('givenFontFaces_whenRead_thenEachRegistryFamilyAndItsFallbackDeclaredOnce', () => {
    // Given: the registry's stacks name the web face, then its metric-matched fallback face
    const sans = stack('font-sans');
    const mono = stack('font-mono');

    // When
    const families = fontFaces().map((face) => (face.get('font-family') ?? '').replace(/^"|"$/g, ''));

    // Then
    assert.deepEqual(sans.slice(0, 2), ['Atkinson Hyperlegible Next', 'Atkinson Fallback']);
    assert.deepEqual(mono.slice(0, 2), ['JetBrains Mono', 'JetBrains Mono Fallback']);
    assert.deepEqual(families, [...sans.slice(0, 2), ...mono.slice(0, 2)]);
  });

  test('givenWebFaces_whenRead_thenTheCommittedFilesSwappedUprightWithinTheSubsetWeights', () => {
    // Given
    const faces = fontFaces();

    // Then: served from the dashboard's own origin (bundled CSS, CSP font-src 'self'), never blocking text
    assert.deepEqual(
      faces.filter((face) => (face.get('src') ?? '').includes('url(')).map((face) => [face.get('src'), face.get('font-weight'), face.get('font-style'), face.get('font-display')]),
      [
        [`url('./fonts/${SANS}') format('woff2')`, '400 800', 'normal', 'swap'],
        [`url('./fonts/${MONO}') format('woff2')`, '400 600', 'normal', 'swap'],
      ],
    );
  });

  test('givenFallbackFaces_whenRead_thenLocalFontsOnlyWithMetricOverrides', () => {
    // Given
    const fallbacks = fontFaces().filter((face) => (face.get('font-family') ?? '').includes('Fallback'));

    // Then: no download, and the metrics of the subsets (ascender, descender) so swapping barely moves text
    assert.equal(fallbacks.length, 2);
    for (const face of fallbacks) {
      assert.match(face.get('src') ?? '', /^local\("[^"]+"\)(?:, local\("[^"]+"\))*$/);
      for (const property of ['size-adjust', 'ascent-override', 'descent-override', 'line-gap-override']) {
        assert.match(face.get(property) ?? '', /^\d+%$/, `${face.get('font-family')}: ${property}`);
      }
    }
  });

  test('givenFallbackFaces_whenRead_thenLimitedToTheirSubsetsCoverage', () => {
    // Given: the code points each built subset maps (brand/assets/fonts/coverage.txt)
    const coverage = readFileSync(new URL('../../brand/assets/fonts/coverage.txt', import.meta.url), 'utf8');
    const ranges = (file: string): string | undefined =>
      coverage
        .split('\n')
        .find((line) => line.startsWith(`${file} `))
        ?.slice(file.length + 1)
        .split(',')
        .join(', ');

    // When
    const fallbackRanges = new Map(fontFaces().filter((face) => (face.get('font-family') ?? '').includes('Fallback')).map((face) => [face.get('font-family'), face.get('unicode-range')]));

    // Then: a character the web face cannot draw skips its local stand-in (one regular face, whose
    // bold would be synthesised) and reaches the system faces at the end of the stack
    assert.deepEqual(
      [...fallbackRanges],
      [
        ['"Atkinson Fallback"', ranges(SANS)],
        ['"JetBrains Mono Fallback"', ranges(MONO)],
      ],
    );
  });

  test('givenDashboardWeights_whenComparedWithTheSans_thenWithinItsAxis', () => {
    // Given: the regular, medium and semibold weights of tokens.css
    const weights = [...ownCss.matchAll(/--hr-font-weight-[a-z]+:\s*(\d+);/g)].map((match) => Number(match[1]));

    // Then: every weight is drawn by the variable face, not synthesised
    assert.deepEqual(weights, [400, 500, 600]);
    assert.ok(weights.every((weight) => weight >= 400 && weight <= 600));
  });
});
