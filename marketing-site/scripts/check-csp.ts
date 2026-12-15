// Fails when a built page needs more than the CSP of public/_headers allows (plan SEC-1): an inline
// <script> (other than a JSON-LD data block) or <style> element, a style attribute, an inline event handler, a javascript: URL or a
// reference to another origin in a script, stylesheet, font or image element.
// Usage (from marketing-site/, after the build): node scripts/check-csp.ts [--dist DIR]
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';

export function cspProblems(html: string): string[] {
  const problems: string[] = [];
  // A JSON-LD data block is not executed and needs no CSP source; any other inline script fails.
  if (/<script\b(?![^>]*\ssrc=)(?![^>]*\stype="application\/ld\+json")[^>]*>/i.test(html)) problems.push('inline <script>');
  if (/<style\b/i.test(html)) problems.push('inline <style>');
  if (/<[a-z][^>]*\sstyle=/i.test(html)) problems.push('style attribute');
  if (/<[a-z][^>]*\son[a-z]+=/i.test(html)) problems.push('inline event handler');
  if (/javascript:/i.test(html)) problems.push('javascript: URL');
  for (const match of html.matchAll(/<(?:script|link|img|source)\b[^>]*\b(?:src|href|srcset)="([^"]+)"/gi)) {
    if (/^(?:https?:)?\/\//i.test(match[1] ?? '')) problems.push(`foreign resource ${match[1]}`);
  }
  return problems;
}

function pages(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    if (entry.isDirectory()) return pages(full);
    return entry.name.endsWith('.html') ? [full] : [];
  });
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const failures = pages(values.dist).flatMap((file) => cspProblems(readFileSync(file, 'utf8')).map((problem) => `${file}: ${problem}`));
  if (failures.length > 0) {
    console.error(failures.join('\n'));
    process.exit(1);
  }
  console.log('check-csp: every page fits the CSP');
}
