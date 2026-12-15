// Reads the theme blocks of src/styles/tokens.css and measures WCAG 2.2 contrast between roles
// (used by test/contrast.test.ts and scripts/contrast-report.ts).
import { readFileSync } from 'node:fs';

export type Theme = 'dark' | 'light';

/** Text pairs need 4.5:1, non-text (controls, meaningful strokes, glyphs) 3:1. */
export const PAIRS: readonly { fg: string; bg: string; min: number; use: string }[] = [
  { fg: 'text-primary', bg: 'surface-page', min: 4.5, use: 'body text' },
  { fg: 'text-secondary', bg: 'surface-page', min: 4.5, use: 'lede, secondary text' },
  { fg: 'text-tertiary', bg: 'surface-page', min: 4.5, use: 'notes, captions' },
  { fg: 'text-nav', bg: 'surface-page', min: 4.5, use: 'navigation' },
  { fg: 'text-link', bg: 'surface-page', min: 4.5, use: 'links' },
  { fg: 'text-on-accent', bg: 'accent-fill', min: 4.5, use: 'primary button' },
  { fg: 'text-on-accent', bg: 'accent-fill-hover', min: 4.5, use: 'primary button, hover' },
  { fg: 'border-control', bg: 'surface-page', min: 3, use: 'secondary button edge' },
  { fg: 'focus-ring', bg: 'surface-page', min: 3, use: 'focus ring' },
  { fg: 'text-primary', bg: 'surface-instrument', min: 4.5, use: 'figure labels' },
  { fg: 'text-secondary', bg: 'surface-instrument', min: 4.5, use: 'figure labels, step-marker numbers' },
  { fg: 'text-tertiary', bg: 'surface-instrument', min: 4.5, use: 'figure small text, step-marker rings' },
  { fg: 'text-link', bg: 'surface-instrument', min: 4.5, use: 'replay label, transcript toggle' },
  { fg: 'text-secondary', bg: 'surface-module', min: 4.5, use: 'node labels' },
  { fg: 'text-tertiary', bg: 'surface-module', min: 4.5, use: 'store notes' },
  { fg: 'text-secondary', bg: 'surface-plate', min: 4.5, use: 'store rows, listings' },
  { fg: 'code-key', bg: 'surface-plate', min: 4.5, use: 'listing keys' },
  { fg: 'code-string', bg: 'surface-plate', min: 4.5, use: 'listing strings' },
  { fg: 'code-muted', bg: 'surface-plate', min: 4.5, use: 'listing punctuation' },
  { fg: 'code-status', bg: 'surface-plate', min: 4.5, use: 'response status' },
  { fg: 'status-success', bg: 'surface-instrument', min: 4.5, use: 'Delivered label and glyph' },
  { fg: 'status-warning', bg: 'surface-instrument', min: 3, use: 'retry glyph' },
  { fg: 'status-danger', bg: 'surface-instrument', min: 4.5, use: 'Dead-lettered label and glyph' },
  { fg: 'route', bg: 'surface-instrument', min: 3, use: 'routes' },
  { fg: 'accent-line', bg: 'surface-instrument', min: 3, use: 'replay route' },
  { fg: 'node-edge', bg: 'surface-instrument', min: 3, use: 'node edges' },
  { fg: 'text-tertiary', bg: 'surface-raised', min: 4.5, use: 'footer headings' },
  { fg: 'text-nav', bg: 'surface-raised', min: 4.5, use: 'footer links' },
  { fg: 'text-primary', bg: 'surface-overlay', min: 4.5, use: 'menu' },
  // Review finding R19: the pairs the first record left out.
  { fg: 'text-primary', bg: 'surface-plate', min: 4.5, use: 'listing commands' },
  { fg: 'text-link', bg: 'surface-plate', min: 4.5, use: 'listing shell variables' },
  { fg: 'text-link-hover', bg: 'surface-page', min: 4.5, use: 'links, hover' },
  { fg: 'text-link-hover', bg: 'surface-instrument', min: 4.5, use: 'transcript toggle, hover' },
  { fg: 'surface-instrument', bg: 'status-success', min: 3, use: 'tick inside the Delivered glyph' },
  { fg: 'surface-instrument', bg: 'status-danger', min: 3, use: 'cross inside the Dead-lettered glyph' },
  { fg: 'status-success-border', bg: 'surface-instrument', min: 3, use: 'Delivered pill edge' },
  { fg: 'status-danger-border', bg: 'surface-instrument', min: 3, use: 'Dead-lettered pill edge' },
  { fg: 'status-warning-border', bg: 'surface-page', min: 3, use: 'preview notice edge, illustrative tag edge' },
  { fg: 'text-primary', bg: 'status-warning-bg', min: 4.5, use: 'preview notice' },
  // The sticky header is 94 % page colour over the content beneath; its text is measured on the
  // page colour (above) and on the two most different surfaces that scroll under it.
  { fg: 'text-nav', bg: 'surface-plate', min: 4.5, use: 'header navigation over a listing' },
  { fg: 'text-nav', bg: 'surface-instrument', min: 4.5, use: 'header navigation over a figure' },
  { fg: 'text-primary', bg: 'surface-plate', min: 4.5, use: 'header wordmark over a listing' },
  // The signature lab (src/styles/signature-lab.css).
  { fg: 'status-success', bg: 'status-success-bg', min: 4.5, use: 'signature lab: Accepted verdict and its glyph' },
  { fg: 'status-danger', bg: 'status-danger-bg', min: 4.5, use: 'signature lab: Rejected verdict and its glyph' },
  { fg: 'surface-module', bg: 'status-success', min: 3, use: 'signature lab: tick inside the pass glyph' },
  { fg: 'surface-module', bg: 'status-danger', min: 3, use: 'signature lab: cross inside the fail glyph' },
  { fg: 'status-success', bg: 'surface-module', min: 3, use: 'signature lab: pass glyph of a check' },
  { fg: 'status-danger', bg: 'surface-module', min: 3, use: 'signature lab: fail glyph of a check' },
  { fg: 'text-primary', bg: 'surface-module', min: 4.5, use: 'signature lab: check results, chosen vector' },
  { fg: 'text-primary', bg: 'surface-instrument', min: 4.5, use: 'signature lab: verdict before the first result' },
  { fg: 'status-warning', bg: 'status-warning-bg', min: 4.5, use: 'signature lab: edited tag' },
  { fg: 'code-string', bg: 'surface-sunken', min: 4.5, use: 'signature lab: field text' },
  { fg: 'border-control', bg: 'surface-sunken', min: 3, use: 'signature lab: field edge' },
  { fg: 'accent-line', bg: 'surface-module', min: 3, use: 'signature lab: chosen vector edge' },
  { fg: 'text-primary', bg: 'surface-plate', min: 4.5, use: 'signature lab: dots of the signed content' },
  { fg: 'text-tertiary', bg: 'surface-plate', min: 4.5, use: 'signature lab: signed content labels' },
  { fg: 'status-warning-border', bg: 'surface-plate', min: 3, use: 'signature lab: underline of an edited segment' },
  { fg: 'code-key', bg: 'surface-instrument', min: 4.5, use: 'signature lab: the signed content expression' },
  { fg: 'status-success', bg: 'surface-plate', min: 3, use: 'signature lab: glyph of a matching v1 item' },
  { fg: 'status-danger', bg: 'surface-plate', min: 3, use: 'signature lab: glyph of a differing v1 item' },
  { fg: 'surface-plate', bg: 'status-success', min: 3, use: 'signature lab: tick inside a matching item glyph' },
  { fg: 'surface-plate', bg: 'status-danger', min: 3, use: 'signature lab: cross inside a differing item glyph' },
];

function block(css: string, selector: RegExp): string {
  const match = selector.exec(css);
  if (!match) throw new Error(`tokens.css: no block for ${selector}`);
  const start = css.indexOf('{', match.index) + 1;
  return css.slice(start, css.indexOf('\n}', start));
}

function declarations(text: string): Map<string, string> {
  const map = new Map<string, string>();
  for (const match of text.matchAll(/--hr-([\w-]+):\s*([^;]+);/g)) map.set(match[1] ?? '', (match[2] ?? '').trim());
  return map;
}

export function themes(path = new URL('../src/styles/tokens.css', import.meta.url)): Record<Theme, Map<string, string>> {
  const css = readFileSync(path, 'utf8');
  const primitives = declarations(block(css, /^:root \{/m));
  const dark = declarations(block(css, /^:root,\n:root\[data-theme='dark'\] \{/m));
  const light = declarations(block(css, /^:root\[data-theme='light'\] \{/m));
  return { dark: new Map([...primitives, ...dark]), light: new Map([...primitives, ...light]) };
}

/** Resolves a role (without the --hr-color- prefix) to a #rrggbb value. */
export function resolve(theme: Map<string, string>, role: string): string {
  let value = theme.get(`color-${role}`) ?? theme.get(role);
  for (let depth = 0; value !== undefined && depth < 8; depth += 1) {
    const reference = /^var\(--hr-([\w-]+)\)$/.exec(value);
    if (!reference) break;
    value = theme.get(reference[1] ?? '');
  }
  if (value === undefined || !/^#[0-9a-f]{6}$/i.test(value)) throw new Error(`role ${role} does not resolve to a colour (${value})`);
  return value.toLowerCase();
}

function luminance(hex: string): number {
  const channels = [1, 3, 5].map((index) => Number.parseInt(hex.slice(index, index + 2), 16) / 255)
    .map((c) => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
  return 0.2126 * (channels[0] ?? 0) + 0.7152 * (channels[1] ?? 0) + 0.0722 * (channels[2] ?? 0);
}

export function contrast(first: string, second: string): number {
  const [high, low] = [luminance(first), luminance(second)].sort((a, b) => b - a);
  return ((high ?? 0) + 0.05) / ((low ?? 0) + 0.05);
}
