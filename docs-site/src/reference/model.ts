// The API reference's model (docs/DEVELOPER_DOCS_PLAN.md Sections 5.6 and 6.3, D-DD18): the
// operations, the webhook request and the schemas of the public OpenAPI projection, with every
// local reference resolved, the page route of each and the sample files each page shows. The pages
// (src/pages/api/), the sidebar (src/navigation.ts) and the checks (scripts/check-completeness.ts,
// scripts/check-requests.ts) all read this module, so a page, its route and its checks cannot
// disagree. The projection is computed here from the contract (docs/openapi.yaml at
// DOCS_CONTRACT_REF when set), and its problems fail the build.
//
// Plain data and erasable TypeScript only: Node runs this file directly for the checks, and Vite
// loads it for the pages and for astro.config.mjs.
import { publicProjection, type Json, type JsonObject } from '../../scripts/public-openapi.ts';

export const HTTP_METHODS = ['get', 'put', 'post', 'delete', 'patch'] as const;

/** The sample languages of every operation page, in tab order (Section 6.5, D-DD09). */
export const SAMPLE_LANGUAGES = [
  { id: 'curl', label: 'curl', lang: 'sh' },
  { id: 'node', label: 'Node.js', lang: 'js' },
  { id: 'python', label: 'Python', lang: 'python' },
  { id: 'go', label: 'Go', lang: 'go' },
  { id: 'java', label: 'Java', lang: 'java' },
] as const;

export type SampleLanguage = (typeof SAMPLE_LANGUAGES)[number]['id'];

export interface Parameter {
  name: string;
  in: string;
  required: boolean;
  description: string;
  schema: JsonObject;
}

export interface Header {
  name: string;
  required: boolean;
  description: string;
  schema: JsonObject;
}

export interface MediaContent {
  mediaType: string;
  schema: JsonObject | null;
  example: Json | undefined;
}

export interface ResponseDoc {
  status: string;
  description: string;
  /** The components.responses entry the response references, if any. */
  component: string | null;
  headers: Header[];
  content: MediaContent[];
}

export interface RequestBody {
  required: boolean;
  description: string;
  content: MediaContent[];
}

export interface Operation {
  operationId: string;
  method: string;
  path: string;
  tag: string;
  label: string;
  summary: string;
  description: string;
  route: string;
  /** Names of the headers the operation's security requirement sends (X-Api-Key). */
  securityHeaders: string[];
  parameters: Parameter[];
  requestBody: RequestBody | null;
  responses: ResponseDoc[];
  /** Repository paths of the operation's request samples, by language. */
  samples: Record<SampleLanguage, string>;
}

export interface Webhook {
  key: string;
  method: string;
  label: string;
  summary: string;
  description: string;
  route: string;
  parameters: Parameter[];
  requestBody: RequestBody | null;
  responses: ResponseDoc[];
}

export interface Tag {
  name: string;
  label: string;
  description: string;
  operations: Operation[];
}

/** A reusable problem response of the projection (components.responses), with its example's status. */
export interface Problem {
  name: string;
  status: string;
  response: ResponseDoc;
}

export interface Reference {
  title: string;
  version: string;
  server: string;
  tags: Tag[];
  operations: Operation[];
  webhooks: Webhook[];
  /** Every schema of the projection, by name, in the contract's order. */
  schemas: Record<string, JsonObject>;
  /** Every reusable response of the projection, by its example's status. */
  problems: Problem[];
  /** The reusable headers of the projection (components.headers), by name. */
  headers: Header[];
}

export const SCHEMAS_ROUTE = '/api/schemas/';
const SCHEMA_REF = '#/components/schemas/';

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value);
}

function text(value: Json | undefined): string {
  return typeof value === 'string' ? value : '';
}

/** The words of a camelCase name: sendEvent -> ['send', 'event']. */
function words(name: string): string[] {
  return name.split(/(?<=[a-z0-9])(?=[A-Z])/).map((word) => word.toLowerCase());
}

/** sendEvent -> send-event (routes, curl and Node.js file names). */
export function kebab(name: string): string {
  return words(name).join('-');
}

/** sendEvent -> send_event (Python and Go file names). */
export function snake(name: string): string {
  return words(name).join('_');
}

/** sendEvent -> SendEvent (Java class and file names). */
export function pascal(name: string): string {
  return words(name).map((word) => word[0]!.toUpperCase() + word.slice(1)).join('');
}

/** endpointId -> ENDPOINT_ID: the environment variable a request sample reads a parameter from. */
export function environmentName(name: string): string {
  return words(name).join('_').toUpperCase();
}

/** sendEvent -> "Send event": the page title and sidebar label of an operation. */
export function labelOf(name: string): string {
  const sentence = words(name).join(' ');
  return sentence[0]!.toUpperCase() + sentence.slice(1);
}

/** The anchor of a schema on the schemas page: DeliveryStatus -> delivery-status. */
export function schemaAnchor(name: string): string {
  return kebab(name);
}

/** The repository paths of an operation's request samples (Section 6.5's layout). */
export function samplePaths(operationId: string): Record<SampleLanguage, string> {
  return {
    curl: `docs-site/samples/curl/${kebab(operationId)}.sh`,
    node: `docs-site/samples/node/requests/${kebab(operationId)}.mjs`,
    python: `docs-site/samples/python/requests/${snake(operationId)}.py`,
    go: `docs-site/samples/go/requests/${snake(operationId)}.go`,
    java: `docs-site/samples/java/requests/${pascal(operationId)}.java`,
  };
}

/** A local reference's target in the projection, or throws: every reference must resolve. */
function resolveRef(document: JsonObject, ref: string): JsonObject {
  if (!ref.startsWith('#/')) throw new Error(`reference: only local references are supported, found ${ref}`);
  let value: Json | undefined = document;
  for (const part of ref.slice(2).split('/').map((key) => key.replaceAll('~1', '/').replaceAll('~0', '~'))) {
    value = isObject(value) ? value[part] : undefined;
  }
  if (!isObject(value)) throw new Error(`reference: ${ref} does not resolve in the public projection`);
  return value;
}

/** The object a node references (following a chain of $ref), merged with the node's own siblings. */
function dereference(document: JsonObject, node: JsonObject): JsonObject {
  let current = node;
  for (let depth = 0; typeof current.$ref === 'string'; depth += 1) {
    if (depth > 8) throw new Error(`reference: chain too long at ${String(node.$ref)}`);
    const { $ref, ...siblings } = current;
    current = { ...resolveRef(document, $ref), ...siblings };
  }
  return current;
}

/** The schema name of a schema reference, or null for an inline schema. */
export function schemaName(schema: JsonObject | null | undefined): string | null {
  const ref = schema?.$ref;
  return typeof ref === 'string' && ref.startsWith(SCHEMA_REF) ? ref.slice(SCHEMA_REF.length) : null;
}

function parameters(document: JsonObject, list: Json | undefined): Parameter[] {
  return (Array.isArray(list) ? list : []).filter(isObject).map((entry) => {
    const parameter = dereference(document, entry);
    return {
      name: text(parameter.name),
      in: text(parameter.in),
      required: parameter.required === true,
      description: text(parameter.description),
      schema: isObject(parameter.schema) ? parameter.schema : {},
    };
  });
}

function headers(document: JsonObject, map: Json | undefined): Header[] {
  return Object.entries(isObject(map) ? map : {}).filter((entry): entry is [string, JsonObject] => isObject(entry[1]))
    .map(([name, entry]) => {
      const header = dereference(document, entry);
      return { name, required: header.required === true, description: text(header.description),
        schema: isObject(header.schema) ? header.schema : {} };
    });
}

function content(map: Json | undefined): MediaContent[] {
  return Object.entries(isObject(map) ? map : {}).filter((entry): entry is [string, JsonObject] => isObject(entry[1]))
    .map(([mediaType, media]) => ({ mediaType, schema: isObject(media.schema) ? media.schema : null, example: media.example }));
}

function responses(document: JsonObject, map: Json | undefined): ResponseDoc[] {
  return Object.entries(isObject(map) ? map : {}).filter((entry): entry is [string, JsonObject] => isObject(entry[1]))
    .map(([status, entry]) => {
      const component = typeof entry.$ref === 'string' && entry.$ref.startsWith('#/components/responses/')
        ? entry.$ref.slice('#/components/responses/'.length) : null;
      const response = dereference(document, entry);
      return { status, description: text(response.description), component, headers: headers(document, response.headers),
        content: content(response.content) };
    })
    .sort((first, second) => first.status.localeCompare(second.status));
}

function requestBody(document: JsonObject, body: Json | undefined): RequestBody | null {
  if (!isObject(body)) return null;
  const resolved = dereference(document, body);
  return { required: resolved.required === true, description: text(resolved.description), content: content(resolved.content) };
}

function securityHeaders(document: JsonObject, security: Json | undefined): string[] {
  const schemes = isObject(document.components) && isObject(document.components.securitySchemes)
    ? document.components.securitySchemes : {};
  const names: string[] = [];
  for (const requirement of Array.isArray(security) ? security : []) {
    for (const scheme of Object.keys(isObject(requirement) ? requirement : {})) {
      const definition = schemes[scheme];
      if (!isObject(definition) || definition.type !== 'apiKey' || definition.in !== 'header') {
        throw new Error(`reference: security scheme ${scheme} is not a header API key`);
      }
      names.push(text(definition.name));
    }
  }
  return names;
}

/** The reference model of a projection. Throws when an operation lacks an operationId or a tag. */
export function referenceModel(projection: JsonObject): Reference {
  const info = isObject(projection.info) ? projection.info : {};
  const declaredTags = (Array.isArray(projection.tags) ? projection.tags : []).filter(isObject);
  const operations: Operation[] = [];
  for (const [path, item] of Object.entries(isObject(projection.paths) ? projection.paths : {})) {
    if (!isObject(item)) continue;
    for (const method of HTTP_METHODS) {
      const operation = item[method];
      if (!isObject(operation)) continue;
      const operationId = text(operation.operationId);
      const tags = Array.isArray(operation.tags) ? operation.tags : [];
      if (!/^[a-z][A-Za-z]*$/.test(operationId)) throw new Error(`reference: ${method.toUpperCase()} ${path} has no operationId`);
      if (tags.length !== 1 || typeof tags[0] !== 'string') throw new Error(`reference: ${operationId} needs exactly one tag`);
      const tag = tags[0];
      operations.push({
        operationId, method, path, tag, label: labelOf(operationId), summary: text(operation.summary),
        description: text(operation.description), route: `/api/${kebab(tag)}/${kebab(operationId)}/`,
        securityHeaders: securityHeaders(projection, operation.security),
        parameters: parameters(projection, [...(Array.isArray(item.parameters) ? item.parameters : []),
          ...(Array.isArray(operation.parameters) ? operation.parameters : [])]),
        requestBody: requestBody(projection, operation.requestBody),
        responses: responses(projection, operation.responses), samples: samplePaths(operationId),
      });
    }
  }
  const tags: Tag[] = declaredTags.map((tag) => ({
    name: text(tag.name), label: text(tag.name)[0]!.toUpperCase() + text(tag.name).slice(1),
    description: text(tag.description), operations: operations.filter((operation) => operation.tag === tag.name),
  }));
  for (const operation of operations) {
    if (!tags.some((tag) => tag.name === operation.tag)) throw new Error(`reference: ${operation.operationId}'s tag ${operation.tag} is not declared`);
  }
  for (const tag of tags.filter((entry) => entry.operations.length === 0)) {
    throw new Error(`reference: the tag ${tag.name} has no operation`);
  }
  const webhooks: Webhook[] = [];
  for (const [key, item] of Object.entries(isObject(projection.webhooks) ? projection.webhooks : {})) {
    if (!isObject(item)) continue;
    for (const method of HTTP_METHODS) {
      const operation = item[method];
      if (!isObject(operation)) continue;
      webhooks.push({
        key, method, label: labelOf(key), summary: text(operation.summary), description: text(operation.description),
        route: `/api/webhooks/${kebab(key)}/`, parameters: parameters(projection, operation.parameters),
        requestBody: requestBody(projection, operation.requestBody), responses: responses(projection, operation.responses),
      });
    }
  }
  const components = isObject(projection.components) ? projection.components : {};
  const schemas = Object.fromEntries(Object.entries(isObject(components.schemas) ? components.schemas : {})
    .filter((entry): entry is [string, JsonObject] => isObject(entry[1])));
  const problems = Object.keys(isObject(components.responses) ? components.responses : {}).map((name) => {
    const [response] = responses(projection, { [name]: { $ref: `#/components/responses/${name}` } });
    const example = response!.content[0]?.example;
    const status = isObject(example) && typeof example.status === 'number' ? String(example.status) : '';
    return { name, status, response: { ...response!, status } };
  }).sort((first, second) => first.status.localeCompare(second.status) || first.name.localeCompare(second.name));
  const servers = Array.isArray(projection.servers) ? projection.servers.filter(isObject) : [];
  return { title: text(info.title), version: text(info.version), server: text(servers[0]?.url), tags, operations, webhooks,
    schemas, problems, headers: headers(projection, components.headers) };
}

/**
 * Every schema name that a value references, transitively through the referenced schemas. The value
 * may be any structure of the model (operations, parameters, responses) or of the projection.
 */
export function referencedSchemas(node: unknown, schemas: Record<string, JsonObject>, found = new Set<string>()): Set<string> {
  if (Array.isArray(node)) {
    node.forEach((item) => referencedSchemas(item, schemas, found));
  } else if (node !== null && typeof node === 'object') {
    const ref = (node as { $ref?: unknown }).$ref;
    const name = typeof ref === 'string' && ref.startsWith(SCHEMA_REF) ? ref.slice(SCHEMA_REF.length) : null;
    if (name !== null && !found.has(name)) {
      found.add(name);
      referencedSchemas(schemas[name], schemas, found);
    }
    Object.values(node).forEach((value) => referencedSchemas(value, schemas, found));
  }
  return found;
}

/** A response's or a parameter's schema with references resolved one level (for type labels). */
export function resolveSchema(schema: JsonObject, schemas: Record<string, JsonObject>): JsonObject {
  const name = schemaName(schema);
  if (name === null) return schema;
  const { $ref: _ref, ...siblings } = schema;
  const target = schemas[name];
  if (target === undefined) throw new Error(`reference: schema ${name} is not in the public projection`);
  return { ...target, ...siblings };
}

let cached: Reference | null = null;

/**
 * The reference of the documented contract. The projection's problems (Section 6.3: a console path,
 * an extension, another server, an internal reference) fail here, so they fail the build.
 */
export function reference(): Reference {
  if (cached === null) {
    const { projection, problems } = publicProjection();
    if (problems.length > 0) {
      throw new Error(`the public projection has ${problems.length} problems:\n${problems.join('\n')}`);
    }
    cached = referenceModel(projection);
  }
  return cached;
}
