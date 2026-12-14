// Fails when a built page shows text that is not in the copy registry (plan COPY-3; design feedback
// 2026-12-15, section 9; review finding R1). Every block of visible text (paragraphs, headings, list
// items, buttons, SVG labels and descriptions, captions, the title, metadata and text attributes)
// must be a sequence of whole registered strings, separated only by spaces or punctuation: a
// paraphrase, a truncated claim or a phrase cut out of a longer sentence fails. Code is checked
// against the contract by scripts/check-code.ts.
// Usage (from marketing-site/, after the build): node scripts/check-copy.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { coveredByRegistry, isFiller, normalise, visibleBlocks } from './lib/text.ts';

export function copyProblems(pages: Record<string, string>, registry: readonly string[]): string[] {
  const known = registry.map(normalise);
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    const seen = new Set<string>();
    for (const block of visibleBlocks(html)) {
      if (isFiller(block.text) || seen.has(block.text)) continue;
      seen.add(block.text);
      if (!coveredByRegistry(block.text, known)) problems.push(`${page}: unregistered text "${block.text}"`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const { registryStrings } = await import('./registry.ts');
  process.exitCode = report('check-copy', copyProblems(distPages(path.resolve(values.dist)), registryStrings()));
}
