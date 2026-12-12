// Patterns of internal references that must never be published (docs/DEVELOPER_DOCS_PLAN.md Sections
// 6.3 and 6.8): engineering-document paths, ADR numbers and decision, ruling, question and step IDs.
// Shared by the public OpenAPI projection (scripts/public-openapi.ts) and the publication scanner
// (scripts/scan-dist.ts), so both refuse the same things.

export interface Finding {
  rule: string;
  match: string;
}

export const INTERNAL_PATH_PATTERNS: readonly (readonly [string, RegExp])[] = [
  ['internal-document', /docs\/(?:runbooks|operations|verification|design)\b/g],
  ['internal-document', /\b[A-Z_]*_PLAN(?:\.md)?\b/g],
  ['internal-document', /\bPHASE_[0-9A-Z_]+(?:\.md)?\b/g],
  ['internal-document', /\b(?:architecture|dependency-review|stack-versions|VERIFICATION_POLICY)\.md\b/g],
  ['internal-document', /\b(?:PRODUCTION_READINESS_AUDIT|code-and-stack-audit[\w-]*)(?:\.md)?\b/g],
  ['internal-path', /(?<![\w.-])(?:backend|deploy|docs|scripts|infrastructure|config)\/[\w./-]+/g],
];

export const INTERNAL_ID_PATTERNS: readonly (readonly [string, RegExp])[] = [
  ['adr-number', /\bADR-\d{3}\b/g],
  // Decision, question, ruling and finding IDs: D-A16, D-DD18, Q-B03, Q-F09, X-19, L-22, M-28.
  ['decision-id', /\b(?:D|Q|X|L|M|H|C)-(?:[A-Z]{1,2})?\d{1,3}\b/g],
  // Step IDs of the plans: R9.1, R8.4b, A.5, F.3, B.8, DD.2.
  ['step-id', /\b(?:R\d{1,2}\.\d{1,2}[a-z]?|(?:A|B|F|DD)\.\d{1,2})\b/g],
];

/** Every internal reference in one text. */
export function internalReferences(text: string,
  patterns: readonly (readonly [string, RegExp])[] = [...INTERNAL_PATH_PATTERNS, ...INTERNAL_ID_PATTERNS]): Finding[] {
  const findings: Finding[] = [];
  for (const [rule, pattern] of patterns) {
    for (const match of text.matchAll(pattern)) {
      findings.push({ rule, match: match[0] });
    }
  }
  return findings;
}
