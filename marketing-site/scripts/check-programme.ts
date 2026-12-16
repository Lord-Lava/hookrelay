// The programme-statement gate (decision MW-Q32): every ProgrammeText element names a known
// statement and shows its sentence exactly; any other visible text that speaks about access,
// invitations, the beta, prices or charges fails, unless it is a registered claim or a statement's
// exact sentence (a page title, for example); and every statement has an approving decision, dates
// and a review-by date that has not passed.
// Usage (from marketing-site/, after the build): node scripts/check-programme.ts [--dist dist] [--today YYYY-MM-DD]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { visibleBlocks } from './lib/text.ts';
import { PROGRAMME_SENTENCE_WORDS, PROGRAMME_WORDS, loadStatements, statementProblems, type Statement } from '../src/content/programme.ts';

export interface ClaimEntry {
  id: string;
  text: string;
}

/**
 * Pages whose <title> or meta description may repeat a programme sentence outside ProgrammeText:
 * page file to the statement ids (a page named after a statement, such as the waitlist page, whose
 * meta description is the MW-Q28 access line).
 */
export const TITLE_ALLOWLIST: Readonly<Record<string, readonly string[]>> = {
  '/early-access/index.html': ['cta-waitlist', 'access-line'],
  '/design-partners/index.html': ['partners-offer'],
};

/** Sentence-like text: at least seven words, or ending in sentence punctuation. */
function sentenceLike(text: string): boolean {
  return /[.?!]\s*$/.test(text.trim()) || text.trim().split(/\s+/).length >= 7;
}

export function programmeProblems(pages: Record<string, string>, statements: readonly Statement[], claims: readonly ClaimEntry[],
  titleAllowlist: Readonly<Record<string, readonly string[]>> = TITLE_ALLOWLIST): string[] {
  const byId = new Map(statements.map((statement) => [statement.id, statement.sentence]));
  const claimById = new Map(claims.map((claim) => [claim.id, claim.text]));
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const block of visibleBlocks(html)) {
      let rest = block.text;
      for (const span of block.spans) {
        if (span.kind === 'programme') {
          const sentence = byId.get(span.id);
          if (sentence === undefined) problems.push(`${page}: unknown programme statement "${span.id}"`);
          else if (span.text !== sentence) problems.push(`${page}: programme statement "${span.id}" shows "${span.text}"`);
          // Reported once: the span's text is not judged again as loose wording.
          rest = rest.replace(span.text, ' ');
        } else if (claimById.get(span.id) === span.text) {
          rest = rest.replace(span.text, ' ');
        }
      }
      const allowed = (block.tag === 'title' || block.tag === 'meta[attribute]') ? (titleAllowlist[page] ?? []) : [];
      for (const id of allowed) rest = rest.replace(byId.get(id) ?? '\u0000', ' ');
      for (const [id, sentence] of byId) {
        if (!rest.includes(sentence)) continue;
        problems.push(`${page}: programme statement "${id}" written outside ProgrammeText`);
        rest = rest.replace(sentence, ' ');
      }
      if (PROGRAMME_WORDS.test(rest) || (sentenceLike(rest) && PROGRAMME_SENTENCE_WORDS.test(rest))) {
        problems.push(`${page}: programme wording outside ProgrammeText: "${block.text}"`);
      }
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' }, today: { type: 'string' } } });
  const { claimEntries } = await import('./registry.ts');
  const statements = loadStatements();
  const today = values.today ?? new Date().toISOString().slice(0, 10);
  process.exitCode = report('check-programme', [
    ...statementProblems(statements, today),
    ...programmeProblems(distPages(path.resolve(values.dist)), statements, claimEntries()),
  ]);
}
