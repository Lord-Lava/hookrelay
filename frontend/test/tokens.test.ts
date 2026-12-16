import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

// The dashboard's colours and font stacks come from the brand registry (maintainer decision MW-Q24,
// brand/README.md): src/styles/tokens.generated.css is written by scripts/build-brand.py (CI's
// --check fails when it is not current) and holds the colour primitives, both font stacks, the dark,
// light and system theme roles and the dashboard's own names of brand/tokens/legacy-aliases.json.
// src/styles/tokens.css holds what the dashboard owns (space, sizes, type scale, weights, radii,
// motion, the backdrop and the shadows). This test resolves every custom property the dashboard
// reads, in both themes, from those two files alone, and checks it against the registry's resolved
// themes and contrast record (brand/generated/tokens.json), so the stylesheets the browser gets and
// the registry cannot disagree. Colour values exist only in these two files (decision #71).

const STYLES = new URL('../src/styles/', import.meta.url);
const SOURCE = new URL('../src/', import.meta.url);
const generatedCss = readFileSync(new URL('tokens.generated.css', STYLES), 'utf8');
const ownCss = readFileSync(new URL('tokens.css', STYLES), 'utf8');
const registry = JSON.parse(readFileSync(new URL('../../brand/generated/tokens.json', import.meta.url), 'utf8')) as {
  themes: Record<'dark' | 'light', Record<string, string>>;
  contrast: ReadonlyArray<{ foreground: string; background: string; minimum: number; use: string; dark: number; light: number }>;
};
const aliasFile = JSON.parse(readFileSync(new URL('../../brand/tokens/legacy-aliases.json', import.meta.url), 'utf8')) as {
  aliases: Record<string, string>;
};

/** Roles without a contrast requirement (WCAG 1.4.3 and 1.4.11): decorative or disabled, never informative. */
const EXEMPT_ROLES: ReadonlySet<string> = new Set([
  'color.border.subtle', // decorative dividers and the popover edge only
  'color.disabled.border', // disabled controls are exempt; used only while pending
]);

const DARK_RULE = ":root,\n:root[data-theme='dark'] {";
const LIGHT_RULE = ":root[data-theme='light'] {";
const SYSTEM_RULE = "@media (prefers-color-scheme: light) {\n  :root[data-theme='system'] {";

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

function withoutComments(css: string): string {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

/** The declarations of the rule of `css` that starts at `opening` (the `from`-th such rule) and ends at `closing`. */
function ruleBody(css: string, opening: string, closing: string, from = 0): string {
  let start = -1;
  for (let index = 0; index <= from; index += 1) {
    start = css.indexOf(opening, start + 1);
    assert.ok(start >= 0, `no rule ${JSON.stringify(opening)} number ${from + 1}`);
  }
  const end = css.indexOf(closing, start + opening.length);
  assert.ok(end > start, `rule ${JSON.stringify(opening)} is not closed`);
  return css.slice(start + opening.length, end);
}

/** `--hr-name: value;` pairs of a rule body. */
function declarations(body: string): Map<string, string> {
  return new Map([...withoutComments(body).matchAll(/--hr-([a-z0-9-]+):\s*([^;]+);/g)].map((match) => [match[1] ?? '', (match[2] ?? '').replace(/\s+/g, ' ').trim()]));
}

const generated = {
  primitives: declarations(ruleBody(generatedCss, ':root {', '\n}')),
  dark: declarations(ruleBody(generatedCss, DARK_RULE, '\n}')),
  light: declarations(ruleBody(generatedCss, LIGHT_RULE, '\n}')),
  system: declarations(ruleBody(generatedCss, SYSTEM_RULE, '\n  }')),
  aliases: declarations(ruleBody(generatedCss, ':root {', '\n}', 1)),
};
const own = {
  root: declarations(ruleBody(ownCss, ':root {', '\n}')),
  dark: declarations(ruleBody(ownCss, DARK_RULE, '\n}')),
  light: declarations(ruleBody(ownCss, LIGHT_RULE, '\n}')),
  system: declarations(ruleBody(ownCss, SYSTEM_RULE, '\n  }')),
};
type Theme = 'dark' | 'light';
const THEMES: readonly Theme[] = ['dark', 'light'];

/** The declared value of `--hr-<name>` in a theme, as the browser's cascade on <html> finds it. */
function declared(name: string, theme: Theme): string | undefined {
  return own[theme].get(name) ?? generated[theme].get(name) ?? generated.aliases.get(name) ?? own.root.get(name) ?? generated.primitives.get(name);
}

/** The colour of `--hr-<name>` in a theme, following var() references; undefined when it is not a colour. */
function colour(name: string, theme: Theme): string | undefined {
  let value = declared(name, theme);
  for (let depth = 0; value !== undefined && depth < 8; depth += 1) {
    if (/^#[0-9a-f]{6}$/.test(value)) return value;
    const reference = /^var\(--hr-([a-z0-9-]+)\)$/.exec(value)?.[1];
    if (reference === undefined) return undefined;
    value = declared(reference, theme);
  }
  return undefined;
}

/** The registry role (`color.surface.page`) that the dashboard's `--hr-<name>` reads, if any. */
function roleOf(name: string): string | undefined {
  const alias = aliasFile.aliases[name];
  if (alias !== undefined) return alias;
  return Object.keys(registry.themes.dark).find((role) => role.replaceAll('.', '-') === name);
}

/** Every `var(--hr-…)` the dashboard's stylesheets and components read, with one file that reads it;
 * a component's own property (`--hr-truncate-width`, set per column by the lists) is left out. */
function referencedProperties(): Map<string, string> {
  const files = readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter(
    (file) => /\.(css|tsx|ts)$/.test(file) && !file.startsWith('styles/tokens') && !file.endsWith('.gen.ts'),
  );
  const texts = files.map((file) => [file, withoutComments(readFileSync(new URL(file, SOURCE), 'utf8'))] as const);
  const componentOwn = new Set(texts.flatMap(([, text]) => [...text.matchAll(/(?:^|[;{\s])--hr-([a-z0-9-]+):/g)].map((match) => match[1] ?? '')));
  const found = new Map<string, string>();
  for (const [file, text] of texts) {
    for (const match of text.matchAll(/var\(--hr-([a-z0-9-]+)/g)) {
      const name = match[1] ?? '';
      if (!componentOwn.has(name) && !found.has(name)) found.set(name, file);
    }
  }
  return found;
}

// ==================== GENERATED STYLESHEET TESTS ====================

describe('the registry stylesheet', () => {
  test('givenGeneratedStylesheet_whenRolesResolved_thenEqualTheRegistryThemesInBothThemes', () => {
    for (const theme of THEMES) {
      // Given
      const roles = Object.entries(registry.themes[theme]);
      assert.ok(roles.length >= 60, `only ${roles.length} registry roles`);

      // When / Then
      for (const [role, hex] of roles) {
        assert.equal(colour(role.replaceAll('.', '-'), theme), hex, `${theme}: ${role}`);
      }
    }
  });

  test('givenLegacyAliases_whenResolved_thenEachReadsItsRegistryRoleInBothThemes', () => {
    // Given
    const aliases = Object.entries(aliasFile.aliases);
    assert.ok(aliases.length >= 30, `only ${aliases.length} aliases`);

    for (const [name, role] of aliases) {
      // Then: declared once, on :root after the themes, and resolving like the role
      assert.equal(generated.aliases.get(name), `var(--hr-${role.replaceAll('.', '-')})`, name);
      for (const theme of THEMES) {
        assert.equal(colour(name, theme), registry.themes[theme][role], `${theme}: --hr-${name}`);
      }
    }
  });

  test('givenSystemThemeOnALightDevice_whenComparedWithLight_thenExactlyTheLightRolesAndScheme', () => {
    // Then: the duplicated blocks cannot drift from the chosen light theme, in either file
    assert.deepEqual([...generated.system], [...generated.light]);
    assert.deepEqual([...own.system], [...own.light]);
    for (const css of [generatedCss, ownCss]) {
      const scheme = (body: string): string | undefined => /color-scheme:\s*([a-z ]+);/.exec(body)?.[1];
      assert.equal(scheme(ruleBody(css, DARK_RULE, '\n}')), 'dark');
      assert.equal(scheme(ruleBody(css, LIGHT_RULE, '\n}')), 'light');
      assert.equal(scheme(ruleBody(css, SYSTEM_RULE, '\n  }')), 'light');
    }
  });

  test('givenBothStylesheets_whenThemeSelectorsRead_thenDarkIsTheRootDefaultAndNoOtherThemeSelectorExists', () => {
    // Given
    const selectors = (css: string): string[] => [...withoutComments(css).matchAll(/([^{};]+)\{/g)].map((match) => (match[1] ?? '').trim().replace(/\s+/g, ' '));

    // Then: a document without data-theme (global-error.tsx) or with an unknown value is dark
    const themes = [":root, :root[data-theme='dark']", ":root[data-theme='light']", '@media (prefers-color-scheme: light)', ":root[data-theme='system']"];
    assert.deepEqual(selectors(generatedCss), [':root', ...themes, ':root']);
    assert.deepEqual(selectors(ownCss), [':root', ...themes, '@media (prefers-reduced-motion: no-preference)', ':root']);
  });

  test('givenDashboardStylesheet_whenRead_thenNoColourPrimitiveRoleOrFontStackOfItsOwn', () => {
    // Given: everything the registry provides
    const owned = [...own.root.keys(), ...own.dark.keys(), ...own.light.keys()];

    // Then: only the backdrop and the shadows are colours the dashboard owns (values a surface owns)
    assert.deepEqual(
      owned.filter((name) => generated.primitives.has(name) || /^(?:color-.*|status-.*|focus-ring-color|banner-link)$/.test(name)),
      ['color-backdrop', 'color-backdrop'],
    );
    assert.deepEqual([...own.dark.keys()].sort(), ['color-backdrop', 'shadow-dialog', 'shadow-popover']);
    assert.deepEqual([...own.light.keys()].sort(), ['color-backdrop', 'shadow-dialog', 'shadow-popover']);
    for (const name of owned) {
      assert.equal(generated.primitives.has(name) || generated.dark.has(name) || generated.aliases.has(name), false, `--hr-${name} is the registry's`);
    }
  });

  test('givenDashboardStylesheet_whenScannedForColourLiterals_thenNoneButPureBlack', () => {
    // Given: the backdrop and the shadows tint with the registry's colours through var(), so a
    // palette change in brand/tokens/ reaches them; only black, which no palette defines, is literal
    const css = withoutComments(ownCss);

    // When
    const literals = [...css.matchAll(/#[0-9a-fA-F]{3,8}\b|\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch|color)\([^)]*\)/g)]
      .map((match) => match[0])
      .filter((literal) => !/^rgb\(0 0 0 \/ 0?\.\d+\)$/.test(literal));

    // Then
    assert.deepEqual(literals, []);
  });

  test('givenDashboardThemeBlocks_whenTheirReferencesLookedUp_thenEachIsARegistryColour', () => {
    for (const theme of THEMES) {
      // Given
      const references = [...own[theme].values()].flatMap((value) => [...value.matchAll(/var\(--hr-([a-z0-9-]+)\)/g)].map((match) => match[1] ?? ''));

      // Then: every colour the backdrop and the shadows mix comes from tokens.generated.css
      assert.ok(references.length >= 2, `${theme}: only ${references.length} registry references`);
      for (const name of references) {
        assert.ok(colour(name, theme) !== undefined && !own[theme].has(name), `${theme}: --hr-${name} is not a registry colour`);
      }
    }
  });

  test('givenEveryCustomPropertyTheDashboardReads_whenLookedUp_thenDefinedInBothThemes', () => {
    // Given
    const referenced = referencedProperties();
    assert.ok(referenced.size > 60, `only ${referenced.size} properties read`);

    // When: a property no stylesheet defines (a typo, or a name the registry dropped)
    const undefinedProperties = [...referenced].filter(([name]) => THEMES.some((theme) => declared(name, theme) === undefined));

    // Then
    assert.deepEqual(undefinedProperties, []);
  });

  test('givenDashboardSources_whenScanned_thenNoRoleOfTheMarketingFiguresRead', () => {
    // Given: registry roles of the marketing site's figures whose names a dense interface could take
    // for its own. The sunken plate is neutral-1000 on dark, almost the page (1.05:1, design C.4), so
    // the dashboard's code, JSON, skeleton and hover fills read --hr-color-surface-hover instead.
    const FIGURE_ROLES = ['color-surface-sunken', 'color-surface-plate', 'color-surface-instrument', 'color-surface-module'];

    // When
    const read = FIGURE_ROLES.filter((name) => referencedProperties().has(name));

    // Then
    assert.deepEqual(read, []);
  });
});

// ==================== CONTRAST TESTS ====================

describe('contrast of both themes', () => {
  test('givenEveryColourRoleTheDashboardReads_whenLookedUpInTheContrastRecord_thenInAPairOrExempt', () => {
    // Given
    const measured = new Set(registry.contrast.flatMap((pair) => [pair.foreground, pair.background]));
    const roles = [...referencedProperties().keys()].filter((name) => colour(name, 'dark') !== undefined && !/^[a-z]+-\d+$/.test(name) && name !== 'color-backdrop');

    // When
    const unmeasured = roles.filter((name) => {
      const role = roleOf(name);
      return role === undefined || (!measured.has(role) && !EXEMPT_ROLES.has(role));
    });

    // Then
    assert.ok(roles.length >= 40, `only ${roles.length} colour roles read`);
    assert.deepEqual(unmeasured, []);
  });

  test('givenContrastRecord_whenRecomputedFromTheStylesheets_thenEveryPairHoldsAndMeetsItsMinimum', () => {
    // Given
    assert.ok(registry.contrast.length >= 131, `only ${registry.contrast.length} pairs`);

    for (const pair of registry.contrast) {
      for (const theme of THEMES) {
        // When: from the stylesheets the browser gets, not from the registry's own numbers
        const foreground = colour(pair.foreground.replaceAll('.', '-'), theme);
        const background = colour(pair.background.replaceAll('.', '-'), theme);
        assert.ok(foreground !== undefined && background !== undefined, `${pair.use}: not resolved in ${theme}`);
        const computed = contrast(foreground, background);

        // Then
        assert.ok(Math.abs(computed - pair[theme]) < 0.006, `${pair.use}, ${theme}: ${computed.toFixed(3)} is not ${pair[theme]}`);
        assert.ok(computed >= pair.minimum, `${pair.use}, ${theme}: ${computed.toFixed(2)} is below ${pair.minimum}:1`);
      }
    }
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
      const css = withoutComments(readFileSync(new URL(file, SOURCE), 'utf8'));
      const body = new RegExp(`(?:^|\\n)\\${selector}\\s*\\{([^}]*)\\}`).exec(css)?.[1] ?? '';
      return /background:\s*([^;]+);/.exec(body)?.[1]?.trim();
    });

    // Then
    assert.deepEqual(backgrounds, LAYERS.map(() => 'var(--hr-color-surface-overlay)'));
  });

  test('givenDarkTheme_whenOverlayComparedWithThePageAndTheHoverFill_thenDistinctFromBoth', () => {
    // Given / When: a dialog over the page and a hovered item inside a popover
    const overlay = colour('color-surface-overlay', 'dark') ?? '';

    // Then: the overlay is raised above the page (elevation by luminance), and a popover item's
    // hover fill is visible on it
    assert.ok(luminance(overlay) > luminance(colour('color-page', 'dark') ?? ''));
    assert.notEqual(overlay, colour('color-surface-hover', 'dark'));
    assert.equal(colour('color-surface-overlay', 'light'), colour('color-page', 'light'));
  });
});

// ==================== NO COLOUR OUTSIDE THE TOKENS ====================

describe('colour values outside the token stylesheets', () => {
  // Hex, functional and named colours; system colours (Canvas, Highlight…) and currentColor are allowed.
  const COLOUR = /#[0-9a-fA-F]{3,8}\b|\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch|color|color-mix|light-dark)\(|:\s*(?:white|black|red|green|blue|gray|grey|silver|navy|orange|yellow|purple)\b/;
  const TOKEN_FILES = new Set(['styles/tokens.css', 'styles/tokens.generated.css']);

  test('givenEveryStylesheetButTheTokens_whenScanned_thenNoColourValue', () => {
    // Given
    const files = readdirSync(SOURCE, { recursive: true, encoding: 'utf8' }).filter((file) => file.endsWith('.css') && !TOKEN_FILES.has(file));
    assert.ok(files.length > 30, `only ${files.length} stylesheets`);

    // When
    const found = files.flatMap((file) =>
      withoutComments(readFileSync(new URL(file, SOURCE), 'utf8'))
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
