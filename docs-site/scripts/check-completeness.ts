// The reference-completeness check (docs/DEVELOPER_DOCS_PLAN.md Section 6.7), DD.1 scope.
//
// Usage (from docs-site/, after the build): node scripts/check-completeness.ts [--dist DIR]
//
// Reads the built pages, not the sources, so a renderer or component change cannot hide a gap.
// DD.1 publishes the receiver pages, so it checks what they must cover:
//   - the verification guide shows a sample for every language under samples/ that has a verify
//     file, and each sample's text is in the page exactly (the page shows the tested code);
//   - the signatures page names every header of docs/receiving-webhooks.md section 2;
//   - every route of public-sources.json exists in dist/ and has a <title> and a meta description.
// The operation, schema, status, error-code and delivery-state rules of Section 6.7 start with the
// API reference (DD.2) and the errors reference (DD.4); OPERATION_RULES_FROM records that, and the
// check reports them as not applicable until a route of the reference is listed.
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { htmlText } from './check-claims.ts';
import { MalformedMarkupError, decodeEntities, stripMarkup } from './lib/html.ts';
import { numberedSection } from './lib/markdown.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { loadPublicSources, readPublishedFile, type PublicSources } from './lib/sources.ts';

export const VERIFY_GUIDE_ROUTE = '/guides/verify-signatures/';
export const SIGNATURES_ROUTE = '/concepts/webhook-signatures/';
export const OPERATION_RULES_FROM = 'DD.2';

export interface CompletenessInputs {
  sources: PublicSources;
  /** route -> built HTML. */
  pages: Record<string, string>;
  /** language -> verify sample text. */
  verifySamples: Record<string, string>;
  /** docs/receiving-webhooks.md */
  receiverContract: string;
}

/** The header names of the table in section 2 of the receiver contract. */
export function contractHeaders(markdown: string): string[] {
  const section = numberedSection(markdown, 2) ?? '';
  return [...section.matchAll(/^\| `([a-z-]+)` \|/gm)].map((match) => match[1]!);
}

/**
 * The text of every code block of a built page. Expressive Code renders one
 * <div class="ec-line"><div class="code">...</div></div> per line, and an empty line as a code
 * element that holds a single newline. The markup is removed by stripMarkup(), which throws on
 * malformed markup, and only then are character references decoded (in one pass), so an encoded
 * `&lt;` in the code is kept as `<` while no tag can survive into the text.
 */
export function codeTexts(html: string): string[] {
  return [...html.matchAll(/<pre\b[^>]*>([\s\S]*?)<\/pre>/g)].map((block) => {
    const lines = [...block[1]!.matchAll(/<div class="ec-line[^"]*"><div class="code">([\s\S]*?)<\/div><\/div>/g)]
      .map((line) => decodeEntities(stripMarkup(line[1]!)).replace(/^\n$/, ''));
    return lines.length > 0 ? lines.join('\n') : decodeEntities(stripMarkup(block[1]!));
  });
}

/** The result of reading one page, or null after reporting its malformed markup with the page's route. */
function readable<T>(route: string, read: () => T, problems: string[]): T | null {
  try {
    return read();
  } catch (error) {
    if (!(error instanceof MalformedMarkupError)) throw error;
    problems.push(`completeness: ${route}: ${error.message}`);
    return null;
  }
}

export function check(inputs: CompletenessInputs): string[] {
  const problems: string[] = [];
  for (const page of [...inputs.sources.pages.map((entry) => entry.route)]) {
    const html = inputs.pages[page];
    if (html === undefined) {
      problems.push(`completeness: the route ${page} is not built`);
      continue;
    }
    if (!/<title>[^<]+<\/title>/.test(html)) problems.push(`completeness: ${page} has no <title>`);
    if (!/<meta name="description" content="[^"]+"/.test(html)) problems.push(`completeness: ${page} has no meta description`);
  }
  const guide = inputs.pages[VERIFY_GUIDE_ROUTE];
  if (guide === undefined) {
    problems.push(`completeness: the verification guide ${VERIFY_GUIDE_ROUTE} is not built`);
  } else {
    const blocks = readable(VERIFY_GUIDE_ROUTE, () => codeTexts(guide).map((block) => block.trim()), problems);
    if (blocks !== null) {
      for (const [language, sample] of Object.entries(inputs.verifySamples)) {
        if (!blocks.includes(sample.trim())) {
          problems.push(`completeness: ${VERIFY_GUIDE_ROUTE} does not show the ${language} verify sample exactly as tested`);
        }
      }
    }
  }
  const signatures = inputs.pages[SIGNATURES_ROUTE];
  const headers = contractHeaders(inputs.receiverContract);
  if (headers.length === 0) {
    problems.push('completeness: docs/receiving-webhooks.md section 2 lists no header');
  }
  // An unbuilt page names no header; a malformed one is reported once, by readable().
  const signatureText = signatures === undefined ? '' : readable(SIGNATURES_ROUTE, () => htmlText(signatures), problems);
  if (signatureText !== null) {
    for (const header of headers) {
      if (!signatureText.includes(header)) {
        problems.push(`completeness: ${SIGNATURES_ROUTE} does not name the delivery header ${header}`);
      }
    }
  }
  return problems;
}

export function verifySamples(sources: PublicSources): Record<string, string> {
  const samples: Record<string, string> = {};
  for (const file of sources.published.filter((entry) => /^docs-site\/samples\/[^/]+\/(?:verify\.[a-z]+|WebhookVerifier\.java)$/.test(entry))) {
    samples[file.split('/')[2]!] = readPublishedFile(file, sources);
  }
  const directories = readdirSync(path.join(SITE_ROOT, 'samples'), { withFileTypes: true })
    .filter((entry) => entry.isDirectory()).map((entry) => entry.name);
  for (const language of directories) {
    const hasVerify = readdirSync(path.join(SITE_ROOT, 'samples', language)).some((file) => /^(?:verify\.[a-z]+|WebhookVerifier\.java)$/.test(file));
    if (hasVerify && !(language in samples)) {
      samples[language] = `missing: samples/${language} has a verify file that public-sources.json does not publish`;
    }
  }
  return samples;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  const sources = loadPublicSources();
  const pages: Record<string, string> = {};
  for (const route of sources.pages.map((page) => page.route)) {
    const file = path.join(values.dist, route, 'index.html');
    if (existsSync(file)) pages[route] = readFileSync(file, 'utf8');
  }
  const problems = check({ sources, pages, verifySamples: verifySamples(sources),
    receiverContract: readPublishedFile('docs/receiving-webhooks.md', sources) });
  console.log(`completeness: ${Object.keys(pages).length} pages; operation, schema and error rules start with ${OPERATION_RULES_FROM} (not applicable)`);
  return report('completeness', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
