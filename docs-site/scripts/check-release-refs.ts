// The future-reference check of a release build (docs/DEVELOPER_DOCS_PLAN.md Section 8.3, step DD.4).
//
// Usage (from docs-site/, after the build): node scripts/check-release-refs.ts [--dist DIR]
//
// A build for release tag R reads its contract sources at R, but its pages come from the docs commit
// C, which can be later than R (an erratum). The `since` filter keeps content written for later
// releases out of R's build; this check catches what the filter cannot. A page of R's build fails
// when it names:
//   - an operation "METHOD /v1/..." that R's projection does not have (a query string is ignored;
//     HEAD counts as the GET of its path; a concrete id fits a {parameter} segment, fitsTemplate), a
//     code span that is a /v1/ path R has no operation on, or
//     a link to an operation or webhook reference page that R's projection does not generate: these
//     hold whatever C is, also when C equals R;
//   - an identifier that C's contract has and R's does not (the difference of the two public
//     projections): a /v1/ path token of a code element that fits a later path, judged whole (a
//     curl, Node or Python sample's path, its shell variable or brace expression a parameter), an operationId, a delivery error code or an upper-case enum value as a word, and
//     a schema, a field or another enum value as the whole text of a code span (`Delivery`,
//     `lastErrorCode`), or a field as `Schema.field`.
// An unreleased preview documents C itself and is not checked.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { htmlText } from './check-claims.ts';
import { MalformedMarkupError, decodeEntities, stripMarkup } from './lib/html.ts';
import { REPO_ROOT, SITE_ROOT, report } from './lib/paths.ts';
import { builtTag } from './lib/sources.ts';
import { publicProjection, type Json, type JsonObject } from './public-openapi.ts';
import { errorCodeRows } from '../src/reference/lifecycle.ts';
import { referenceModel } from '../src/reference/model.ts';

/** The identifiers that a public projection defines, by kind. */
export interface ContractIdentifiers {
  /** operationId -> "METHOD path". */
  operations: Map<string, string>;
  /** operationId -> reference route. */
  routes: Map<string, string>;
  /** The operations' path templates. */
  paths: Set<string>;
  /** Every "METHOD path" of the operations. */
  signatures: Set<string>;
  /** Every generated reference route of the operations and webhook requests. */
  referenceRoutes: Set<string>;
  schemas: Set<string>;
  fields: Set<string>;
  errorCodes: Set<string>;
  enumValues: Set<string>;
}

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value);
}

/** Every property name and every string enum value under a schema (depth-first). */
function walkSchema(node: Json | undefined, fields: Set<string>, values: Set<string>): void {
  if (Array.isArray(node)) {
    node.forEach((item) => walkSchema(item, fields, values));
    return;
  }
  if (!isObject(node)) return;
  if (isObject(node.properties)) {
    for (const [name, property] of Object.entries(node.properties)) {
      fields.add(name);
      walkSchema(property, fields, values);
    }
  }
  if (Array.isArray(node.enum)) node.enum.filter((value): value is string => typeof value === 'string').forEach((value) => values.add(value));
  for (const [key, value] of Object.entries(node)) {
    if (key !== 'properties' && key !== 'enum') walkSchema(value, fields, values);
  }
}

/** The identifiers of a public projection. */
export function contractIdentifiers(projection: JsonObject): ContractIdentifiers {
  const model = referenceModel(projection);
  const fields = new Set<string>();
  const enumValues = new Set<string>();
  for (const schema of Object.values(model.schemas)) walkSchema(schema, fields, enumValues);
  for (const operation of model.operations) {
    for (const parameter of operation.parameters) {
      fields.add(parameter.name);
      walkSchema(parameter.schema, fields, enumValues);
    }
  }
  return {
    operations: new Map(model.operations.map((operation) => [operation.operationId, `${operation.method.toUpperCase()} ${operation.path}`])),
    routes: new Map(model.operations.map((operation) => [operation.operationId, operation.route])),
    paths: new Set(model.operations.map((operation) => operation.path)),
    signatures: new Set(model.operations.map((operation) => `${operation.method.toUpperCase()} ${operation.path}`)),
    referenceRoutes: new Set([...model.operations.map((operation) => operation.route), ...model.webhooks.map((webhook) => webhook.route)]),
    schemas: new Set(Object.keys(model.schemas)),
    fields,
    errorCodes: new Set(errorCodeRows(model.schemas).map((row) => row.code)),
    enumValues,
  };
}

/** What the docs commit's contract has and the release's does not. */
export function futureIdentifiers(current: ContractIdentifiers, release: ContractIdentifiers): ContractIdentifiers {
  const minus = (first: Set<string>, second: Set<string>) => new Set([...first].filter((value) => !second.has(value)));
  const operations = new Map([...current.operations].filter(([operationId]) => !release.operations.has(operationId)));
  return {
    operations,
    routes: new Map([...current.routes].filter(([operationId]) => operations.has(operationId))),
    paths: minus(current.paths, release.paths),
    signatures: minus(current.signatures, release.signatures),
    referenceRoutes: minus(current.referenceRoutes, release.referenceRoutes),
    schemas: minus(current.schemas, release.schemas),
    fields: minus(current.fields, release.fields),
    errorCodes: minus(current.errorCodes, release.errorCodes),
    enumValues: minus(current.enumValues, release.enumValues),
  };
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Whether `word` occurs in `text` as a whole word (not inside a longer identifier). */
function hasWord(text: string, word: string): boolean {
  return new RegExp(`(?<![A-Za-z0-9_])${escapeRegExp(word)}(?![A-Za-z0-9_])`).test(text);
}

const SIGNATURE = /\b(GET|POST|PUT|PATCH|DELETE|HEAD) (\/v1\/[^\s?#"'<>)\],;]*[^\s?#"'<>)\],;.:!])/g;

/**
 * Whether a path that a page names fits one of the contract's path templates: the same segments,
 * where a {parameter} segment of the template stands for any one segment (a concrete id such as
 * ep_123, or a parameter of another name).
 */
export function fitsTemplate(named: string, template: string): boolean {
  const first = named.split('/');
  const second = template.split('/');
  return first.length === second.length
    && first.every((segment, index) => segment === second[index] || /^\{[^/{}]+\}$/.test(second[index]!));
}

function knownPath(named: string, templates: Iterable<string>): boolean {
  for (const template of templates) if (fitsTemplate(named, template)) return true;
  return false;
}
const PATH_TOKEN = /\/v1\/[^\s"'`?#<>)\]\\]*/g;
const REFERENCE_LINK = /\shref="(\/api\/[a-z0-9-]+\/[a-z0-9-]+\/)(?:#[^"]*)?"/g;

/** The problems of one built page (its route and HTML) against the release's contract and the future identifiers. */
export function pageProblems(route: string, html: string, release: ContractIdentifiers, future: ContractIdentifiers): string[] {
  const problems: string[] = [];
  let text: string;
  let codes: string[];
  try {
    text = htmlText(html).replace(/\s+/g, ' ');
    // A code block's lines are div elements: each ends a line, so no token runs on into the next.
    codes = [...html.matchAll(/<code\b[^>]*>([\s\S]*?)<\/code>/g)]
      .map((match) => decodeEntities(stripMarkup(match[1]!, (tag) => (tag === 'div' ? '\n' : ''))).trim());
  } catch (error) {
    if (!(error instanceof MalformedMarkupError)) throw error;
    return [`release-refs: ${route}: ${error.message}`];
  }
  const found = (kind: string, name: string) => problems.push(`release-refs: ${route} names the ${kind} ${name}, which the documented release's contract does not have`);
  const seen = new Set<string>();
  const once = (kind: string, name: string) => {
    if (!seen.has(`${kind} ${name}`)) found(kind, name);
    seen.add(`${kind} ${name}`);
  };
  for (const operationId of future.operations.keys()) if (hasWord(text, operationId)) once('operation', operationId);
  const named = new Set<string>();
  for (const match of text.matchAll(SIGNATURE)) {
    const [method, pathTemplate] = [match[1]!, match[2]!];
    const asGet = method === 'HEAD' ? 'GET' : method;
    const templates = [...release.signatures].filter((signature) => signature.startsWith(`${asGet} `))
      .map((signature) => signature.slice(signature.indexOf(' ') + 1));
    // A fixed path of the later contract is a future reference even where a release parameter would fit it.
    if (future.signatures.has(`${asGet} ${pathTemplate}`) || !knownPath(pathTemplate, templates)) {
      once('operation', `${method} ${pathTemplate}`);
      named.add(pathTemplate);
    }
  }
  for (const code of codes) {
    // Every /v1/ path token of a code element: a span that is a path, or a path in a curl line, where a
    // shell variable ($ENDPOINT_ID) stands in a parameter segment. A whole token is judged, so a later
    // path that is a prefix of a release path is not found inside it.
    const wholeSpan = /^\/v1\/[^\s?#]*/.exec(code)?.[0];
    // A brace expression that is not a plain name ({os.environ['ENDPOINT_ID']} of a Python sample)
    // is one parameter segment; {endpointId} and ${ENDPOINT_ID} already are.
    for (const match of code.replace(/\{[^{}]*[^\w{}][^{}]*\}/g, '{p}').matchAll(PATH_TOKEN)) {
      const token = match[0].replace(/[.,:;!]+$/, '');
      if (named.has(token)) continue;
      const laterPath = future.paths.has(token) || (!knownPath(token, release.paths) && knownPath(token, future.paths));
      const unknownSpan = token === wholeSpan && wholeSpan === code.split('?')[0] && !knownPath(token, release.paths);
      if (laterPath || unknownSpan) {
        once('path', token);
        named.add(token);
      }
    }
  }
  for (const match of html.matchAll(REFERENCE_LINK)) {
    if (!release.referenceRoutes.has(match[1]!)) once('reference page of', match[1]!);
  }
  for (const code of future.errorCodes) if (hasWord(text, code)) once('delivery error code', code);
  for (const value of future.enumValues) {
    if (/^[A-Z][A-Z0-9_]*$/.test(value) ? hasWord(text, value) : codes.includes(value)) once('value', value);
  }
  for (const code of new Set(codes)) {
    const [schema, field] = code.split('.');
    if (future.schemas.has(code)) once('schema', code);
    else if (future.fields.has(code)) once('field', code);
    else if (field !== undefined && schema !== undefined && /^[A-Z]\w*$/.test(schema) && future.fields.has(field)) once('field', code);
  }
  return problems;
}

function htmlFiles(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(directory, entry.name);
    return entry.isDirectory() ? htmlFiles(full) : entry.name.endsWith('.html') ? [full] : [];
  });
}

export function check(pages: Record<string, string>, current: JsonObject, release: JsonObject): string[] {
  const releaseIdentifiers = contractIdentifiers(release);
  const future = futureIdentifiers(contractIdentifiers(current), releaseIdentifiers);
  return Object.entries(pages).flatMap(([route, html]) => pageProblems(route, html, releaseIdentifiers, future));
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: { dist: { type: 'string', default: path.join(SITE_ROOT, 'dist') } } });
  const dist = path.resolve(values.dist);
  const tag = builtTag(dist);
  if (tag === null) {
    console.log('release-refs: an unreleased preview documents its own commit; nothing to compare');
    return report('release-refs', []);
  }
  if (process.env.DOCS_CONTRACT_REF?.trim() !== tag) {
    return report('release-refs', [`release-refs: the build documents ${tag}, but DOCS_CONTRACT_REF is not that tag`]);
  }
  // The docs commit's own contract is the working tree's (the checkout of C); R's is read at the tag.
  const current = publicProjection(readFileSync(path.join(REPO_ROOT, 'docs/openapi.yaml'), 'utf8'));
  const release = publicProjection();
  const projectionProblems = [...current.problems, ...release.problems];
  if (projectionProblems.length > 0) return report('release-refs', projectionProblems.map((problem) => `release-refs: ${problem}`));
  const pages = Object.fromEntries(htmlFiles(dist).map((file) => [`/${path.relative(dist, file).split(path.sep).join('/')}`, readFileSync(file, 'utf8')]));
  const problems = check(pages, current.projection, release.projection);
  console.log(`release-refs: ${Object.keys(pages).length} pages of ${tag} checked against the docs commit's contract`);
  return report('release-refs', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
