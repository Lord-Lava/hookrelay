// The claims-register and forbidden-claims checks (docs/DEVELOPER_DOCS_PLAN.md Section 6.4, D-DD11).
//
// Usage (from docs-site/, after the build): node scripts/check-claims.ts [--dist DIR]
//
// Register (claims.json): ids are unique; every claim cites at least one contract pointer that
// resolves (receiving-webhooks.md#<section number>, openapi.yaml#<JSON pointer>, or
// SECURITY.md#<heading slug> for the support page's statements of the security policy); every number in
// a claim's text occurs in the cited contract text; every cited backend test class exists under
// backend/src/test/ (of DOCS_CONTRACT_REF when set); a timing claim cites at least one test; a
// pending claim says why and is used by no page; a page that uses a component is MDX (.mdx), because
// Markdown (.md) renders none (and no built page shows an import as text); a configurable claim (a value deployment
// configuration can change) says "by default"; the pages that use a claim are exactly its `pages`;
// a claim with `since` later than the build's release (DD.4) is not checked against that release's
// contract and must not appear in the build. Forbidden claims: the source pages and the built HTML must not promise more than the
// product does ("exactly once" about delivery, "guaranteed delivery", "real-time", "SLA" and the
// rest of Section 6.4), unless the whole sentence is registered in allowedForbiddenPhrases.
import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parse } from 'yaml';
import { applyBrandTokens } from '../src/brand.ts';
import { inRelease } from '../src/release-filter.ts';
import { MalformedMarkupError, decodeEntities, stripMarkup } from './lib/html.ts';
import { numberedSection } from './lib/markdown.ts';
import { REPO_ROOT, SITE_ROOT, report } from './lib/paths.ts';
import { builtTag, loadPublicSources, readCheckOnlyFile, readPublishedFile, type PublicSources } from './lib/sources.ts';

export interface Claim {
  id: string;
  text: string;
  status: 'published' | 'pending';
  timing: boolean;
  /** The claim states a value that deployment configuration can change: its text says "by default". */
  configurable?: boolean;
  evidence: { contract: string | string[]; tests: string[] };
  pending?: string;
  pages: string[];
  /** The first release whose contract states the claim (X.Y.Z); a build of an earlier release never shows it. */
  since?: string;
}

export interface Register {
  claims: Claim[];
  allowedForbiddenPhrases: string[];
}

export interface Inputs {
  register: Register;
  /** Contract file name (openapi.yaml, receiving-webhooks.md) -> its text. */
  contracts: Record<string, string>;
  /** Simple names of the backend test classes. */
  testClasses: Set<string>;
  /** Page file -> source text. */
  pages: Record<string, string>;
  /** Built HTML file -> its text (tags removed). */
  built: Record<string, string>;
  /** The build's release (null: an unreleased preview); omitted, every claim is in the build. */
  release?: string | null;
}

const DELIVERY_WORDS = /\b(?:deliver\w*|process\w*|receiv\w*|events?|webhooks?|requests?|messages?)\b/i;

/** Forbidden phrases; `context` limits a pattern to sentences about delivery. */
export const FORBIDDEN: readonly { name: string; pattern: RegExp; context?: RegExp }[] = [
  { name: 'exactly once', pattern: /\bexactly[- ]once\b/i, context: DELIVERY_WORDS },
  { name: 'guaranteed delivery', pattern: /\bguarantee(?:d|s)? (?:the )?deliver\w*/i },
  { name: 'never lose', pattern: /\bnever (?:lose|lost|loses)\b/i },
  { name: 'no data loss', pattern: /\bno data loss\b/i },
  { name: '100% delivery or uptime', pattern: /\b100 ?% (?:delivery|uptime)\b/i },
  { name: 'ordered delivery', pattern: /\b(?:delivered in order|in-order delivery|ordered delivery)\b/i },
  { name: 'real-time', pattern: /\breal[- ]?time\b/i },
  { name: 'instant delivery', pattern: /\binstant(?:ly)? deliver\w*/i },
  { name: 'SLA', pattern: /\bSLAs?\b/ },
  { name: 'uptime guarantee', pattern: /\buptime guarantee/i },
  { name: 'production-ready', pattern: /\bproduction[- ]ready\b/i },
  { name: 'fully secure', pattern: /\bfully secure\b/i },
  { name: 'secure as a property', pattern: /\b(?:is|are) (?:completely |totally )?secure\b/i },
  { name: 'zero vulnerabilities', pattern: /\bzero vulnerabilit/i },
  { name: 'vulnerability-free', pattern: /\bvulnerability[- ]free\b/i },
];

/**
 * The sentences of a text: a blank line ends one (the built HTML's block elements become blank
 * lines), and so does a period, question or exclamation mark followed by space.
 */
export function sentences(text: string): string[] {
  return text.split(/\n\s*\n/).flatMap((block) => block.replace(/\s+/g, ' ')
    .split(/(?<=[.!?])\s+(?=[A-Z0-9`<{"'(])/)).map((sentence) => sentence.trim()).filter((sentence) => sentence !== '');
}

/** The forbidden phrases of one text that no registered sentence covers. */
export function forbiddenClaims(text: string, allowed: readonly string[]): string[] {
  const registered = new Set(allowed.map((sentence) => applyBrandTokens(sentence)));
  const problems: string[] = [];
  for (const sentence of sentences(text)) {
    for (const rule of FORBIDDEN) {
      if (rule.pattern.test(sentence) && (!rule.context || rule.context.test(sentence)) && !registered.has(sentence)) {
        problems.push(`"${rule.name}" in: ${sentence}`);
      }
    }
  }
  return problems;
}

/** The text a contract pointer cites, or null when it does not resolve. */
export function resolvePointer(pointer: string, contracts: Record<string, string>): string | null {
  const [file, fragment] = pointer.split('#', 2);
  const text = contracts[file ?? ''];
  if (text === undefined || fragment === undefined) {
    return null;
  }
  if (file === 'receiving-webhooks.md') {
    return /^\d+$/.test(fragment) ? numberedSection(text, Number(fragment)) : null;
  }
  if (file === 'SECURITY.md') {
    // The section under a "## " heading whose slug (lower case, spaces as hyphens) is the fragment.
    const lines = text.split('\n');
    const start = lines.findIndex((line) => line.startsWith('## ')
      && line.slice(3).trim().toLowerCase().replace(/[^a-z0-9 -]/g, '').replace(/ +/g, '-') === fragment);
    if (start < 0) return null;
    const end = lines.findIndex((line, index) => index > start && /^#{1,2} /.test(line));
    return lines.slice(start + 1, end < 0 ? lines.length : end).join('\n').trim();
  }
  if (file === 'openapi.yaml') {
    let value: unknown = parse(text);
    for (const part of fragment.split('/').slice(1).map((key) => key.replaceAll('~1', '/').replaceAll('~0', '~'))) {
      value = value !== null && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    }
    return value === undefined ? null : typeof value === 'string' ? value : JSON.stringify(value);
  }
  return null;
}

/** An import statement of a component that a built page shows as text. */
const LEFTOVER_IMPORT = /\bimport\s+[A-Za-z]\w*\s+from\s+\S*\.astro\b/;

/**
 * What of a Markdown page only MDX would render: component tags such as <Claim> or <Since>, and import
 * lines. Fenced code blocks (also indented, inside a list item) and inline code are left out, so a page can
 * name a component in code.
 */
export function markdownComponents(text: string): string[] {
  const prose = text.replace(/^[ \t]*(```|~~~)[^\n]*\n[\s\S]*?^[ \t]*\1[^\n]*$/gm, '').replace(/`[^`\n]*`/g, '');
  const found = new Set<string>();
  for (const match of prose.matchAll(/<([A-Z][A-Za-z0-9]*)[\s/>]/g)) found.add(`<${match[1]}>`);
  if (/^import\s/m.test(prose)) found.add('an import line');
  return [...found].sort();
}

/** The numbers of a claim: 300, 8, 24, 2xx, 5xx, 1.5. */
export function numbersOf(text: string): string[] {
  return text.match(/\b\d+(?:\.\d+)?(?:xx)?\b/g) ?? [];
}

export function check(inputs: Inputs): string[] {
  const violations: string[] = [];
  const { claims } = inputs.register;
  const ids = claims.map((claim) => claim.id);
  for (const id of ids.filter((id, index) => ids.indexOf(id) !== index)) {
    violations.push(`claims: id ${id} is used twice`);
  }
  const usage = new Map<string, Set<string>>();
  for (const [file, text] of Object.entries(inputs.pages)) {
    for (const match of text.matchAll(/<Claim\s+id="([^"]+)"/g)) {
      const users = usage.get(match[1]!) ?? new Set<string>();
      users.add(file);
      usage.set(match[1]!, users);
    }
  }
  for (const id of usage.keys()) {
    if (!ids.includes(id)) {
      violations.push(`claims: a page uses the unknown claim ${id}`);
    }
  }
  // Plain Markdown renders no component, without a build error: in a .md page (a changelog entry, for
  // example) a <Claim> becomes an empty unknown element, so its list item loses the claim's text, and
  // the import line becomes a visible paragraph. Only .mdx renders components.
  for (const file of Object.keys(inputs.pages).filter((file) => file.endsWith('.md')).sort()) {
    const components = markdownComponents(inputs.pages[file]!);
    if (components.length > 0) {
      violations.push(`claims: ${file} uses ${components.join(' and ')}, but is Markdown (.md), which renders no component; rename it to .mdx`);
    }
  }
  // The same defect as the build shows it, whatever a page's extension: an import line left as text.
  for (const [file, text] of Object.entries(inputs.built)) {
    if (LEFTOVER_IMPORT.test(text)) {
      violations.push(`claims: ${file} shows a component import as text (a page that uses a component must be .mdx)`);
    }
  }
  for (const claim of claims) {
    const label = `claims: ${claim.id}`;
    if (claim.status !== 'published' && claim.status !== 'pending') {
      violations.push(`${label}: status must be published or pending`);
    }
    if (claim.since !== undefined && !/^\d+\.\d+\.\d+$/.test(claim.since)) {
      violations.push(`${label}: since must be a version X.Y.Z`);
      continue;
    }
    // A claim of a later release than the build's (Section 8.3): its evidence is in a later contract,
    // so it is not checked against this one, and the build must not show it (the pages wrap it in
    // <Since>; Astro renders a dropped slot's children anyway, so only this check enforces it).
    if (claim.since !== undefined && inputs.release !== undefined && !inRelease({ since: claim.since }, inputs.release)) {
      const shown = applyBrandTokens(claim.text).replace(/\s+/g, ' ');
      for (const [file, text] of Object.entries(inputs.built)) {
        if (text.replace(/\s+/g, ' ').includes(shown)) violations.push(`${label}: since ${claim.since}, but the build of ${inputs.release} shows it on ${file}`);
      }
      const users = [...(usage.get(claim.id) ?? [])].sort();
      if (JSON.stringify(users) !== JSON.stringify([...claim.pages].sort())) {
        violations.push(`${label}: used by [${users.join(', ')}], but its pages list [${[...claim.pages].sort().join(', ')}]`);
      }
      continue;
    }
    const pointers = Array.isArray(claim.evidence?.contract) ? claim.evidence.contract : [claim.evidence?.contract];
    const cited: string[] = [];
    if (pointers.length === 0 || pointers.some((pointer) => typeof pointer !== 'string' || pointer === '')) {
      violations.push(`${label}: has no contract evidence`);
    }
    for (const pointer of pointers.filter((pointer): pointer is string => typeof pointer === 'string' && pointer !== '')) {
      const text = resolvePointer(pointer, inputs.contracts);
      if (text === null) {
        violations.push(`${label}: contract pointer ${pointer} does not resolve`);
      } else {
        cited.push(text);
      }
    }
    if (cited.length > 0) {
      const contractText = cited.join('\n');
      for (const number of numbersOf(applyBrandTokens(claim.text))) {
        if (!new RegExp(`\\b${number.replace('.', '\\.')}\\b`).test(contractText)) {
          violations.push(`${label}: the value ${number} does not occur in the cited contract text`);
        }
      }
    }
    for (const test of claim.evidence?.tests ?? []) {
      if (!inputs.testClasses.has(test)) {
        violations.push(`${label}: the cited test class ${test} does not exist under backend/src/test/`);
      }
    }
    if (claim.configurable === true && !/\bby default\b|\bconfiguration can change\b/i.test(claim.text)) {
      violations.push(`${label}: a configurable value needs "by default" (or "configuration can change") in its text`);
    }
    if (claim.timing && (claim.evidence?.tests ?? []).length === 0) {
      violations.push(`${label}: a timing claim needs a backend test that proves it`);
    }
    const users = [...(usage.get(claim.id) ?? [])].sort();
    if (claim.status === 'pending') {
      if (!claim.pending) {
        violations.push(`${label}: a pending claim must say what it waits for`);
      }
      for (const user of users) {
        violations.push(`${label}: pending, but ${user} publishes it`);
      }
    } else if (JSON.stringify(users) !== JSON.stringify([...claim.pages].sort())) {
      violations.push(`${label}: used by [${users.join(', ')}], but its pages list [${[...claim.pages].sort().join(', ')}]`);
    }
  }
  for (const [file, text] of [...Object.entries(inputs.pages), ...Object.entries(inputs.built)]) {
    for (const problem of forbiddenClaims(text, inputs.register.allowedForbiddenPhrases)) {
      violations.push(`forbidden claim: ${file}: ${problem}`);
    }
  }
  return violations;
}

const BLOCK_ELEMENTS = new Set(['p', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'li', 'ul', 'ol', 'td', 'th', 'tr', 'table', 'div',
  'section', 'header', 'footer', 'nav', 'aside', 'pre', 'blockquote', 'figure', 'br']);

/**
 * Visible text of built HTML: scripts and styles dropped, block elements turned into paragraph
 * breaks, other tags into spaces (lib/html.ts, which throws MalformedMarkupError on malformed
 * markup), then character references decoded in one pass and non-breaking spaces made spaces.
 */
export function htmlText(html: string): string {
  return decodeEntities(stripMarkup(html, (name) => (BLOCK_ELEMENTS.has(name) ? '\n\n' : ' '))).replaceAll('\u00a0', ' ');
}

function testClasses(sources: PublicSources): Set<string> {
  const ref = process.env.DOCS_CONTRACT_REF?.trim();
  const directory = sources.checkOnly.find((entry) => entry === 'backend/src/test/');
  if (!directory) {
    throw new Error('public-sources.json must list backend/src/test/ as a check-only input');
  }
  const files = ref
    ? execFileSync('git', ['ls-tree', '-r', '--name-only', ref, directory], { cwd: REPO_ROOT, encoding: 'utf8' }).split('\n')
    : walk(path.join(REPO_ROOT, directory));
  return new Set(files.filter((file) => file.endsWith('.java')).map((file) => path.basename(file, '.java')));
}

function walk(directory: string): string[] {
  return existsSync(directory) ? readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile()).map((entry) => path.join(entry.parentPath, entry.name)) : [];
}

/**
 * The visible text of every built page, by path under dist/, and a problem naming each page whose
 * markup cannot be read (the check then fails with the page's name, not a stack trace).
 */
export function readBuilt(dist: string): { built: Record<string, string>; unreadable: string[] } {
  const built: Record<string, string> = {};
  const unreadable: string[] = [];
  for (const file of walk(dist).filter((entry) => entry.endsWith('.html')).sort()) {
    const relative = path.relative(dist, file).split(path.sep).join('/');
    try {
      built[relative] = htmlText(readFileSync(file, 'utf8'));
    } catch (error) {
      if (!(error instanceof MalformedMarkupError)) throw error;
      unreadable.push(`claims: ${relative}: ${error.message}`);
    }
  }
  return { built, unreadable };
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  const sources = loadPublicSources();
  // claims.json is the site's own file; the check-only reader is not needed for it.
  const register = JSON.parse(readFileSync(path.join(SITE_ROOT, 'claims.json'), 'utf8')) as Register;
  const pages = Object.fromEntries(sources.pages.map((page) => [page.file, readFileSync(path.join(REPO_ROOT, page.file), 'utf8')]));
  const { built, unreadable } = readBuilt(values.dist);
  if (Object.keys(built).length === 0 && unreadable.length === 0) {
    return report('claims', [`claims: no built HTML under ${values.dist}; build the site first`]);
  }
  const contracts = {
    'openapi.yaml': readPublishedFile('docs/openapi.yaml', sources),
    'receiving-webhooks.md': readCheckOnlyFile('docs/receiving-webhooks.md', sources),
    // The security policy backs the support page's response targets (published, Section 5.9).
    'SECURITY.md': readPublishedFile('SECURITY.md', sources),
  };
  return report('claims', [...unreadable, ...check({ register, contracts, testClasses: testClasses(sources), pages, built,
    release: builtTag(values.dist) })]);
}

if (import.meta.main) {
  process.exitCode = main();
}
