import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// src/styles/tokens.css is section C.1 of docs/design/dashboard.md exactly. It defines the colour
// primitives once and two themes of semantic roles (dark, the default, and light; system is light
// only under prefers-color-scheme: light). Every contrast row of section C.3 is recomputed here
// from the token file for both themes (WCAG 2.x relative luminance, section C.5) and must meet its
// requirement, and every colour role is in a row or named as exempt (section C.4). Colour values
// exist only in tokens.css (decision #71: a palette change touches the token file, not components).

const tokensCss = readFileSync(new URL('../src/styles/tokens.css', import.meta.url), 'utf8');
const designDocument = readFileSync(new URL('../../docs/design/dashboard.md', import.meta.url), 'utf8');
const SOURCE = new URL('../src/', import.meta.url);

/** Roles without a contrast requirement (section C.4): decorative or exempt, never informative. */
const EXEMPT_ROLES: ReadonlySet<string> = new Set([
  'color-border-subtle', // decorative dividers and the popover edge only
  'color-disabled-border', // disabled controls are exempt (WCAG 1.4.3, 1.4.11); used only while pending
]);

function luminance(hex: string): number {
  const channel = (offset: number): number => {
    const value = Number.parseInt(hex.slice(offset, offset + 2), 16) / 255;
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5);
}

function contrast(first: string, second: string): number {
  const [high, low] = [luminance(first), luminance(second)].sort((a, b) => b - a) as [number, number];
  return (high + 0.05) / (low + 0.05);
}

/** The declarations of the rule that starts at `opening` and ends at `closing`. */
function ruleBody(opening: string, closing: string): string {
  const start = tokensCss.indexOf(opening);
  assert.ok(start >= 0, `no rule ${JSON.stringify(opening)} in tokens.css`);
  const end = tokensCss.indexOf(closing, start + opening.length);
  assert.ok(end > start, `rule ${JSON.stringify(opening)} is not closed`);
  return tokensCss.slice(start + opening.length, end);
}

/** `--hr-name: value;` pairs of a rule body, comments removed. */
function declarations(body: string): Map<string, string> {
  const text = body.replace(/\/\*[\s\S]*?\*\//g, '');
  return new Map([...text.matchAll(/--hr-([a-z0-9-]+):\s*([^;]+);/g)].map((match) => [match[1] ?? '', (match[2] ?? '').replace(/\s+/g, ' ').trim()]));
}

const primitives = new Map([...ruleBody(':root {', '\n}').matchAll(/--hr-([a-z]+-\d+):\s*(#[0-9a-f]{6});/g)].map((match) => [match[1] ?? '', match[2] ?? '']));
const THEMES = {
  dark: declarations(ruleBody(":root,\n:root[data-theme='dark'] {", '\n}')),
  light: declarations(ruleBody(":root[data-theme='light'] {", '\n}')),
} as const;
const systemLight = declarations(ruleBody("@media (prefers-color-scheme: light) {\n  :root[data-theme='system'] {", '\n  }'));

/** The hex value of role `name` (without `--hr-`) in a theme: it names a primitive. */
function roleHex(theme: Map<string, string>, name: string): string {
  const value = theme.get(name);
  assert.ok(value !== undefined, `no role --hr-${name}`);
  const primitive = /^var\(--hr-([a-z]+-\d+)\)$/.exec(value)?.[1];
  assert.ok(primitive !== undefined, `--hr-${name} is ${value}, not a primitive`);
  const hex = primitives.get(primitive);
  assert.ok(hex !== undefined, `--hr-${name} names the missing primitive --hr-${primitive}`);
  return hex;
}

/** The roles whose value is a colour primitive (not a shadow, an alpha backdrop or a scheme). */
function colourRoles(theme: Map<string, string>): string[] {
  return [...theme].filter(([, value]) => /^var\(--hr-[a-z]+-\d+\)$/.test(value)).map(([name]) => name);
}

// The rows of section C.3: | # | kind | use | `fg` | `bg` | dark:1 | light:1 | required:1 |
const rows = [...designDocument.matchAll(/^\| (\d+) \| (text|non-text) \| [^|]+ \| `([a-z0-9-]+)` \| `([a-z0-9-]+)` \| ([\d.]+):1 \| ([\d.]+):1 \| ([\d.]+):1 \|$/gm)].map((row) => ({
  row: row[1] ?? '',
  kind: row[2] ?? '',
  foreground: row[3] ?? '',
  background: row[4] ?? '',
  dark: Number(row[5]),
  light: Number(row[6]),
  required: Number(row[7]),
}));

// ==================== TOKEN FILE TESTS ====================

describe('design tokens', () => {
  test('givenDesignDocument_whenTokensBlockExtracted_thenEqualsTokensCss', () => {
    // Given
    const section = designDocument.slice(designDocument.indexOf('### C.1 `tokens.css`'));
    const block = /```css\n([\s\S]*?)```/.exec(section)?.[1];

    // When / Then
    assert.ok(block, 'no css block in section C.1');
    assert.equal(tokensCss, block);
  });

  test('givenBothThemes_whenRolesCompared_thenSameRolesAndEachColourRoleNamesAnExistingPrimitive', () => {
    // Given / When
    const dark = [...THEMES.dark.keys()].sort();
    const light = [...THEMES.light.keys()].sort();

    // Then
    assert.deepEqual(dark, light);
    assert.ok(dark.length >= 50, `only ${dark.length} roles`);
    for (const theme of Object.values(THEMES)) {
      for (const name of colourRoles(theme)) {
        roleHex(theme, name);
      }
    }
  });

  test('givenSystemThemeOnALightDevice_whenComparedWithLight_thenExactlyTheLightRolesAndScheme', () => {
    // Then: the duplicated block cannot drift from the chosen light theme
    assert.deepEqual([...systemLight], [...THEMES.light]);
    const scheme = (body: string): string | undefined => /color-scheme:\s*([a-z ]+);/.exec(body)?.[1];
    assert.equal(scheme(ruleBody(":root,\n:root[data-theme='dark'] {", '\n}')), 'dark');
    assert.equal(scheme(ruleBody(":root[data-theme='light'] {", '\n}')), 'light');
    assert.equal(scheme(ruleBody("@media (prefers-color-scheme: light) {\n  :root[data-theme='system'] {", '\n  }')), 'light');
  });

  test('givenTokensCss_whenThemeSelectorsRead_thenDarkIsTheRootDefaultAndNoOtherThemeSelectorExists', () => {
    // Given
    const selectors = [...tokensCss.replace(/\/\*[\s\S]*?\*\//g, '').matchAll(/([^{};]+)\{/g)].map((match) => (match[1] ?? '').trim().replace(/\s+/g, ' '));

    // Then: a document without data-theme (global-error.tsx) or with an unknown value is dark
    assert.deepEqual(selectors, [
      ':root',
      ":root, :root[data-theme='dark']",
      ":root[data-theme='light']",
      '@media (prefers-color-scheme: light)',
      ":root[data-theme='system']",
      '@media (prefers-reduced-motion: no-preference)',
      ':root',
    ]);
  });
});

// ==================== CONTRAST TESTS ====================

describe('contrast of both themes', () => {
  test('givenContrastTable_whenRecomputedFromTokensForBothThemes_thenEveryRowHoldsAndMeetsAa', () => {
    // Given
    assert.equal(rows.length, 83);

    // When / Then
    for (const row of rows) {
      assert.equal(row.required, row.kind === 'text' ? 4.5 : 3, `row ${row.row}: the requirement of ${row.kind}`);
      for (const [name, stated] of [['dark', row.dark], ['light', row.light]] as const) {
        const theme = THEMES[name];
        const computed = contrast(roleHex(theme, row.foreground), roleHex(theme, row.background));
        assert.ok(Math.abs(computed - stated) < 0.006, `row ${row.row}, ${name}: ${computed.toFixed(3)} is not ${stated}`);
        assert.ok(computed >= row.required, `row ${row.row}, ${name}: ${computed.toFixed(2)} is below ${row.required}:1`);
      }
    }
  });

  test('givenEveryColourRole_whenLookedUpInTheContrastTable_thenInARowOrExempt', () => {
    // Given
    const measured = new Set(rows.flatMap((row) => [row.foreground, row.background]));

    // When
    const unmeasured = colourRoles(THEMES.dark).filter((name) => !measured.has(name) && !EXEMPT_ROLES.has(name));

    // Then
    assert.deepEqual(unmeasured, []);
  });

  test('givenContrastTable_whenRowNumbersRead_thenNumberedFromOneInOrder', () => {
    // Then
    assert.deepEqual(rows.map((row) => Number(row.row)), Array.from({ length: rows.length }, (_, index) => index + 1));
  });
});

// ==================== FLOATING LAYERS ====================

describe('floating layers', () => {
  const LAYERS: ReadonlyArray<readonly [string, string]> = [
    ['components/ConfirmDialog/ConfirmDialog.module.css', '.dialog'],
    ['components/IdleWarning/IdleWarning.module.css', '.dialog'],
    ['components/OrganizationSwitcher/OrganizationSwitcher.module.css', '.list'],
  ];

  test('givenDialogsAndPopovers_whenStylesheetsRead_thenOnTheOverlaySurface', () => {
    // When: the background of each layer's rule
    const backgrounds = LAYERS.map(([file, selector]) => {
      const css = readFileSync(new URL(file, SOURCE), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
      const body = new RegExp(`(?:^|\\n)\\${selector}\\s*\\{([^}]*)\\}`).exec(css)?.[1] ?? '';
      return /background:\s*([^;]+);/.exec(body)?.[1]?.trim();
    });

    // Then
    assert.deepEqual(backgrounds, LAYERS.map(() => 'var(--hr-color-surface-overlay)'));
  });

  test('givenDarkTheme_whenOverlayComparedWithThePageAndTheHoverFill_thenDistinctFromBoth', () => {
    // Given / When: a dialog over the page and a hovered item inside a popover
    const overlay = roleHex(THEMES.dark, 'color-surface-overlay');

    // Then: the overlay is raised above the page (B's elevation by luminance), and a popover item's
    // hover fill is visible on it
    assert.ok(luminance(overlay) > luminance(roleHex(THEMES.dark, 'color-page')));
    assert.notEqual(overlay, roleHex(THEMES.dark, 'color-surface-sunken'));
    assert.equal(roleHex(THEMES.light, 'color-surface-overlay'), roleHex(THEMES.light, 'color-page'));
  });
});

// ==================== NO COLOUR OUTSIDE THE TOKENS ====================

describe('colour values outside tokens.css', () => {
  // Hex, functional and named colours; system colours (Canvas, Highlight…) and currentColor are allowed.
  const COLOUR = /#[0-9a-fA-F]{3,8}\b|\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch|color|color-mix|light-dark)\(|:\s*(?:white|black|red|green|blue|gray|grey|silver|navy|orange|yellow|purple)\b/;

  test('givenEveryStylesheetButTokens_whenScanned_thenNoColourValue', () => {
    // Given
    const files = readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter((file) => file.endsWith('.css') && !file.endsWith('tokens.css'));
    assert.ok(files.length > 30, `only ${files.length} stylesheets`);

    // When
    const found = files.flatMap((file) =>
      readFileSync(new URL(file, SOURCE), 'utf8')
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .split('\n')
        .filter((line) => COLOUR.test(line))
        .map((line) => `${file}: ${line.trim()}`),
    );

    // Then
    assert.deepEqual(found, []);
  });

  test('givenEveryComponentSource_whenScanned_thenNoColourAttributeOrInlineColour', () => {
    // Given
    const files = readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter((file) => /\.(tsx|ts)$/.test(file) && !file.endsWith('.gen.ts'));

    // When: SVG fill/stroke attributes with a literal, or a colour literal in a string
    const found = files.flatMap((file) =>
      readFileSync(new URL(file, SOURCE), 'utf8')
        .split('\n')
        .filter((line) => /\b(?:fill|stroke|color)=["'{](?!["']?(?:currentColor|none)\b)/.test(line) || /['"`]#[0-9a-fA-F]{3,8}['"`]/.test(line))
        .map((line) => `${file}: ${line.trim()}`),
    );

    // Then
    assert.deepEqual(found, []);
  });
});
