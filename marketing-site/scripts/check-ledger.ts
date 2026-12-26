// The claims-ledger gates (maintainer review F05; plan A.3.1, COPY-2, COPY-3, MW-D02, MW-D03):
// - ledger.json lists every row of the claims ledger (the discovery report's section 2.2, 84 rows)
//   and maps every FORBIDDEN and QUALIFIED row to what enforces it: a rule of the
//   forbidden list (rule:<id>), a published claim (claim:<id>), a programme statement
//   (programme:<id>) or a word the programme gate refuses (programme-gate:<word>); every forbidden
//   rule is named by at least one row, so neither side can drift.
// - Every built page names its ledger rows in ledger.json's pages, or is a utility page.
// - allowed-phrases.json registers honest negatives verbatim, each with a known ledger row, a
//   reviewer, the approving decision and a date; check-forbidden.ts exempts exactly those sentences.
// Usage (from marketing-site/, after the build): node scripts/check-ledger.ts [--dist dist]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { claims } from '../src/content/claims.ts';
import { loadStatements, PROGRAMME_WORDS } from '../src/content/programme.ts';
import { distFiles, report } from './lib/dist.ts';
import { FORBIDDEN } from './lib/forbidden.ts';

const SITE = path.resolve(import.meta.dirname, '..');

export interface LedgerRow {
  id: string;
  status: 'forbidden' | 'qualified' | 'safe';
  group: string;
  enforcedBy: string[];
}

export interface Ledger {
  rows: LedgerRow[];
  pages: Record<string, string[] | 'utility'>;
}

export interface AllowedPhrase {
  sentence: string;
  ledger: string;
  reviewer: string;
  decision: string;
  date: string;
}

export interface LedgerContext {
  rules: readonly string[];
  claims: readonly string[];
  statements: readonly string[];
  programmeWords: RegExp;
}

export function ledgerProblems(ledger: Ledger, context: LedgerContext): string[] {
  const problems: string[] = [];
  const seen = new Set<string>();
  const named = new Set<string>();
  for (const row of ledger.rows) {
    if (!['forbidden', 'qualified', 'safe'].includes(row.status)) problems.push(`ledger: row ${row.id} has unknown status ${row.status}`);
    if (seen.has(row.id)) problems.push(`ledger: row ${row.id} is listed twice`);
    seen.add(row.id);
    if (row.status !== 'safe' && row.enforcedBy.length === 0) problems.push(`ledger: ${row.status} row ${row.id} names no rule`);
    for (const reference of row.enforcedBy) {
      const [kind, id = ''] = reference.split(':');
      const known = kind === 'rule' ? context.rules.includes(id)
        : kind === 'claim' ? context.claims.includes(id)
          : kind === 'programme' ? context.statements.includes(id)
            : kind === 'programme-gate' ? context.programmeWords.test(id)
              : false;
      if (!known) problems.push(`ledger: row ${row.id} names ${reference}, which does not exist (or is not published)`);
      if (kind === 'rule') named.add(id);
    }
  }
  for (const rule of context.rules) if (!named.has(rule)) problems.push(`ledger: forbidden rule ${rule} is named by no ledger row`);
  return problems;
}

export function pageLedgerProblems(pages: readonly string[], ledger: Ledger): string[] {
  const rows = new Set(ledger.rows.map((row) => row.id));
  const problems: string[] = [];
  for (const page of pages) {
    const entry = ledger.pages[page];
    if (entry === undefined) problems.push(`ledger: page ${page} names no ledger rows and is not a utility page`);
    else if (entry !== 'utility') {
      if (entry.length === 0) problems.push(`ledger: page ${page} names no ledger rows`);
      for (const row of entry) if (!rows.has(row)) problems.push(`ledger: page ${page} names unknown row ${row}`);
    }
  }
  return problems;
}

export function allowedPhrasesProblems(phrases: readonly AllowedPhrase[], ledger: Ledger): string[] {
  const rows = new Set(ledger.rows.map((row) => row.id));
  return phrases.flatMap((phrase) => [
    ...(phrase.sentence.trim() === '' ? ['allowed-phrases: an entry without its sentence'] : []),
    ...(!rows.has(phrase.ledger) ? [`allowed-phrases: "${phrase.sentence}" names unknown ledger row ${phrase.ledger}`] : []),
    ...(phrase.reviewer.trim() === '' ? [`allowed-phrases: "${phrase.sentence}" names no reviewer`] : []),
    ...(phrase.decision.trim() === '' ? [`allowed-phrases: "${phrase.sentence}" names no approving decision`] : []),
    ...(!/^\d{4}-\d{2}-\d{2}$/.test(phrase.date) ? [`allowed-phrases: "${phrase.sentence}" has no date`] : []),
  ]);
}

export function loadLedger(): Ledger {
  return JSON.parse(readFileSync(path.join(SITE, 'ledger.json'), 'utf8')) as Ledger;
}

export function loadAllowedPhrases(): AllowedPhrase[] {
  return (JSON.parse(readFileSync(path.join(SITE, 'allowed-phrases.json'), 'utf8')) as { phrases: AllowedPhrase[] }).phrases;
}

/** The registered sentences, for check-forbidden.ts. */
export function allowedSentences(): string[] {
  return loadAllowedPhrases().map((phrase) => phrase.sentence);
}

/** The committed ledger.json and allowed-phrases.json against the real rules, claims and statements. */
export function committedProblems(): string[] {
  const ledger = loadLedger();
  const context: LedgerContext = {
    rules: FORBIDDEN.map((rule) => rule.id),
    claims: claims.filter((claim) => claim.status === 'published').map((claim) => claim.id),
    statements: loadStatements().map((statement) => statement.id),
    programmeWords: PROGRAMME_WORDS,
  };
  return [...ledgerProblems(ledger, context), ...allowedPhrasesProblems(loadAllowedPhrases(), ledger)];
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const pages = distFiles(path.resolve(values.dist)).filter((file) => file.endsWith('.html'));
  process.exitCode = report('check-ledger', [...committedProblems(), ...pageLedgerProblems(pages, loadLedger())]);
}
