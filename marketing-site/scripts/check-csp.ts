// Fails when a built page needs more than the CSP of public/_headers allows (plan SEC-1): an inline
// <script> (other than a JSON-LD data block) or <style> element, a style attribute, an inline event handler, a javascript: URL or a
// reference to another origin in a script, stylesheet, font or image element. It also fails when a
// page says that nothing loads from another server while a policy of _headers allows another host
// (the form's page loads Cloudflare's Turnstile): such a sentence must name that host's owner as its
// exception.
// Usage (from marketing-site/, after the build): node scripts/check-csp.ts [--dist DIR]
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { distPages } from './lib/dist.ts';
import { visibleBlocks } from './lib/text.ts';
import { parseHeaders } from './serve.ts';

export function cspProblems(html: string): string[] {
  const problems: string[] = [];
  // A JSON-LD data block is not executed and needs no CSP source; any other inline script fails.
  if (/<script\b(?![^>]*\ssrc=)(?![^>]*\stype="application\/ld\+json")[^>]*>/i.test(html)) problems.push('inline <script>');
  if (/<style\b/i.test(html)) problems.push('inline <style>');
  if (/<[a-z][^>]*\sstyle=/i.test(html)) problems.push('style attribute');
  if (/<[a-z][^>]*\son[a-z]+=/i.test(html)) problems.push('inline event handler');
  if (/javascript:/i.test(html)) problems.push('javascript: URL');
  for (const match of html.matchAll(/<(?:script|link|img|source)\b[^>]*\b(?:src|href|srcset)="([^"]+)"/gi)) {
    if (/^(?:https?:)?\/\//i.test(match[1] ?? '')) problems.push(`foreign resource ${match[1]}`);
  }
  return problems;
}

/** The sources of every CSP in a _headers file that are not quoted keywords or data:, so may be another server. */
export function foreignSources(headers: string): string[] {
  const policies = parseHeaders(headers).flatMap((rule) => rule.headers)
    .filter(([name]) => name.toLowerCase() === 'content-security-policy').map(([, policy]) => policy);
  const sources = policies.flatMap((policy) => policy.split(';')).flatMap((directive) => directive.trim().split(/\s+/).slice(1));
  return [...new Set(sources.filter((source) => source !== 'data:' && !/^'[^']*'$/.test(source)))];
}

const PARTY = String.raw`(?:(?:an)?other|different|external|foreign|outside|remote)\s+(?:web\s?)?(?:servers?|sites?|hosts?|origins?|domains?|compan(?:y|ies)|sources?|requests?|calls?|scripts?|code|javascript|services?|trackers?|resources?|content|fonts?)|third[- ]part(?:y|ies)|elsewhere|anywhere else|outside\s+(?:of\s+)?(?:this|our|the)\s+(?:own\s+)?(?:site|server)`;
/** The usual wordings of "no page loads anything from elsewhere". A wide net: a true sentence it catches is reworded. */
const ABSOLUTE = [
  new RegExp(String.raw`\b(?:no|not|nothing|none|never|without|zero)\b.*\b(?:${PARTY})\b`, 'i'),
  /\b(?:only|everything|entirely|all|every|each)\b.*\b(?:from|by|to|with)\s+(?:this|its|our|the same)\s+(?:own\s+)?(?:server|site|host|origin|domain)\b/i,
  /\bthird[- ]party[- ]free\b/i,
];
const EXCEPTION = /\b(?:except(?:ion|ions)?|apart from|other than|unless)\b/i;

/** The sentences that deny every foreign load without naming, as an exception, the owner of each source the CSP allows. */
export function loadStatementProblems(texts: readonly string[], headers: string): string[] {
  // challenges.cloudflare.com is named by "cloudflare"; a source without a host (https:, *) by nothing.
  const owners = foreignSources(headers).map((source) => source.replace(/^[a-z]+:\/\//i, '').split(/[/:]/)[0]!.split('.').at(-2)?.toLowerCase());
  if (owners.length === 0) return [];
  const sentences = new Set(texts.flatMap((text) => text.split(/(?<=[.!?])\s+/)));
  return [...sentences].filter((sentence) => ABSOLUTE.some((pattern) => pattern.test(sentence)))
    .filter((sentence) => !EXCEPTION.test(sentence) || !owners.every((owner) => owner !== undefined && sentence.toLowerCase().includes(owner)))
    .map((sentence) => `"${sentence}" contradicts the CSP (name the exception, or reword it), which allows ${foreignSources(headers).join(', ')}`);
}

if (import.meta.main) {
  const { values } = parseArgs({ options: { dist: { type: 'string', default: 'dist' } } });
  const headers = readFileSync(path.join(values.dist, '_headers'), 'utf8');
  const failures = Object.entries(distPages(values.dist)).flatMap(([page, html]) =>
    [...cspProblems(html), ...loadStatementProblems(visibleBlocks(html).map((block) => block.text), headers)].map((problem) => `${page}: ${problem}`));
  if (failures.length > 0) {
    console.error(failures.join('\n'));
    process.exit(1);
  }
  console.log('check-csp: every page fits the CSP');
}
