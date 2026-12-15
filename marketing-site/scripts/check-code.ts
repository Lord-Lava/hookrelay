// Code on the built pages comes from the released contract (review finding R2): every <pre> names
// its source with data-source and shows contiguous whole lines of that contract file, or is an
// allowlisted illustration (data-illustrative, labelled "Illustrative values" on the page) showing
// exactly its recorded lines; every inline <code> value is a whole token of one contract file.
// Usage (from marketing-site/, after the build): node scripts/check-code.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { codeBlocks } from './lib/text.ts';

/** The illustrations the site may show (hand-written, labelled on the page): id to exact lines. */
export type Illustrations = Readonly<Record<string, readonly string[]>>;

function contiguous(lines: readonly string[], file: string): boolean {
  const all = file.replace(/\n$/, '').split('\n');
  const wanted = lines.map((line) => line.replace(/\u00a0/g, ' ').replace(/ $/, ''));
  for (let start = 0; start + wanted.length <= all.length; start += 1) {
    if (wanted.every((line, offset) => (all[start + offset] ?? '') === line || (line === '' && (all[start + offset] ?? '').trim() === ''))) return true;
  }
  return false;
}

function wholeToken(value: string, file: string): boolean {
  const escaped = value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  // A value with spaces must be a whole backtick span or a whole quoted string of the file, so a
  // run of words from a prose sentence does not pass as code (re-review N3).
  if (/\s/.test(value)) return file.includes(`\`${value}\``) || file.includes(`"${value}"`);
  return new RegExp(`(?<![\\w-])${escaped}(?![\\w-])`).test(file);
}

export function codeProblems(pages: Record<string, string>, files: Readonly<Record<string, string>>, illustrations: Illustrations): string[] {
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const block of codeBlocks(html)) {
      const label = `${page}: code "${block.text.trim().slice(0, 50)}"`;
      if (block.inline) {
        // A whole token of one contract file, not a fragment of the files joined (review N3).
        if (!Object.values(files).some((file) => wholeToken(block.text.trim(), file))) problems.push(`${label} occurs in no contract file`);
        continue;
      }
      // With .line children, the lines must be the whole text: nothing may sit beside them (review N1).
      if (block.lineSpans && block.text.replace(/\n$/, '') !== block.lines.join('') && block.text.replace(/\n$/, '') !== block.lines.join('\n')) {
        problems.push(`${label} has text outside its lines`);
        continue;
      }
      if (block.illustrative !== null) {
        const expected = illustrations[block.illustrative];
        const shown = block.lines.map((line) => line.replace(/\u00a0/g, ' ').replace(/ $/, ''));
        if (expected === undefined) problems.push(`${label} is an unlisted illustration "${block.illustrative}"`);
        else if (shown.join('\n') !== expected.join('\n')) problems.push(`${label} differs from illustration "${block.illustrative}"`);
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
  const { RESPONSE_202 } = await import('../src/content/samples.ts');
  const files = Object.fromEntries(loadRef().files.map((file) => [file, contractFile(file)]));
  const illustrations = { 'response-202': RESPONSE_202.map((line) => line.map((token) => token.text).join('')) };
  process.exitCode = report('check-code', codeProblems(distPages(path.resolve(values.dist)), files, illustrations));
}
