// The public OpenAPI projection (docs/DEVELOPER_DOCS_PLAN.md Section 6.3, D-DD21).
//
// Usage (from docs-site/): node scripts/public-openapi.ts [--contract FILE] [--out FILE]
//
// Reads docs/openapi.yaml (at DOCS_CONTRACT_REF when set) and writes build/public-openapi.json:
// every path under /v1/console/, the console tag, the consoleBearer scheme, every x- extension and
// every component that is no longer referenced are removed; servers becomes the public API origin;
// every description, summary and title goes through the brand substitution step of src/brand.ts.
// It then fails when the projection still holds a console path, tag or scheme (also in text), an
// x- extension, a server other than the public API origin or any internal reference
// (scripts/lib/internal-references.ts). There is no tolerated reference: since DD.2 the contract
// keeps its internal references in YAML comments, which the projection never sees. The API
// reference pages are built from the same projection (src/reference/model.ts), so a build fails on
// the same problems.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parse } from 'yaml';
import { applyBrand, origins } from '../src/brand.ts';
import { internalReferences } from './lib/internal-references.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readPublishedFile } from './lib/sources.ts';

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
export type JsonObject = { [key: string]: Json };

export interface ProjectionFinding {
  pointer: string;
  rule: string;
  match: string;
}

const CONSOLE_PATH_PREFIX = '/v1/console/';
const CONSOLE_TAG = 'console';
const CONSOLE_SCHEME = 'consoleBearer';
const TEXT_KEYS = new Set(['description', 'summary', 'title']);

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function escapePointer(key: string): string {
  return key.replaceAll('~', '~0').replaceAll('/', '~1');
}

/** Deep copy without x- extensions; text fields pass through the brand substitution. */
function clean(value: Json, key = ''): Json {
  if (Array.isArray(value)) {
    return value.map((item) => clean(item));
  }
  if (isObject(value)) {
    const result: JsonObject = {};
    for (const [name, child] of Object.entries(value)) {
      if (!name.startsWith('x-')) {
        result[name] = clean(child, name);
      }
    }
    return result;
  }
  return typeof value === 'string' && TEXT_KEYS.has(key) ? applyBrand(value) : value;
}

function references(value: Json, found: Set<string>): Set<string> {
  if (Array.isArray(value)) {
    value.forEach((item) => references(item, found));
  } else if (isObject(value)) {
    for (const [name, child] of Object.entries(value)) {
      if (name === '$ref' && typeof child === 'string' && child.startsWith('#/components/')) {
        found.add(child);
      } else {
        references(child, found);
      }
    }
  }
  return found;
}

/** Removes components that nothing outside the components section references, transitively. */
function pruneComponents(document: JsonObject): void {
  const components = document.components;
  if (!isObject(components)) {
    return;
  }
  for (;;) {
    const { components: _ignored, ...outside } = document;
    const used = references(outside as Json, new Set());
    // References from components that are themselves used.
    let grew = true;
    while (grew) {
      grew = false;
      for (const reference of [...used]) {
        const [, , section, name] = reference.split('/');
        const target = isObject(components[section!]) ? (components[section!] as JsonObject)[name!] : undefined;
        if (target !== undefined) {
          for (const inner of references(target, new Set())) {
            if (!used.has(inner)) {
              used.add(inner);
              grew = true;
            }
          }
        }
      }
    }
    let removed = false;
    for (const [section, entries] of Object.entries(components)) {
      if (!isObject(entries) || section === 'securitySchemes') {
        continue;
      }
      for (const name of Object.keys(entries)) {
        if (!used.has(`#/components/${section}/${escapePointer(name)}`)) {
          delete entries[name];
          removed = true;
        }
      }
      if (Object.keys(entries).length === 0) {
        delete components[section];
      }
    }
    if (!removed) {
      return;
    }
  }
}

/** The projection of a parsed contract. */
export function project(contract: JsonObject): JsonObject {
  const document = clean(contract) as JsonObject;
  if (isObject(document.paths)) {
    for (const route of Object.keys(document.paths)) {
      if (route.startsWith(CONSOLE_PATH_PREFIX)) {
        delete document.paths[route];
      }
    }
  }
  if (Array.isArray(document.tags)) {
    document.tags = document.tags.filter((tag) => !(isObject(tag) && tag.name === CONSOLE_TAG));
  }
  const components = document.components;
  if (isObject(components) && isObject(components.securitySchemes)) {
    delete components.securitySchemes[CONSOLE_SCHEME];
  }
  document.servers = [{ url: origins.api }];
  pruneComponents(document);
  return document;
}

/** Internal references in the text fields of the projection, with their JSON pointers. */
export function findInternalReferences(value: Json, pointer = ''): ProjectionFinding[] {
  if (Array.isArray(value)) {
    return value.flatMap((item, index) => findInternalReferences(item, `${pointer}/${index}`));
  }
  if (isObject(value)) {
    return Object.entries(value).flatMap(([name, child]) => findInternalReferences(child, `${pointer}/${escapePointer(name)}`));
  }
  if (typeof value !== 'string') {
    return [];
  }
  return internalReferences(value).map((finding) => ({ pointer, ...finding }));
}

/** Every string of a document with its JSON pointer. */
function strings(value: Json, pointer = ''): { pointer: string; text: string }[] {
  if (Array.isArray(value)) {
    return value.flatMap((item, index) => strings(item, `${pointer}/${index}`));
  }
  if (isObject(value)) {
    return Object.entries(value).flatMap(([name, child]) => strings(child, `${pointer}/${escapePointer(name)}`));
  }
  return typeof value === 'string' ? [{ pointer, text: value }] : [];
}

/** Every key of a document with its JSON pointer. */
function keys(value: Json, pointer = ''): { pointer: string; key: string }[] {
  if (Array.isArray(value)) {
    return value.flatMap((item, index) => keys(item, `${pointer}/${index}`));
  }
  if (!isObject(value)) {
    return [];
  }
  return Object.entries(value).flatMap(([name, child]) => [{ pointer, key: name },
    ...keys(child, `${pointer}/${escapePointer(name)}`)]);
}

/** A mention of an x- extension in public text (the projection drops them, so the text would point at nothing). */
const EXTENSION_MENTION = /\bx-[a-z][a-z0-9]*(?:-[a-z0-9]+)*/;
/** A mention of the console in public text (the console API is not part of the public reference). */
const CONSOLE_MENTION = /\bconsole\b/i;

/**
 * The problems of a projection (acceptance criterion 1 of DD.2): a console path, tag or security
 * scheme, a mention of the console or of a console path in any text, an x- extension or a mention
 * of one in any text, servers other than exactly the public API origin, and every internal
 * reference. An empty list is the only acceptable result.
 */
export function projectionProblems(projection: JsonObject): string[] {
  const problems: string[] = [];
  for (const route of Object.keys(isObject(projection.paths) ? projection.paths : {})) {
    if (route.startsWith(CONSOLE_PATH_PREFIX)) problems.push(`public-openapi: console path ${route}`);
  }
  const tags = Array.isArray(projection.tags) ? projection.tags : [];
  if (tags.some((tag) => isObject(tag) && tag.name === CONSOLE_TAG)) problems.push('public-openapi: the console tag');
  const components = isObject(projection.components) ? projection.components : {};
  if (isObject(components.securitySchemes) && CONSOLE_SCHEME in components.securitySchemes) {
    problems.push(`public-openapi: the ${CONSOLE_SCHEME} security scheme`);
  }
  for (const { pointer, text } of strings(projection)) {
    if (text.includes('/v1/console')) problems.push(`public-openapi: console path in the text at ${pointer}`);
    else if (CONSOLE_MENTION.test(text)) problems.push(`public-openapi: the console is mentioned in the text at ${pointer}`);
    const extension = EXTENSION_MENTION.exec(text);
    if (extension) problems.push(`public-openapi: the extension ${extension[0]} is mentioned in the text at ${pointer}`);
  }
  for (const { pointer, key } of keys(projection)) {
    if (key.startsWith('x-')) problems.push(`public-openapi: extension ${key} at ${pointer || '/'}`);
  }
  if (JSON.stringify(projection.servers) !== JSON.stringify([{ url: origins.api }])) {
    problems.push(`public-openapi: servers must be exactly ${origins.api}, found ${JSON.stringify(projection.servers)}`);
  }
  for (const finding of findInternalReferences(projection)) {
    problems.push(`public-openapi: internal reference in the projection: ${finding.pointer} ${finding.rule} ${finding.match}`);
  }
  return problems;
}

/** The projection of the contract text (docs/openapi.yaml at DOCS_CONTRACT_REF by default) and its problems. */
export function publicProjection(text: string = readPublishedFile('docs/openapi.yaml')): { projection: JsonObject; problems: string[] } {
  const projection = project(parse(text) as JsonObject);
  return { projection, problems: projectionProblems(projection) };
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    contract: { type: 'string' },
    out: { type: 'string', default: path.join(SITE_ROOT, 'build', 'public-openapi.json') },
  } });
  const { projection, problems } = publicProjection(values.contract ? readFileSync(values.contract, 'utf8') : undefined);
  mkdirSync(path.dirname(values.out), { recursive: true });
  writeFileSync(values.out, JSON.stringify(projection, null, 2) + '\n');
  const paths = Object.keys((projection.paths as JsonObject | undefined) ?? {}).length;
  console.log(`public-openapi: ${paths} paths, ${problems.length} problems`);
  return report('public-openapi', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
