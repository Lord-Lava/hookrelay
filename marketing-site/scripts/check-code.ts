// Code on the built pages comes from the released contract (review finding R2): every <pre> names
// its source with data-source and shows contiguous whole lines of that contract file, or is an
// allowlisted illustration (data-illustrative, labelled "Illustrative values" on the page); every
// inline <code> value occurs verbatim in a contract file (test vectors, header names, codes).
// Usage (from marketing-site/, after the build): node scripts/check-code.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { codeBlocks } from './lib/text.ts';

/** The illustrations the site may show (hand-written, labelled on the page). */
export const ILLUSTRATIONS = ['response-202'];

function contiguous(lines: readonly string[], file: string): boolean {
  const all = file.replace(/\n$/, '').split('\n');
  const wanted = lines.map((line) => line.replace(/\u00a0/g, ' ').replace(/ $/, ''));
  for (let start = 0; start + wanted.length <= all.length; start += 1) {
    if (wanted.every((line, offset) => (all[start + offset] ?? '') === line || (line === '' && (all[start + offset] ?? '').trim() === ''))) return true;
  }
  return false;
}

export function codeProblems(pages: Record<string, string>, files: Readonly<Record<string, string>>, illustrations: readonly string[]): string[] {
  const everything = Object.values(files).join('\n');
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const block of codeBlocks(html)) {
      const label = `${page}: code "${block.text.trim().slice(0, 50)}"`;
      if (block.inline) {
        if (!everything.includes(block.text.trim())) problems.push(`${label} occurs in no contract file`);
        continue;
      }
      if (block.illustrative !== null) {
        if (!illustrations.includes(block.illustrative)) problems.push(`${label} is an unlisted illustration "${block.illustrative}"`);
        continue;
      }
      if (block.source === null) {
        problems.push(`${label} names no contract source`);
        continue;
      }
      const file = files[block.source];
      if (file === undefined) problems.push(`${label} names ${block.source}, which is not in contract/`);
      else if (!contiguous(block.lines, file)) problems.push(`${label} is not a contiguous excerpt of ${block.source}`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const { loadRef } = await import('./sync-contract.ts');
  const { contractFile } = await import('../src/content/contract.ts');
  const files = Object.fromEntries(loadRef().files.map((file) => [file, contractFile(file)]));
  process.exitCode = report('check-code', codeProblems(distPages(path.resolve(values.dist)), files, ILLUSTRATIONS));
}
