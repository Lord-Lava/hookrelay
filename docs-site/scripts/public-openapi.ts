// The public OpenAPI projection (docs/DEVELOPER_DOCS_PLAN.md Section 6.3, D-DD21).
//
// Usage (from docs-site/): node scripts/public-openapi.ts [--contract FILE] [--out FILE] [--baseline FILE]
//
// Reads docs/openapi.yaml (at DOCS_CONTRACT_REF when set) and writes build/public-openapi.json:
// every path under /v1/console/, the console tag, the consoleBearer scheme, every x- extension and
// every component that is no longer referenced are removed; servers becomes the public API origin;
// every description, summary and title goes through the brand substitution step of src/brand.ts.
// It then fails on any internal reference left in the projection (scripts/lib/internal-references.ts).
//
// Until DD.2 moves the contract's internal references into YAML comments, the references the
// contract carries today are listed in openapi-internal-references.baseline.json, and only those
// are tolerated: a new reference fails, and so does a baseline entry that no longer occurs, so the
// list can only shrink. DD.2 empties it and deletes the option; the projection is not published
// before then (DD.1 publishes no API reference).
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { parse } from 'yaml';
import { applyBrand, origins } from '../src/brand.ts';
import { internalReferences } from './lib/internal-references.ts';
import { SITE_ROOT, report } from './lib/paths.ts';
import { readPublishedFile } from './lib/sources.ts';

type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
type JsonObject = { [key: string]: Json };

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

/** The violations of the projection against the ratchet baseline (an empty list: no tolerance). */
export function compareWithBaseline(findings: ProjectionFinding[], baseline: ProjectionFinding[]): string[] {
  const key = (finding: ProjectionFinding) => `${finding.pointer} ${finding.rule} ${finding.match}`;
  const found = new Set(findings.map(key));
  const tolerated = new Set(baseline.map(key));
  const violations = [...found].filter((entry) => !tolerated.has(entry))
    .map((entry) => `public-openapi: internal reference in the projection: ${entry}`);
  violations.push(...[...tolerated].filter((entry) => !found.has(entry))
    .map((entry) => `public-openapi: baseline entry no longer occurs (remove it): ${entry}`));
  return violations;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  const { values } = parseArgs({ args: argv, options: {
    contract: { type: 'string' },
    out: { type: 'string', default: path.join(SITE_ROOT, 'build', 'public-openapi.json') },
    baseline: { type: 'string', default: path.join(SITE_ROOT, 'openapi-internal-references.baseline.json') },
    'write-baseline': { type: 'boolean', default: false },
  } });
  const text = values.contract ? readFileSync(values.contract, 'utf8') : readPublishedFile('docs/openapi.yaml');
  const projection = project(parse(text) as JsonObject);
  mkdirSync(path.dirname(values.out), { recursive: true });
  writeFileSync(values.out, JSON.stringify(projection, null, 2) + '\n');
  const findings = findInternalReferences(projection);
  if (values['write-baseline']) {
    writeFileSync(values.baseline, JSON.stringify(findings, null, 2) + '\n');
  }
  const baseline = JSON.parse(readFileSync(values.baseline, 'utf8')) as ProjectionFinding[];
  const paths = Object.keys((projection.paths as JsonObject | undefined) ?? {}).length;
  console.log(`public-openapi: ${paths} paths, ${findings.length} internal references (${baseline.length} tolerated until DD.2)`);
  return report('public-openapi', compareWithBaseline(findings, baseline));
}

if (import.meta.main) {
  process.exitCode = main();
}
