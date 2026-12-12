// The site's lint step: the brand check (scripts/check-brand.ts) and the content lint below.
//
// Usage (from docs-site/): node scripts/lint.ts
//
// Content lint over src/content/ (the rules of scripts/check-docs-placeholders.py that apply to
// pages; that script also covers these files): no {{...}} template residue, no standalone TODO,
// TBD, FIXME or XXX marker, no raw HTML <script> or <style> in a page (CSP, Section 9), no
// set:html (an unescaped HTML sink), and no page without a title and a description.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { check as checkBrand } from './check-brand.ts';
import { SITE_ROOT, report } from './lib/paths.ts';

const RULES: readonly (readonly [string, RegExp])[] = [
  ['mustache', /\{\{.*?\}\}/],
  ['todo-marker', /(?<![A-Za-z0-9_])(?:TODO|TBD|FIXME|XXX)(?![A-Za-z0-9_])/],
  ['raw-script-or-style', /<(?:script|style)\b/i],
  ['unescaped-html', /\bset:html\b/],
];

export function lintContent(files: Record<string, string>): string[] {
  const violations: string[] = [];
  for (const [file, text] of Object.entries(files)) {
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
  return violations;
}

function contentFiles(root: string): Record<string, string> {
  const directory = path.join(root, 'src', 'content');
  return Object.fromEntries(readdirSync(directory, { withFileTypes: true, recursive: true })
    .filter((entry) => entry.isFile() && /\.mdx?$/.test(entry.name))
    .map((entry) => {
      const file = path.join(entry.parentPath, entry.name);
      return [path.relative(root, file).split(path.sep).join('/'), readFileSync(file, 'utf8')];
    }));
}

if (import.meta.main) {
  process.exitCode = report('lint', [...checkBrand(SITE_ROOT), ...lintContent(contentFiles(SITE_ROOT))]);
}
