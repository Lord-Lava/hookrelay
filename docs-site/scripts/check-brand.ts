// The brand check (decision D-DD29 of docs/DEVELOPER_DOCS_PLAN.md, 2026-12-11): the product name
// and every brand-bearing identifier live in src/brand.ts only, so a rebrand changes one file.
//
// Usage (from docs-site/): node scripts/check-brand.ts
//
// The names it looks for come from the brand module itself, so the check keeps guarding whatever
// the brand is: the current product name, short name and domain, and the name and domain that the
// contract sources still use (brand.contractSources), which must not leak into docs-site/ either.
// Two passes, both derived from the brand module:
//   1. A name of several words (split at capitals, spaces or hyphens) matches in any letter case
//      with the words joined directly or by a hyphen, underscore, dot, asterisk, space,
//      non-breaking space, soft hyphen, zero-width character, line break, <wbr>, an empty inline
//      element (<span></span>) or any named HTML entity (&ZeroWidthSpace;, &NoBreak;); the text
//      is normalised first, so numeric entities (&#x52;), source escapes (\u0052, \u{52}), JSX
//      spacers ({' '}) and names split across lines are caught too. Here a name is not matched
//      inside a longer word.
//   2. The canonical joined forms (PascalCase, camelCase, all lower case, all upper case) match
//      case-sensitively inside identifiers, at a camelCase boundary: for a product AcmeWidget,
//      useAcmeWidget, AcmeWidgetClient and acmewidgetSdk are caught; a form followed by a
//      lower-case letter is not (a longer word).
//
// Fails on a match in any docs-site/ file other than src/brand.ts, the lock files and ALLOWLIST.
// Generated and installed trees (node_modules/, dist/, build/, .astro/, the Playwright reports) are
// skipped. Wire contracts that contain a name are spelled in brand.ts's wireContract only.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { brand } from '../src/brand.ts';
import { SITE_ROOT, report } from './lib/paths.ts';

export interface BrandNames {
  /** Product names, split into words at capitals, spaces and hyphens. */
  names: readonly string[];
  /** Registrable domains. */
  domains: readonly string[];
}

/** The brand fields the check reads (any brand, not only the current one's literal types). */
export interface BrandSource {
  productName: string;
  shortName: string;
  domain: string;
  contractSources: { productName: string; domain: string };
}

/** The current brand and the contract sources' spelling. */
export function brandNames(source: BrandSource = brand): BrandNames {
  return {
    names: [...new Set([source.productName, source.shortName, source.contractSources.productName])],
    domains: [...new Set([source.domain, source.contractSources.domain])],
  };
}

/** Files that are allowed to name the brand, each with its reason. */
export const ALLOWLIST: Readonly<Record<string, string>> = {
  'src/brand.ts': 'the brand module itself (D-DD29)',
};

const SKIPPED_DIRECTORIES = new Set(['node_modules', 'dist', 'build', '.astro', 'test-results', 'playwright-report']);
// Between two words of a name: separators (with the Unicode hyphens and dashes U+2010 to U+2015),
// opening and closing tags, HTML and JSX comments, and named entities. A comment ends at its first
// terminator, so text between two comments never joins.
const JOINER = String.raw`(?:[-_.*\s\u00a0\u00ad\u200b-\u200d\u2010-\u2015\u2060]|</?[a-z][a-z0-9.]*\b[^<>]*>|<!--(?:(?!-->)[\s\S])*-->|\{\s*/\*(?:(?!\*/)[\s\S])*\*/\s*\}|&[A-Za-z][A-Za-z0-9]*;)*`;

function escape(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function words(name: string): string[] {
  return name.split(/[\s-]+|(?<=[a-z0-9])(?=[A-Z])/).filter(Boolean);
}

/** The canonical joined forms of a name: PascalCase, camelCase, lower case and upper case. */
export function canonicalForms(name: string): string[] {
  const parts = words(name);
  const pascal = parts.map((part) => part[0]!.toUpperCase() + part.slice(1)).join('');
  const camel = pascal[0]!.toLowerCase() + pascal.slice(1);
  return [...new Set([pascal, camel, pascal.toLowerCase(), pascal.toUpperCase()])];
}

/**
 * The patterns of both passes: one case-insensitive pattern for every spelling of every name and
 * domain at word boundaries, and one case-sensitive pattern for the canonical forms of every name
 * inside identifiers.
 */
export function brandPatterns(names: BrandNames = brandNames()): RegExp[] {
  const alternatives = [
    ...names.domains.map((domain) => domain.split('.').map((label) => words(label).map(escape).join(JOINER)).join(String.raw`\s*\.\s*`)),
    ...names.names.map((name) => words(name).map(escape).join(JOINER)),
  ];
  // A form that starts with a capital may follow anything (useAcmeWidget); one that starts with a
  // lower-case letter must not follow a letter (myacmewidget). Neither may run on into a
  // lower-case letter (a longer word), but may into a capital or a digit (AcmeWidgetClient).
  const forms = names.names.flatMap(canonicalForms).map((form) =>
    (/^\p{Lu}/u.test(form) ? '' : '(?<!\\p{L})') + escape(form));
  return [
    new RegExp(`(?<![\\p{L}\\p{N}])(?:${alternatives.join('|')})(?![\\p{L}\\p{N}])`, 'giu'),
    new RegExp(`(?:${forms.join('|')})(?!\\p{Ll})`, 'gu'),
  ];
}

const ENTITIES: Record<string, string> = { nbsp: '\u00a0', shy: '\u00ad', amp: '&', zwsp: '\u200b', zwj: '\u200d', zwnj: '\u200c' };

/** The character of a numeric reference, or the reference itself when it names no code point. */
function character(codePoint: number, reference: string): string {
  return Number.isInteger(codePoint) && codePoint > 0 && codePoint <= 0x10ffff ? String.fromCodePoint(codePoint) : reference;
}

/**
 * The text with Java and JavaScript source escapes and HTML entities decoded, JSX string spacers
 * ({' '}, {" "}, {`-`}) replaced by their content and invisible characters removed. Newlines are
 * kept, so line numbers stay right. The decoding is deliberately generous (several passes, a missing
 * `;` accepted): the check may see a spelling the browser would not, never miss one it would show; a
 * reference beyond U+10FFFF stays as written.
 */
export function normalise(text: string): string {
  return text
    // Java and JavaScript source escapes (\u200b, \u{57}); a control character stays as written.
    .replace(/\\u\{([0-9a-f]{1,6})\}|\\u([0-9a-f]{4})/gi, (match, braced: string | undefined, plain: string | undefined) => {
      const codePoint = Number.parseInt(braced ?? plain ?? '', 16);
      return codePoint >= 0x20 ? character(codePoint, match) : match;
    })
    .replace(/&#x([0-9a-f]+);?/gi, (match, hex: string) => character(Number.parseInt(hex, 16), match))
    .replace(/&#(\d+);?/g, (match, decimal: string) => character(Number(decimal), match))
    .replace(/&([a-z]+);/gi, (match, name: string) => {
      const key = name.toLowerCase();
      return Object.hasOwn(ENTITIES, key) ? ENTITIES[key]! : match;
    })
    .replace(/\{\s*(['"`])([^'"`\n]*)\1\s*\}/g, '$2')
    .replace(/[\u00ad\u200b-\u200d\u2060\ufeff]/g, '');
}

export function sourceFiles(root: string): string[] {
  const files: string[] = [];
  const visit = (directory: string) => {
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
      if (entry.isDirectory()) {
        if (!SKIPPED_DIRECTORIES.has(entry.name) && entry.name !== '.git') visit(path.join(directory, entry.name));
      } else if (entry.isFile()) {
        files.push(path.relative(root, path.join(directory, entry.name)).split(path.sep).join('/'));
      }
    }
  };
  visit(root);
  return files.sort();
}

/** Every match of the brand in a text, with its line number; overlapping matches count once. */
export function findings(text: string, patterns: readonly RegExp[] = brandPatterns()): { line: number; match: string }[] {
  const normalised = normalise(text);
  const matches = patterns.flatMap((pattern) => [...normalised.matchAll(pattern)])
    .sort((left, right) => left.index - right.index || right[0].length - left[0].length);
  const kept: RegExpExecArray[] = [];
  for (const match of matches) {
    const previous = kept.at(-1);
    if (!previous || match.index >= previous.index + previous[0].length) kept.push(match as RegExpExecArray);
  }
  return kept.map((match) => ({
    line: normalised.slice(0, match.index).split('\n').length,
    match: match[0].replace(/\s+/g, ' '),
  }));
}

/** Every non-allowlisted source file's matches. */
export function check(root: string = SITE_ROOT, allowlist: Readonly<Record<string, string>> = ALLOWLIST,
  names: BrandNames = brandNames()): string[] {
  const patterns = brandPatterns(names);
  const violations: string[] = [];
  for (const file of sourceFiles(root)) {
    if (file in allowlist || /(?:^|\/)package-lock\.json$/.test(file)) {
      continue;
    }
    for (const found of findings(readFileSync(path.join(root, file), 'utf8'), patterns)) {
      violations.push(`brand: docs-site/${file}:${found.line}: "${found.match}" outside src/brand.ts (import the brand module instead)`);
    }
  }
  return violations;
}

if (import.meta.main) {
  process.exitCode = report('brand', check());
}
