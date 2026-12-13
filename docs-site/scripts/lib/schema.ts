// A JSON Schema validator for exactly the keywords the public projection uses (OpenAPI 3.1, JSON
// Schema 2020-12 subset), for the static request-sample check (scripts/check-requests.ts, Section 6.5).
// A keyword outside SUPPORTED makes validation fail rather than pass silently, so a contract change
// that adds one is noticed and this validator is extended deliberately. No dependency.
import type { Json, JsonObject } from '../public-openapi.ts';

const ANNOTATIONS = new Set(['description', 'example', 'examples', 'default', 'title', 'deprecated', 'readOnly', 'writeOnly']);
const SUPPORTED = new Set(['$ref', 'type', 'enum', 'const', 'properties', 'required', 'additionalProperties', 'items',
  'minLength', 'maxLength', 'pattern', 'minimum', 'maximum', 'minItems', 'maxItems', 'format', ...ANNOTATIONS]);
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/;

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value);
}

function typeOf(value: Json): string {
  if (value === null) return 'null';
  if (Array.isArray(value)) return 'array';
  if (typeof value === 'number') return Number.isInteger(value) ? 'integer' : 'number';
  return typeof value;
}

function formatProblem(format: string, value: string): string | null {
  if (format === 'uuid') return UUID.test(value) ? null : 'is not a UUID';
  if (format === 'date-time') return DATE_TIME.test(value) && !Number.isNaN(Date.parse(value)) ? null : 'is not an RFC 3339 date-time';
  if (format === 'uri') {
    try {
      new URL(value);
      return null;
    } catch {
      return 'is not an absolute URI';
    }
  }
  return `has the unsupported format ${format}`;
}

export interface ValidationOptions {
  /**
   * Refuse object members the schema does not name even where it allows other members (no
   * additionalProperties): a sample sends only documented members.
   */
  documentedMembersOnly?: boolean;
}

/** The ways a value breaks a schema, each prefixed with the value's JSON path; empty when it is valid. */
export function validate(value: Json, schema: JsonObject, schemas: Record<string, JsonObject>, at = '$',
  options: ValidationOptions = {}): string[] {
  const problems: string[] = [];
  for (const keyword of Object.keys(schema)) {
    if (!SUPPORTED.has(keyword)) problems.push(`${at}: the schema keyword ${keyword} is not supported by this check`);
  }
  if (typeof schema.$ref === 'string') {
    const name = schema.$ref.replace('#/components/schemas/', '');
    const target = schemas[name];
    if (!schema.$ref.startsWith('#/components/schemas/') || target === undefined) {
      return [...problems, `${at}: the reference ${schema.$ref} does not resolve`];
    }
    problems.push(...validate(value, target, schemas, at, options));
  }
  const actual = typeOf(value);
  if (schema.type !== undefined) {
    const types = Array.isArray(schema.type) ? schema.type : [schema.type];
    const matches = types.some((type) => type === actual || (type === 'number' && actual === 'integer'));
    if (!matches) return [...problems, `${at}: is ${actual}, the schema requires ${types.join(' or ')}`];
  }
  if (Array.isArray(schema.enum) && !schema.enum.some((option) => JSON.stringify(option) === JSON.stringify(value))) {
    problems.push(`${at}: is not one of ${schema.enum.map((option) => JSON.stringify(option)).join(', ')}`);
  }
  if (schema.const !== undefined && JSON.stringify(schema.const) !== JSON.stringify(value)) {
    problems.push(`${at}: is not ${JSON.stringify(schema.const)}`);
  }
  if (typeof value === 'string') {
    const length = [...value].length;
    if (typeof schema.minLength === 'number' && length < schema.minLength) problems.push(`${at}: is shorter than ${schema.minLength}`);
    if (typeof schema.maxLength === 'number' && length > schema.maxLength) problems.push(`${at}: is longer than ${schema.maxLength}`);
    if (typeof schema.pattern === 'string' && !new RegExp(schema.pattern, 'u').test(value)) {
      problems.push(`${at}: does not match ${schema.pattern}`);
    }
    if (typeof schema.format === 'string') {
      const problem = formatProblem(schema.format, value);
      if (problem !== null) problems.push(`${at}: ${problem}`);
    }
  }
  if (typeof value === 'number') {
    if (typeof schema.minimum === 'number' && value < schema.minimum) problems.push(`${at}: is less than ${schema.minimum}`);
    if (typeof schema.maximum === 'number' && value > schema.maximum) problems.push(`${at}: is more than ${schema.maximum}`);
  }
  if (Array.isArray(value)) {
    if (typeof schema.minItems === 'number' && value.length < schema.minItems) problems.push(`${at}: has fewer than ${schema.minItems} items`);
    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) problems.push(`${at}: has more than ${schema.maxItems} items`);
    if (isObject(schema.items)) {
      const items = schema.items;
      value.forEach((item, index) => problems.push(...validate(item, items, schemas, `${at}[${index}]`, options)));
    }
  }
  if (isObject(value)) {
    const properties = isObject(schema.properties) ? schema.properties : {};
    for (const name of Array.isArray(schema.required) ? schema.required : []) {
      if (typeof name === 'string' && !(name in value)) problems.push(`${at}: lacks the required member ${name}`);
    }
    for (const [name, member] of Object.entries(value)) {
      const property = properties[name];
      if (isObject(property)) {
        problems.push(...validate(member, property, schemas, `${at}.${name}`, options));
      } else if (isObject(schema.additionalProperties)) {
        problems.push(...validate(member, schema.additionalProperties, schemas, `${at}.${name}`, options));
      } else if (schema.additionalProperties === false || (options.documentedMembersOnly && schema.additionalProperties !== true
        && isObject(schema.properties))) {
        problems.push(`${at}: has the undocumented member ${name}`);
      }
    }
  }
  return problems;
}
