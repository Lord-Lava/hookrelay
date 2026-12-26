// Programme statements (programme-statements.json, decision MW-Q32): the maintainer's decided
// sentences about the private beta, its access, the waitlist and the design-partner terms, kept
// apart from the product contract's claims. Rendered only through ProgrammeText.
import { readFileSync } from 'node:fs';
import path from 'node:path';

export interface Statement {
  id: string;
  sentence: string;
  kind: 'call-to-action' | 'access' | 'design-partner-terms';
  decision: string;
  decided: string;
  reviewBy: string;
}

export const PROGRAMME_FILE = path.resolve(process.cwd(), 'programme-statements.json');

/** Words that make a sentence a programme statement (decision MW-Q32). */
export const PROGRAMME_WORDS = /\b(?:access(?:es|ed|ing)?|invit(?:e|es|ed|ing|ation|ations)|beta|pric(?:e|es|ed|ing)|free|charge[sd]?|cost(?:s)?|paid)\b/i;

/** Words that make a sentence (not a short label) a programme statement: the waitlist, joining it,
 * the design-partner programme and its commitments (review finding R4). */
export const PROGRAMME_SENTENCE_WORDS = /\b(?:waitlist|join(?:s|ed|ing)?|partners?(?:hip)?|accounts?|agreements?|hours? a (?:week|month)|traffic)\b/i;

export function loadStatements(file = PROGRAMME_FILE): Statement[] {
  return (JSON.parse(readFileSync(file, 'utf8')) as { statements: Statement[] }).statements;
}

/** Problems of a statements list on a given day (YYYY-MM-DD): missing fields, missing decision, overdue review. */
export function statementProblems(statements: readonly Statement[], today: string): string[] {
  const problems: string[] = [];
  const ids = new Set<string>();
  for (const statement of statements) {
    const label = statement.id || '(no id)';
    if (!statement.id || ids.has(statement.id)) problems.push(`${label}: missing or duplicate id`);
    ids.add(statement.id);
    if (!statement.sentence?.trim()) problems.push(`${label}: no sentence`);
    if (!['call-to-action', 'access', 'design-partner-terms'].includes(statement.kind)) problems.push(`${label}: unknown kind ${statement.kind}`);
    if (!statement.decision?.trim()) problems.push(`${label}: no approving decision`);
    if (!/^\d{4}-\d{2}-\d{2}$/.test(statement.decided ?? '')) problems.push(`${label}: no decision date`);
    if (!/^\d{4}-\d{2}-\d{2}$/.test(statement.reviewBy ?? '')) problems.push(`${label}: no review-by date`);
    else if (statement.reviewBy < today) problems.push(`${label}: review-by date ${statement.reviewBy} has passed`);
  }
  return problems;
}

const statements = loadStatements();

export function programmeText(id: string): string {
  const statement = statements.find((entry) => entry.id === id);
  if (statement === undefined) throw new Error(`unknown programme statement "${id}"`);
  return statement.sentence;
}
