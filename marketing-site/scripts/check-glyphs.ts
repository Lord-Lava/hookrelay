// Every character a built page shows has a glyph in the self-hosted face that sets it (review
// finding R9): prose, figure labels and attribute text in the sans subset, code in the mono subset.
// tools/fonts/coverage.txt lists the code points each subset maps (written by tools/fonts/subset.py),
// so a character outside the subsets fails the build instead of falling back to a system face.
// Usage (from marketing-site/, after the build): node scripts/check-glyphs.ts [--dist dist]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { codeBlocks, visibleBlocks } from './lib/text.ts';

export const SANS = 'atkinson-hyperlegible-next-latin-wght.woff2';
export const MONO = 'jetbrains-mono-latin-wght.woff2';

/** Parses coverage.txt: one line per font file, "file U+0020-007E,U+00A0,...". */
export function parseCoverage(text: string): Map<string, Set<number>> {
  const coverage = new Map<string, Set<number>>();
  for (const line of text.split('\n')) {
    if (line.trim() === '' || line.startsWith('#')) continue;
    const [file, ranges = ''] = line.trim().split(/\s+/);
    const points = new Set<number>();
    for (const range of ranges.split(',')) {
      const [first, last] = range.replace(/U\+/g, '').split('-').map((value) => Number.parseInt(value, 16));
      for (let point = first!; point <= (last ?? first!); point += 1) points.add(point);
    }
    coverage.set(file!, points);
  }
  return coverage;
}

function missing(text: string, points: ReadonlySet<number>): string[] {
  return [...new Set([...text].filter((character) => !/\s/u.test(character) && !points.has(character.codePointAt(0)!)))];
}

export function glyphProblems(pages: Record<string, string>, coverage: ReadonlyMap<string, ReadonlySet<number>>): string[] {
  const sans = coverage.get(SANS) ?? new Set<number>();
  const mono = coverage.get(MONO) ?? new Set<number>();
  const problems: string[] = [];
  const describe = (character: string): string => `"${character}" (U+${character.codePointAt(0)!.toString(16).toUpperCase().padStart(4, '0')})`;
  for (const [page, html] of Object.entries(pages)) {
    for (const block of visibleBlocks(html)) {
      for (const character of missing(block.text, sans)) problems.push(`${page}: ${describe(character)} has no glyph in ${SANS}, in "${block.text.slice(0, 60)}"`);
    }
    for (const code of codeBlocks(html)) {
      for (const character of missing(code.text, mono)) problems.push(`${page}: ${describe(character)} has no glyph in ${MONO}, in code "${code.text.trim().slice(0, 40)}"`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const coverage = parseCoverage(readFileSync(path.join('tools', 'fonts', 'coverage.txt'), 'utf8'));
  process.exitCode = report('check-glyphs', glyphProblems(distPages(path.resolve(values.dist)), coverage));
}
