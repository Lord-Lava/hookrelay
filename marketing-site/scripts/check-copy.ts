// Fails when a built page shows text that is not in the copy registry (plan COPY-3; design feedback
// 2026-12-15, section 9): headings, paragraphs, SVG labels and descriptions, captions, metadata,
// footer and programme statements alike. A fragment passes only as a substring of one registered
// string, so a paraphrase of a claim fails. Code listings (<pre>, <code>) are excluded: they are
// verbatim contract files (contract/manifest.json).
// Usage (from marketing-site/, after the build): node scripts/check-copy.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { isFiller, visibleFragments } from './lib/text.ts';

export function copyProblems(pages: Record<string, string>, registry: readonly string[]): string[] {
  const known = registry.map((text) => text.replace(/\s+/g, ' ').trim());
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    const seen = new Set<string>();
    for (const fragment of visibleFragments(html)) {
      if (isFiller(fragment.text) || seen.has(fragment.text)) continue;
      seen.add(fragment.text);
      if (!known.some((text) => text.includes(fragment.text))) problems.push(`${page}: unregistered text "${fragment.text}"`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const { registryStrings } = await import('./registry.ts');
  process.exitCode = report('check-copy', copyProblems(distPages(path.resolve(values.dist)), registryStrings()));
}
