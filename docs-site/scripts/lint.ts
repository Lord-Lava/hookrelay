// The site's lint step: the brand check (scripts/check-brand.ts) and the content lint below.
//
// Usage (from docs-site/): node scripts/lint.ts
//
// Content lint over src/content/ (the rules of scripts/check-docs-placeholders.py that apply to
// pages; that script also covers these files): no {{...}} template residue, no standalone TODO,
// TBD, FIXME or XXX marker, no raw HTML <script> or <style> in a page (CSP, Section 9), no
// set:html (an unescaped HTML sink), no expression of the page's own imports inside a code span (MDX
// shows it as written), no page without a title and a description, and no guarantee
// term outside <Claim id="…" /> (scripts/lib/guarantees.ts: every reliability or limit statement
// comes from the register, claims.json; DD.3 acceptance criterion 1), which also covers the written
// remedies of remedies.json. The components
// and pages under src/ (.astro files) get the two sink rules without ESLint: no set:html and no
// is:inline script, so they hold even if eslint-plugin-astro is removed (D-DD32's fallback).
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { check as checkBrand } from './check-brand.ts';
import { guaranteeViolations, remedyViolations } from './lib/guarantees.ts';
import { SITE_ROOT, report } from './lib/paths.ts';

const RULES: readonly (readonly [string, RegExp])[] = [
  ['mustache', /\{\{.*?\}\}/],
  ['todo-marker', /(?<![A-Za-z0-9_])(?:TODO|TBD|FIXME|XXX)(?![A-Za-z0-9_])/],
  ['raw-script-or-style', /<(?:script|style)\b/i],
  ['unescaped-html', /\bset:html\b/],
];

const COMPONENT_RULES: readonly (readonly [string, RegExp])[] = [
  ['unescaped-html', /\bset:html\b/],
  ['inline-script', /\bis:inline\b/],
];

/** The sink rules over Astro components and pages (file -> text). */
export function lintComponents(files: Record<string, string>): string[] {
  const violations: string[] = [];
  for (const [file, text] of Object.entries(files)) {
    text.split('\n').forEach((line, index) => {
      for (const [rule, pattern] of COMPONENT_RULES) {
        if (pattern.test(line)) violations.push(`lint: ${file}:${index + 1}: ${rule}: ${line.trim().slice(0, 100)}`);
      }
    });
  }
  return violations;
}

/**
 * Names that a page imports or exports (import X, import { a, b as c }, export const d): an MDX code
 * span does not evaluate them, so `{brand.hosts.dashboard}` would be published as written.
 */
export function pageBindings(text: string): string[] {
  const names = new Set<string>();
  for (const match of text.matchAll(/^import\s+([^'"\n]+?)\s+from\s/gm)) {
    for (const part of match[1]!.replace(/[{}]/g, ',').split(',')) {
      const name = part.trim().split(/\s+as\s+/).pop()?.trim();
      if (name && /^[A-Za-z_$][\w$]*$/.test(name)) names.add(name);
    }
  }
  for (const match of text.matchAll(/^export\s+const\s+([A-Za-z_$][\w$]*)/gm)) names.add(match[1]!);
  return [...names];
}

export function lintContent(files: Record<string, string>): string[] {
  const violations: string[] = [];
  for (const [file, text] of Object.entries(files)) {
    const bindings = pageBindings(text);
    text.split('\n').forEach((line, index) => {
      // ESM lines are JavaScript: their backticks are template literals, not code spans.
      if (/^(?:import|export)\b/.test(line)) return;
      for (const span of line.matchAll(/`[^`\n]*`/g)) {
        const name = /\{\s*([A-Za-z_$][\w$]*)/.exec(span[0])?.[1];
        if (name !== undefined && bindings.includes(name)) {
          violations.push(`lint: ${file}:${index + 1}: unevaluated-expression: ${span[0]} is shown as written; use <code>{…}</code>`);
        }
      }
    });
    text.split('\n').forEach((line, index) => {
      for (const [rule, pattern] of RULES) {
        if (pattern.test(line)) violations.push(`lint: ${file}:${index + 1}: ${rule}: ${line.trim().slice(0, 100)}`);
      }
    });
    const frontmatter = /^---\n([\s\S]*?)\n---\n/.exec(text)?.[1] ?? '';
    for (const key of ['title', 'description']) {
      if (!new RegExp(`^${key}:\\s*\\S`, 'm').test(frontmatter)) violations.push(`lint: ${file}: frontmatter has no ${key}`);
    }
  }
  return [...violations, ...guaranteeViolations(files)];
}

function sourceFiles(root: string, subdirectory: string, name: RegExp): Record<string, string> {
  const directory = path.join(root, subdirectory);
  return Object.fromEntries(readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile() && name.test(entry.name))
    .map((entry) => {
      const file = path.join(entry.parentPath, entry.name);
      return [path.relative(root, file).split(path.sep).join('/'), readFileSync(file, 'utf8')];
    }));
}

if (import.meta.main) {
  const remedies = (JSON.parse(readFileSync(path.join(SITE_ROOT, 'remedies.json'), 'utf8')) as { remedies: Record<string, string> }).remedies;
  process.exitCode = report('lint', [...checkBrand(SITE_ROOT), ...lintContent(sourceFiles(SITE_ROOT, 'src/content', /\.mdx?$/)),
    ...lintComponents(sourceFiles(SITE_ROOT, 'src', /\.astro$/)), ...remedyViolations(remedies)]);
}
