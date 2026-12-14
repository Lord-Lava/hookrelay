// The reference-completeness check (docs/DEVELOPER_DOCS_PLAN.md Section 6.7).
//
// Usage (from docs-site/, after the build): node scripts/check-completeness.ts [--dist DIR]
//
// Reads the built pages, not the sources, so a renderer or component change cannot hide a gap:
//   - every route of public-sources.json (content pages and generated routes) exists in dist/ and
//     has a <title> and a meta description;
//   - the verification guide shows a sample for every language under samples/ that has a verify
//     file, and each sample's text is in the page exactly (the page shows the tested code);
//   - the signatures page names every header of docs/receiving-webhooks.md section 2;
//   - API reference (DD.2): every operation of the public projection has its page (the route of
//     src/reference/model.ts), which names its method and path, shows its curl and four language
//     samples exactly as tested and has an anchor for every documented response status; the
//     webhook request has its page, which names every header and shows every verify sample; and
//     every schema that a public operation or the webhook request references (transitively) has its
//     anchor on the schemas page.
//   - concepts and guides (DD.3): the lifecycle page shows every DeliveryStatus value, in its diagram
//     (a data-state node) and its text, and its diagram draws every legal transition and no other
//     (data-from and data-to edges); every DeliveryErrorCode row has a remedy in remedies.json, no
//     remedy names a code the table does not have, and the troubleshooting guide has a section for
//     every code (its code-… anchor) that shows the code's own remedy.
// The errors-reference rule (every status of every operation in the errors reference) starts with
// DD.4.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { htmlText } from './check-claims.ts';
import { MalformedMarkupError, decodeEntities, stripMarkup } from './lib/html.ts';
import { numberedSection } from './lib/markdown.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readRegularFile } from './lib/regular-file.ts';
import { loadPublicSources, readPublishedFile, type PublicSources } from './lib/sources.ts';
import { referencedSchemas, reference, schemaAnchor, SCHEMAS_ROUTE, type Reference } from '../src/reference/model.ts';
import { deliveryStates, errorCodeRows } from '../src/reference/lifecycle.ts';
import { applyBrandTokens } from '../src/brand.ts';
import type { JsonObject } from './public-openapi.ts';
import { responseAnchor } from '../src/reference/format.ts';

export const VERIFY_GUIDE_ROUTE = '/guides/verify-signatures/';
export const SIGNATURES_ROUTE = '/concepts/webhook-signatures/';
export const LIFECYCLE_ROUTE = '/concepts/delivery-lifecycle/';
export const TROUBLESHOOTING_ROUTE = '/guides/troubleshoot-deliveries/';

export interface CompletenessInputs {
  sources: PublicSources;
  /** route -> built HTML. */
  pages: Record<string, string>;
  /** language -> verify sample text. */
  verifySamples: Record<string, string>;
  /** docs/receiving-webhooks.md */
  receiverContract: string;
  /** The API reference model of the public projection; omitted, the reference rules do not run. */
  reference?: Reference;
  /** Repository path -> text of every sample a reference page shows. */
  samples?: Record<string, string>;
  /** remedies.json's remedies (code -> text); with the reference, the concept rules run. */
  remedies?: Record<string, string>;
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

/** The ids of a page's elements. */
function ids(html: string): Set<string> {
  return new Set([...html.matchAll(/\sid="([^"]+)"/g)].map((match) => match[1]!));
}

/** The visible text of a page with runs of white space as one space. */
function flatText(html: string): string {
  return htmlText(html).replace(/\s+/g, ' ');
}

/** The reference rules of Section 6.7 for operations, the webhook request and schemas. */
export function referenceProblems(model: Reference, pages: Record<string, string>, samples: Record<string, string>,
  verifySamples: Record<string, string>): string[] {
  const problems: string[] = [];
  for (const operation of model.operations) {
    const html = pages[operation.route];
    if (html === undefined) {
      problems.push(`completeness: ${operation.operationId} (${operation.method.toUpperCase()} ${operation.path}) has no page at ${operation.route}`);
      continue;
    }
    const text = readable(operation.route, () => flatText(html), problems);
    const blocks = readable(operation.route, () => codeTexts(html).map((block) => block.trim()), problems);
    if (text !== null && !text.includes(`${operation.method.toUpperCase()} ${operation.path}`)) {
      problems.push(`completeness: ${operation.route} does not name ${operation.method.toUpperCase()} ${operation.path}`);
    }
    for (const [language, file] of Object.entries(operation.samples)) {
      const sample = samples[file];
      if (blocks !== null && (sample === undefined || !blocks.includes(sample.trim()))) {
        problems.push(`completeness: ${operation.route} does not show the ${language} sample ${file} exactly as tested`);
      }
    }
    const anchors = ids(html);
    for (const response of operation.responses) {
      if (!anchors.has(responseAnchor(response.status))) {
        problems.push(`completeness: ${operation.route} does not document the response ${response.status}`);
      }
    }
  }
  for (const webhook of model.webhooks) {
    const html = pages[webhook.route];
    if (html === undefined) {
      problems.push(`completeness: the webhook request ${webhook.key} has no page at ${webhook.route}`);
      continue;
    }
    const text = readable(webhook.route, () => flatText(html), problems);
    const blocks = readable(webhook.route, () => codeTexts(html).map((block) => block.trim()), problems);
    for (const header of webhook.parameters.filter((parameter) => parameter.in === 'header')) {
      if (text !== null && !text.includes(header.name)) problems.push(`completeness: ${webhook.route} does not name the header ${header.name}`);
    }
    for (const [language, sample] of Object.entries(verifySamples)) {
      if (blocks !== null && !blocks.includes(sample.trim())) {
        problems.push(`completeness: ${webhook.route} does not show the ${language} verify sample exactly as tested`);
      }
    }
    const anchors = ids(html);
    for (const response of webhook.responses) {
      if (!anchors.has(responseAnchor(response.status))) problems.push(`completeness: ${webhook.route} does not document the response ${response.status}`);
    }
  }
  const used = referencedSchemas([model.operations, model.webhooks], model.schemas);
  const schemasPage = pages[SCHEMAS_ROUTE];
  if (schemasPage === undefined) {
    problems.push(`completeness: the schemas page ${SCHEMAS_ROUTE} is not built`);
  } else {
    const anchors = ids(schemasPage);
    for (const name of [...used].sort()) {
      if (!anchors.has(schemaAnchor(name))) problems.push(`completeness: the schema ${name} is not rendered on ${SCHEMAS_ROUTE}`);
    }
  }
  return problems;
}

/** The anchor of an error code's row on the troubleshooting guide (src/components/concepts/ErrorCodes.astro). */
export function errorCodeAnchor(code: string): string {
  return `code-${code.toLowerCase().replaceAll('_', '-')}`;
}

/** The DD.3 rules for the lifecycle page and the troubleshooting guide (see the header). */
export function conceptProblems(schemas: Record<string, JsonObject>, pages: Record<string, string>,
  remedies: Record<string, string>): string[] {
  const problems: string[] = [];
  const lifecycle = pages[LIFECYCLE_ROUTE];
  if (lifecycle === undefined) {
    problems.push(`completeness: the lifecycle page ${LIFECYCLE_ROUTE} is not built`);
  } else {
    const text = readable(LIFECYCLE_ROUTE, () => flatText(lifecycle), problems);
    const states = deliveryStates(schemas);
    for (const edge of lifecycle.matchAll(/data-from="([^"]*)" data-to="([^"]*)"/g)) {
      if (!states.some((state) => state.name === edge[1] && state.next.includes(edge[2]!))) {
        problems.push(`completeness: ${LIFECYCLE_ROUTE} draws ${edge[1]} -> ${edge[2]}, which is not a legal transition`);
      }
    }
    for (const state of states) {
      if (text !== null && (!lifecycle.includes(`data-state="${state.name}"`) || !text.includes(state.name))) {
        problems.push(`completeness: ${LIFECYCLE_ROUTE} does not show the delivery state ${state.name}`);
      }
      for (const next of state.next) {
        if (!lifecycle.includes(`data-from="${state.name}" data-to="${next}"`)) {
          problems.push(`completeness: ${LIFECYCLE_ROUTE} does not draw the transition ${state.name} -> ${next}`);
        }
      }
    }
  }
  const rows = errorCodeRows(schemas);
  for (const row of rows) {
    if (remedies[row.code] === undefined) problems.push(`completeness: the delivery error code ${row.code} has no remedy in remedies.json`);
  }
  for (const code of Object.keys(remedies)) {
    if (!rows.some((row) => row.code === code)) {
      problems.push(`completeness: remedies.json has a remedy for ${code}, which is not a delivery error code`);
    }
  }
  const guide = pages[TROUBLESHOOTING_ROUTE];
  if (guide === undefined) {
    problems.push(`completeness: the troubleshooting guide ${TROUBLESHOOTING_ROUTE} is not built`);
    return problems;
  }
  // Each code's part of the page runs from its anchor to the next code's anchor, so a remedy shared
  // by two codes must be shown in both parts.
  // The start of the tag that carries each code's anchor.
  const starts = rows.map((row) => {
    const at = guide.indexOf(` id="${errorCodeAnchor(row.code)}"`);
    return at < 0 ? -1 : guide.lastIndexOf('<', at);
  });
  rows.forEach((row, index) => {
    const start = starts[index]!;
    if (start < 0) {
      problems.push(`completeness: ${TROUBLESHOOTING_ROUTE} has no row for the delivery error code ${row.code}`);
      return;
    }
    const end = Math.min(...starts.filter((other) => other > start), guide.length);
    // Compared without white space: an inline element such as <code> becomes a space in the text.
    const part = readable(TROUBLESHOOTING_ROUTE, () => flatText(guide.slice(start, end)).replace(/\s+/g, ''), problems);
    const remedy = remedies[row.code];
    const shown = remedy === undefined ? null : applyBrandTokens(remedy).replace(/`([^`]*)`/g, '$1').replace(/\s+/g, '');
    if (part !== null && shown !== null && !part.includes(shown)) {
      problems.push(`completeness: ${TROUBLESHOOTING_ROUTE} does not show the remedy of ${row.code}`);
    }
  });
  return problems;
}

export function check(inputs: CompletenessInputs): string[] {
  const problems: string[] = [];
  for (const page of [...inputs.sources.pages.map((entry) => entry.route), ...inputs.sources.generatedRoutes]) {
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
  if (inputs.reference) {
    problems.push(...referenceProblems(inputs.reference, inputs.pages, inputs.samples ?? {}, inputs.verifySamples));
    if (inputs.remedies) problems.push(...conceptProblems(inputs.reference.schemas, inputs.pages, inputs.remedies));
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
  for (const route of [...sources.pages.map((page) => page.route), ...sources.generatedRoutes]) {
    const file = route.endsWith('.html') ? path.join(values.dist, route) : path.join(values.dist, route, 'index.html');
    const page = readRegularFile(file);
    if (page !== null) pages[route] = page.toString('utf8');
  }
  const model = reference();
  const samples = Object.fromEntries(model.operations.flatMap((operation) => Object.values(operation.samples))
    .filter((file) => sources.published.includes(file)).map((file) => [file, readPublishedFile(file, sources)]));
  // remedies.json is the site's own file, like claims.json; the check-only reader is not needed for it.
  const remedies = (JSON.parse(readFileSync(path.join(SITE_ROOT, 'remedies.json'), 'utf8')) as { remedies: Record<string, string> }).remedies;
  const problems = check({ sources, pages, verifySamples: verifySamples(sources),
    receiverContract: readPublishedFile('docs/receiving-webhooks.md', sources), reference: model, samples, remedies });
  console.log(`completeness: ${Object.keys(pages).length} pages, ${model.operations.length} operations, `
    + `${model.webhooks.length} webhook requests, ${Object.keys(model.schemas).length} schemas`);
  return report('completeness', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
