// The programme-statement gate (decision MW-Q32): every ProgrammeText element names a known
// statement and shows its sentence exactly; any other visible text that speaks about access,
// invitations, the beta, prices or charges fails, unless it is a registered claim or a statement's
// exact sentence (a page title, for example); and every statement has an approving decision, dates
// and a review-by date that has not passed.
// Usage (from marketing-site/, after the build): node scripts/check-programme.ts [--dist dist] [--today YYYY-MM-DD]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages, report } from './lib/dist.ts';
import { visibleFragments } from './lib/text.ts';
import { PROGRAMME_WORDS, loadStatements, statementProblems, type Statement } from '../src/content/programme.ts';

export function programmeProblems(pages: Record<string, string>, statements: readonly Statement[], claimTexts: readonly string[]): string[] {
  const byId = new Map(statements.map((statement) => [statement.id, statement.sentence]));
  const sentences = new Set(statements.map((statement) => statement.sentence));
  const problems: string[] = [];
  for (const [page, html] of Object.entries(pages)) {
    for (const fragment of visibleFragments(html)) {
      if (fragment.programme !== null) {
        const sentence = byId.get(fragment.programme);
        if (sentence === undefined) problems.push(`${page}: unknown programme statement "${fragment.programme}"`);
        else if (fragment.text !== sentence) problems.push(`${page}: programme statement "${fragment.programme}" shows "${fragment.text}"`);
        continue;
      }
      if (!PROGRAMME_WORDS.test(fragment.text)) continue;
      if (fragment.claim || claimTexts.some((claim) => claim.includes(fragment.text)) || sentences.has(fragment.text)) continue;
      problems.push(`${page}: programme wording outside ProgrammeText: "${fragment.text}"`);
    }
  }
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' }, today: { type: 'string' } } });
  const { claimStrings } = await import('./registry.ts');
  const statements = loadStatements();
  const today = values.today ?? new Date().toISOString().slice(0, 10);
  process.exitCode = report('check-programme', [
    ...statementProblems(statements, today),
    ...programmeProblems(distPages(path.resolve(values.dist)), statements, claimStrings()),
  ]);
}
