// The static request-sample check (docs/DEVELOPER_DOCS_PLAN.md Section 6.5, "Request tests").
//
// Usage (from docs-site/): node scripts/check-requests.ts
//
// Every operation of the public projection has a request sample in curl, Node.js, Python, Go and Java
// (the files of src/reference/model.ts's samplePaths, which the operation pages show verbatim). Each
// sample is parsed into method, URL, headers and body, and must match the operation it belongs to:
// - the method and the path template of that operation (a sample for an unknown path or for another
//   operation fails), each path parameter read from the environment variable named after it;
// - only declared headers: the security scheme's (X-Api-Key, required), the operation's header
//   parameters (required ones present) and Content-Type exactly when a body is sent, with a media
//   type the operation declares; the API key read from API_KEY and, for an operation that takes an
//   Idempotency-Key, that header always sent and read from IDEMPOTENCY_KEY (HEADER_VARIABLES), so a
//   literal key or a key generated per run fails;
// - only declared query parameters, each value valid against its schema;
// - a body exactly when the operation has one (required ones present), valid JSON that the body
//   schema accepts and that sends documented members only (scripts/lib/schema.ts).
// Samples are written in one plain shape per language so the parse is exact; a sample this parser
// cannot read fails instead of being skipped. Live execution against a running stack is DD.3.
import { parseArgs } from 'node:util';
import { report } from './lib/paths.ts';
import { validate } from './lib/schema.ts';
import { loadPublicSources, readPublishedFile, type PublicSources } from './lib/sources.ts';
import type { Json } from './public-openapi.ts';
import { environmentName, reference, SAMPLE_LANGUAGES, type Operation, type Reference, type SampleLanguage } from '../src/reference/model.ts';

export interface ParsedRequest {
  method: string;
  /** The URL after the API base, with every environment value as {NAME}: /v1/deliveries/{DELIVERY_ID}?limit=20. */
  url: string;
  /** Each header's value as written, or {NAME} when it is read from the environment variable NAME. */
  headers: { name: string; value: string }[];
  body: string | null;
}

/**
 * The headers whose value a sample must read from an environment variable: the API key (never a
 * literal in a published sample) and the idempotency key (the client's own stable ID, sent again
 * unchanged when a request is repeated; docs-site/src/content/docs/api/idempotency.mdx).
 */
export const HEADER_VARIABLES: Readonly<Record<string, string>> = {
  'x-api-key': 'API_KEY',
  'idempotency-key': 'IDEMPOTENCY_KEY',
};

/** The language's expression that reads an environment variable, with the name in its first or second group. */
const ENVIRONMENT_READ: Readonly<Record<SampleLanguage, RegExp>> = {
  curl: /^\$(?:([A-Z][A-Z_]*)|\{([A-Z][A-Z_]*)(?::\?[^}]*)?\})$/,
  node: /^process\.env\.([A-Z][A-Z_]*)$/,
  python: /^os\.environ(?:\["([A-Z][A-Z_]*)"\]|\.get\("([A-Z][A-Z_]*)"\))$/,
  go: /^os\.Getenv\("([A-Z][A-Z_]*)"\)$/,
  java: /^System\.getenv\("([A-Z][A-Z_]*)"\)$/,
};

/** A local variable assigned once from an environment read: name -> variable (Node.js: process.env's destructured names). */
function environmentAliases(language: SampleLanguage, text: string): Map<string, string> {
  const aliases = new Map<string, string>();
  if (language === 'node') {
    for (const name of /const \{([^}]*)\} = process\.env;/.exec(text)?.[1]?.split(',') ?? []) {
      if (/^[A-Z][A-Z_]*$/.test(name.trim())) aliases.set(name.trim(), name.trim());
    }
    return aliases;
  }
  const assignment = { curl: null, python: /^(\w+) = (.+)$/gm, go: /^\t(\w+) := (.+)$/gm, java: /^\s*String (\w+) = (.+);$/gm }[language];
  for (const match of assignment === null ? [] : text.matchAll(assignment)) {
    const read = ENVIRONMENT_READ[language].exec(match[2]!.trim());
    const name = read?.[1] ?? read?.[2];
    // Only a variable assigned exactly once is an alias: a later reassignment could replace the value.
    const assignments = text.match(new RegExp(`(?:^|[^\\w.])${match[1]!}\\s*(?::=|=(?!=))`, 'gm'))?.length ?? 0;
    if (name !== undefined && assignments === 1) aliases.set(match[1]!, name);
  }
  return aliases;
}

/** A header value as {NAME} when it reads the environment variable NAME, directly or through an alias. */
function headerValue(language: SampleLanguage, expression: string, aliases: Map<string, string>): string {
  const read = ENVIRONMENT_READ[language].exec(expression);
  const name = read?.[1] ?? read?.[2] ?? aliases.get(expression);
  return name === undefined ? expression : `{${name}}`;
}

/** The concatenation `a + "b" + c(...)` as a template, with each environment read as {NAME}. */
function concatenation(expression: string, read: RegExp): string | null {
  const parts = expression.split(/\s*\+\s*/);
  let url = '';
  for (const part of parts) {
    const environment = read.exec(part);
    const literal = /^"((?:[^"\\]|\\.)*)"$/.exec(part);
    if (environment) url += `{${environment[1]}}`;
    else if (literal) url += JSON.parse(`"${literal[1]}"`) as string;
    else return null;
  }
  return url;
}

function headerList(names: string[], values: string[]): { name: string; value: string }[] {
  return names.map((name, index) => ({ name, value: values[index] ?? '' }));
}

/** The request a sample makes, or a reason why it cannot be read. */
export function parseSample(language: SampleLanguage, text: string): ParsedRequest | string {
  const parsed = parseShape(language, text);
  if (typeof parsed === 'string') return parsed;
  const aliases = environmentAliases(language, text);
  return { ...parsed, headers: parsed.headers.map((header) => ({ ...header, value: headerValue(language, header.value, aliases) })) };
}

/** The request of a sample with each header value as written (quotes removed from literals). */
function parseShape(language: SampleLanguage, text: string): ParsedRequest | string {
  if (language === 'curl') {
    if (/\s(?:-X|-H|-d|--data-raw|--data-binary|--json|--url)\b/.test(text)) {
      return 'use --request, --header and --data only';
    }
    const target = /--request ([A-Z]+) "\$API_BASE([^"]*)"/.exec(text);
    if (!target) return 'no --request METHOD "$API_BASE/..." line';
    const headers = [...text.matchAll(/--header (['"])(.*?)\1/g)].map((match) => match[2]!);
    return {
      method: target[1]!, url: target[2]!.replace(/\$([A-Z][A-Z_]*)/g, '{$1}'),
      headers: headers.map((header) => ({ name: header.slice(0, header.indexOf(':')).trim(), value: header.slice(header.indexOf(':') + 1).trim() })),
      body: /--data '([^']*)'/.exec(text)?.[1] ?? null,
    };
  }
  if (language === 'node') {
    const target = /fetch\(`\$\{API_BASE\}([^`]*)`/.exec(text);
    const method = /\bmethod: '([A-Z]+)'/.exec(text);
    const block = /\bheaders: \{([^}]*)\}/.exec(text);
    if (!target || !method || !block) return 'no fetch(`${API_BASE}...`, { method, headers }) call';
    const entries = [...block[1]!.matchAll(/'([^']+)':\s*([^,\n]+)/g)];
    return {
      method: method[1]!, url: target[1]!.replace(/\$\{([A-Z][A-Z_]*)\}/g, '{$1}'),
      headers: headerList(entries.map((entry) => entry[1]!), entries.map((entry) => entry[2]!.trim().replace(/^'|'$/g, ''))),
      body: /\bbody: '([^']*)'/.exec(text)?.[1] ?? null,
    };
  }
  if (language === 'python') {
    const target = /f"\{os\.environ\['API_BASE'\]\}([^"]*)"/.exec(text);
    const method = /\bmethod="([A-Z]+)"/.exec(text);
    const block = /\bheaders=\{([^}]*)\}/.exec(text);
    if (!target || !method || !block) return "no urllib.request.Request(f\"{os.environ['API_BASE']}...\", method=..., headers={...}) call";
    const entries = [...block[1]!.matchAll(/"([^"]+)":\s*([^,\n]+)/g)];
    return {
      method: method[1]!, url: target[1]!.replace(/\{os\.environ\['([A-Z][A-Z_]*)'\]\}/g, '{$1}'),
      headers: headerList(entries.map((entry) => entry[1]!), entries.map((entry) => entry[2]!.trim().replace(/^"|"$/g, ''))),
      body: /\bdata=b'([^']*)'/.exec(text)?.[1] ?? null,
    };
  }
  if (language === 'go') {
    const assignment = /^\turl := (.+)$/m.exec(text);
    const call = /http\.NewRequest\("([A-Z]+)", url, (nil|strings\.NewReader\(`([^`]*)`\))\)/.exec(text);
    if (!assignment || !call) return 'no url := ... and http.NewRequest("METHOD", url, body) lines';
    const url = concatenation(assignment[1]!, /^os\.Getenv\("([A-Z][A-Z_]*)"\)$/);
    if (url === null || !url.startsWith('{API_BASE}')) return 'the URL is not os.Getenv("API_BASE") + literals and os.Getenv(...)';
    const headers = [...text.matchAll(/request\.Header\.Set\("([^"]+)", ([^)]+\)?)\)/g)];
    return {
      method: call[1]!, url: url.slice('{API_BASE}'.length),
      headers: headerList(headers.map((header) => header[1]!), headers.map((header) => header[2]!.replace(/^"|"$/g, ''))),
      body: call[3] ?? null,
    };
  }
  const assignment = /URI uri = URI\.create\((.+)\);/.exec(text);
  const method = /\.method\("([A-Z]+)", HttpRequest\.BodyPublishers\.(?:noBody\(\)|ofString\("""\n\s*([^\n]*)"""\))\)/.exec(text);
  if (!assignment || !method) return 'no URI.create(...) and .method("METHOD", BodyPublishers...) lines';
  const url = concatenation(assignment[1]!, /^System\.getenv\("([A-Z][A-Z_]*)"\)$/);
  if (url === null || !url.startsWith('{API_BASE}')) return 'the URL is not System.getenv("API_BASE") + literals and System.getenv(...)';
  const headers = [...text.matchAll(/\.header\("([^"]+)", ([^\n]+)\)\s*$/gm)];
  return {
    method: method[1]!, url: url.slice('{API_BASE}'.length),
    headers: headerList(headers.map((header) => header[1]!), headers.map((header) => header[2]!.replace(/^"|"$/g, ''))),
    body: method[2] ?? null,
  };
}

/** A path template with its variables blanked: /v1/deliveries/{deliveryId} -> /v1/deliveries/{}. */
function shape(path: string): string {
  return path.replace(/\{[^}]+\}/g, '{}');
}

/** The value a query or header string has for its schema (integers are numbers). */
function typed(value: string, schema: Record<string, Json>): Json {
  const type = Array.isArray(schema.type) ? schema.type : [schema.type];
  return type.includes('integer') && /^-?\d+$/.test(value) ? Number(value) : value;
}

/** The problems of one sample against the reference (the operation it belongs to is `expected`). */
export function checkSample(file: string, language: SampleLanguage, text: string, expected: Operation, model: Reference): string[] {
  const label = `requests: ${file}`;
  const parsed = parseSample(language, text);
  if (typeof parsed === 'string') return [`${label}: cannot be read: ${parsed}`];
  const [path, query = ''] = parsed.url.split('?', 2) as [string, string | undefined];
  const operation = model.operations.find((candidate) => candidate.method.toUpperCase() === parsed.method
    && shape(candidate.path) === shape(path));
  if (operation === undefined) {
    return [`${label}: ${parsed.method} ${path} is not an operation of the public API (a sample for an unknown path)`];
  }
  const problems: string[] = [];
  if (operation !== expected) {
    problems.push(`${label}: is the sample of ${expected.operationId} but requests ${operation.operationId}`);
  }
  const parameters = [...operation.path.matchAll(/\{([^}]+)\}/g)].map((match) => match[1]!);
  const variables = [...path.matchAll(/\{([^}]+)\}/g)].map((match) => match[1]!);
  parameters.forEach((parameter, index) => {
    if (variables[index] !== environmentName(parameter)) {
      problems.push(`${label}: path parameter ${parameter} must come from ${environmentName(parameter)}, found ${variables[index] ?? 'nothing'}`);
    }
  });
  const declaredHeaders = new Map<string, { required: boolean; schema: Record<string, Json> | null }>();
  for (const name of operation.securityHeaders) declaredHeaders.set(name.toLowerCase(), { required: true, schema: null });
  for (const parameter of operation.parameters.filter((entry) => entry.in === 'header')) {
    declaredHeaders.set(parameter.name.toLowerCase(), { required: parameter.required, schema: parameter.schema });
  }
  const mediaTypes = operation.requestBody?.content.map((media) => media.mediaType) ?? [];
  if (mediaTypes.length > 0) declaredHeaders.set('content-type', { required: false, schema: { type: 'string', enum: mediaTypes } });
  const sent = new Map(parsed.headers.map((header) => [header.name.toLowerCase(), header.value]));
  for (const header of parsed.headers) {
    if (!declaredHeaders.has(header.name.toLowerCase())) {
      problems.push(`${label}: sends the undeclared header ${header.name}`);
    }
  }
  if (parsed.headers.length !== sent.size) problems.push(`${label}: sends a header twice`);
  for (const [name, declared] of declaredHeaders) {
    if (declared.required && !sent.has(name)) problems.push(`${label}: does not send the required header ${name}`);
    else if (!declared.required && name === 'idempotency-key' && !sent.has(name)) {
      problems.push(`${label}: does not send ${name}, which the operation takes (a sample repeats its request safely)`);
    }
  }
  for (const [name, variable] of Object.entries(HEADER_VARIABLES)) {
    const value = sent.get(name);
    if (value !== undefined && value !== `{${variable}}`) {
      problems.push(`${label}: header ${name} must come from the environment variable ${variable}, found ${value}`);
    }
  }
  if (parsed.body !== null && !sent.has('content-type')) problems.push(`${label}: sends a body without Content-Type`);
  if (parsed.body === null && sent.has('content-type')) problems.push(`${label}: sends Content-Type without a body`);
  const contentType = sent.get('content-type');
  if (contentType !== undefined && !mediaTypes.includes(contentType)) {
    problems.push(`${label}: Content-Type ${contentType} is not one of ${mediaTypes.join(', ') || 'none'}`);
  }
  for (const pair of query === '' ? [] : query.split('&')) {
    const [name, value = ''] = pair.split('=', 2) as [string, string | undefined];
    const parameter = operation.parameters.find((entry) => entry.in === 'query' && entry.name === name);
    if (parameter === undefined) {
      problems.push(`${label}: sends the undeclared query parameter ${name}`);
      continue;
    }
    for (const problem of validate(typed(decodeURIComponent(value), parameter.schema), parameter.schema, model.schemas, name)) {
      problems.push(`${label}: query ${problem}`);
    }
  }
  const body = operation.requestBody;
  if (parsed.body === null) {
    if (body?.required) problems.push(`${label}: sends no body, which ${operation.operationId} requires`);
  } else if (body === null) {
    problems.push(`${label}: sends a body, which ${operation.operationId} does not take`);
  } else {
    let value: Json;
    try {
      value = JSON.parse(parsed.body) as Json;
    } catch {
      return [...problems, `${label}: the body is not JSON`];
    }
    const media = body.content.find((entry) => entry.mediaType === contentType) ?? body.content[0];
    if (media?.schema) {
      for (const problem of validate(value, media.schema, model.schemas, '$', { documentedMembersOnly: true })) {
        problems.push(`${label}: body ${problem}`);
      }
    }
  }
  return problems;
}

/** Every problem of the repository's request samples: coverage and each sample's request. */
export function check(model: Reference, sources: PublicSources, read: (file: string) => string): string[] {
  const problems: string[] = [];
  const expectedFiles = new Set<string>();
  for (const operation of model.operations) {
    for (const { id } of SAMPLE_LANGUAGES) {
      const file = operation.samples[id];
      expectedFiles.add(file);
      if (!sources.published.includes(file)) {
        problems.push(`requests: ${operation.operationId} has no ${id} sample (${file} is not published)`);
        continue;
      }
      problems.push(...checkSample(file, id, read(file), operation, model));
    }
  }
  const requestSample = /^docs-site\/samples\/(?:curl\/[^/]+\.sh|[a-z]+\/requests\/[^/]+)$/;
  for (const file of sources.published.filter((entry) => requestSample.test(entry))) {
    if (!expectedFiles.has(file)) problems.push(`requests: ${file} is the sample of no operation`);
  }
  return problems;
}

export function main(argv: string[] = process.argv.slice(2)): number {
  parseArgs({ args: argv, options: {} });
  const sources = loadPublicSources();
  const model = reference();
  const problems = check(model, sources, (file) => readPublishedFile(file, sources));
  console.log(`requests: ${model.operations.length} operations, ${model.operations.length * SAMPLE_LANGUAGES.length} samples`);
  return report('requests', problems);
}

if (import.meta.main) {
  process.exitCode = main();
}
