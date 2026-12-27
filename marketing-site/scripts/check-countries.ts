// The country gate of the waitlist form (ADR-042, amendment of step MW.8): the list the Worker checks
// (src/config/waitlist-countries.json) is valid, and every built page with the form says, outside the
// form's own script, exactly these countries and the age. Page and Worker read the same file, so this
// fails only when somebody writes a country by hand or takes the sentence off the page.
// It checks the end dates (src/config/waitlist-end.json) in the same way.
// Usage (from marketing-site/, after the build): node scripts/check-countries.ts [--dist dist]
import path from 'node:path';
import { parseArgs } from 'node:util';
import { countryNames, ISO_3166_1, listedCountryRules, parseCountryRules } from '../src/config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd, type WaitlistEnd } from '../src/config/waitlist-end.ts';
import { distPages, report } from './lib/dist.ts';
import { visibleBlocks } from './lib/text.ts';

export function countryPageProblems(pages: Record<string, string>, countries: readonly string[], end: WaitlistEnd | null = null): string[] {
  const problems: string[] = [];
  let forms = 0;
  for (const [page, html] of Object.entries(pages)) {
    if (!/<waitlist-form\b/.test(html)) continue;
    forms += 1;
    const match = /<p\b[^>]*\sdata-countries="([^"]*)"[^>]*>[\s\S]*?<\/p>/.exec(html);
    if (match === null) {
      problems.push(`${page}: the waitlist form does not say who it is for`);
      continue;
    }
    const shown = visibleBlocks(match[0]).map((block) => block.text).join(' ');
    if (match[1] !== countries.join(' ')) problems.push(`${page}: the form carries the countries "${match[1]}", not the list's`);
    for (const name of countryNames(countries)) if (!shown.includes(name)) problems.push(`${page}: the form does not name ${name}`);
    for (const name of countryNames([...ISO_3166_1].filter((code) => !countries.includes(code)))) {
      if (new RegExp(`\\b${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(shown)) problems.push(`${page}: the form names ${name}, which is not on the list`);
    }
    const dates = visibleBlocks(/<p\b[^>]*\sdata-end-dates[^>]*>[\s\S]*?<\/p>/.exec(html)?.[0] ?? '').map((block) => block.text).join(' ');
    if (end !== null && !(dates.includes(end.lastSignUpDay) && dates.includes(end.lastStorageDay))) problems.push(`${page}: the form does not say when it closes and when everything is deleted`);
    if (!shown.includes('18 or older')) problems.push(`${page}: the form does not say that people must be 18 or older`);
  }
  if (forms === 0) problems.push('no built page has the waitlist form');
  return problems;
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  let problems: string[];
  try {
    problems = countryPageProblems(distPages(path.resolve(values.dist)), parseCountryRules(listedCountryRules).countries, parseWaitlistEnd(listedWaitlistEnd));
  } catch (error) {
    problems = [(error as Error).message];
  }
  process.exitCode = report('check-countries', problems);
}
