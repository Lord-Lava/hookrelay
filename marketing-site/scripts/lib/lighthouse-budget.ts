// The Lighthouse verdict on one page (plan section 14): PERF-1 (every category at least 0.95 in
// mobile emulation) and PERF-2 (lab LCP at most 2.0 s, CLS at most 0.05, TBT at most 150 ms), plus
// the 150 KB transfer budget of section 12.3. Scores are a regression signal, not WCAG evidence; the
// accessibility evidence is the axe suite of e2e/site.spec.ts.
export const MINIMUM_SCORES: Readonly<Record<string, number>> = {
  performance: 0.95,
  accessibility: 0.95,
  'best-practices': 0.95,
  seo: 0.95,
};

export const METRICS = {
  'largest-contentful-paint': 2000,
  'cumulative-layout-shift': 0.05,
  'total-blocking-time': 150,
  'total-byte-weight': 150 * 1024,
} as const;

export interface LighthouseResult {
  runtimeError?: { code: string; message: string };
  categories: Record<string, { score: number | null } | undefined>;
  audits: Record<string, { numericValue?: number } | undefined>;
}

export function lighthouseProblems(route: string, result: LighthouseResult): string[] {
  const label = `lighthouse ${route}`;
  if (result.runtimeError) return [`${label}: could not audit the page (${result.runtimeError.code}: ${result.runtimeError.message})`];
  const problems: string[] = [];
  for (const [category, minimum] of Object.entries(MINIMUM_SCORES)) {
    const score = result.categories[category]?.score;
    if (typeof score !== 'number') problems.push(`${label}: no ${category} score`);
    else if (score < minimum) problems.push(`${label}: ${category} score ${Math.round(score * 100)} is below ${Math.round(minimum * 100)}`);
  }
  for (const [audit, limit] of Object.entries(METRICS)) {
    const value = result.audits[audit]?.numericValue;
    if (typeof value !== 'number') problems.push(`${label}: no ${audit} value`);
    else if (value > limit) problems.push(`${label}: ${audit} ${Math.round(value * 1000) / 1000} is over ${limit}`);
  }
  return problems;
}
