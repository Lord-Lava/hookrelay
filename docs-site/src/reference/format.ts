// Text for the API reference pages, derived from the public projection only (Section 5.6): schema
// type labels and constraints, status names, and the block structure of a contract description.
// Every function returns plain strings or plain data; the components render them through Astro's
// escaping expressions, never as raw HTML.
import type { Json, JsonObject } from '../../scripts/public-openapi.ts';
import { SCHEMAS_ROUTE, schemaAnchor, schemaName } from './model.ts';

function isObject(value: Json | undefined): value is JsonObject {
  return value !== null && value !== undefined && typeof value === 'object' && !Array.isArray(value);
}

/** A type label: its words, and the schema it links to (a referenced schema) when there is one. */
export interface TypeLabel {
  text: string;
  link: { name: string; href: string } | null;
}

/** The href of a schema on the schemas page. */
export function schemaHref(name: string): string {
  return `${SCHEMAS_ROUTE}#${schemaAnchor(name)}`;
}

/** `string (uuid)`, `integer`, `array of Delivery`, `string or null`, `Delivery`. */
export function typeLabel(schema: JsonObject): TypeLabel {
  const name = schemaName(schema);
  if (name !== null) return { text: '', link: { name, href: schemaHref(name) } };
  const types = Array.isArray(schema.type) ? schema.type.map(String) : schema.type === undefined ? [] : [String(schema.type)];
  if (types.includes('array') && isObject(schema.items)) {
    const items = typeLabel(schema.items);
    const rest = types.filter((type) => type !== 'array');
    return { text: `array of ${items.text}`.trimEnd() + (rest.length > 0 ? ` (or ${rest.join(' or ')})` : ''), link: items.link };
  }
  if (types.length === 0 && isObject(schema.additionalProperties)) {
    return { text: `object of ${typeLabel(schema.additionalProperties).text}`, link: null };
  }
  const format = typeof schema.format === 'string' ? ` (${schema.format})` : '';
  const text = types.map((type, index) => (index === 0 ? `${type}${format}` : type)).join(' or ');
  return { text: text || 'any', link: null };
}

function quote(value: Json): string {
  return typeof value === 'string' ? value : JSON.stringify(value);
}

/** The constraints of a schema as short phrases, in a fixed order. */
export function constraints(schema: JsonObject): string[] {
  const phrases: string[] = [];
  if (Array.isArray(schema.enum)) phrases.push(`one of ${schema.enum.map(quote).join(', ')}`);
  if (schema.const !== undefined) phrases.push(`always ${quote(schema.const)}`);
  const min = typeof schema.minLength === 'number' ? schema.minLength : null;
  const max = typeof schema.maxLength === 'number' ? schema.maxLength : null;
  if (min !== null && max !== null) phrases.push(min === max ? `exactly ${min} characters` : `${min} to ${max} characters`);
  else if (min !== null) phrases.push(`at least ${min} characters`);
  else if (max !== null) phrases.push(`at most ${max} characters`);
  const minimum = typeof schema.minimum === 'number' ? schema.minimum : null;
  const maximum = typeof schema.maximum === 'number' ? schema.maximum : null;
  if (minimum !== null && maximum !== null) phrases.push(`${minimum} to ${maximum}`);
  else if (minimum !== null) phrases.push(`at least ${minimum}`);
  else if (maximum !== null) phrases.push(`at most ${maximum}`);
  if (typeof schema.maxItems === 'number') phrases.push(`at most ${schema.maxItems} items`);
  if (typeof schema.pattern === 'string') phrases.push(`pattern ${schema.pattern}`);
  if (schema.default !== undefined) phrases.push(`default ${quote(schema.default)}`);
  if (schema.example !== undefined) phrases.push(`example ${quote(schema.example)}`);
  if (schema.additionalProperties === false) phrases.push('no other members');
  return phrases;
}

/** A row of a field table: a property of an object schema, nested inline objects flattened. */
export interface Field {
  name: string;
  required: boolean;
  type: TypeLabel;
  constraints: string[];
  description: string;
}

/** The fields of an object schema; inline object members and array items are listed as `a.b` and `a[].b`. */
export function fields(schema: JsonObject, prefix = ''): Field[] {
  const properties = isObject(schema.properties) ? schema.properties : {};
  const required = new Set((Array.isArray(schema.required) ? schema.required : []).map(String));
  const rows: Field[] = [];
  for (const [name, value] of Object.entries(properties)) {
    if (!isObject(value)) continue;
    const full = `${prefix}${name}`;
    rows.push({ name: full, required: required.has(name), type: typeLabel(value), constraints: constraints(value),
      description: typeof value.description === 'string' ? value.description : '' });
    if (schemaName(value) === null && isObject(value.properties)) rows.push(...fields(value, `${full}.`));
    if (schemaName(value) === null && isObject(value.items) && schemaName(value.items) === null && isObject(value.items.properties)) {
      rows.push(...fields(value.items, `${full}[].`));
    }
  }
  return rows;
}

const STATUS_NAMES: Record<string, string> = {
  200: 'OK', 201: 'Created', 202: 'Accepted', 204: 'No Content', 400: 'Bad Request', 401: 'Unauthorized',
  403: 'Forbidden', 404: 'Not Found', 408: 'Request Timeout', 409: 'Conflict', 413: 'Content Too Large',
  415: 'Unsupported Media Type', 429: 'Too Many Requests', 500: 'Internal Server Error', 503: 'Service Unavailable',
};

/** `202 Accepted`, `2XX (any 2xx status)`, `default (any other status)`. */
export function statusTitle(status: string): string {
  if (status === 'default') return 'Any other status';
  if (/^\dXX$/.test(status)) return `Any ${status[0]}xx status`;
  const name = STATUS_NAMES[status];
  return name === undefined ? status : `${status} ${name}`;
}

/** The anchor of a response on an operation page. */
export function responseAnchor(status: string): string {
  return `response-${status.toLowerCase()}`;
}

/** A block of a contract description: a paragraph, a list or a table, each made of inline runs. */
export type Block =
  | { kind: 'paragraph'; runs: Run[] }
  | { kind: 'list'; items: Run[][] }
  | { kind: 'table'; header: Run[][]; rows: Run[][][] };

/** Inline text: plain or code (a `backtick` span). */
export interface Run {
  code: boolean;
  text: string;
}

/** The inline runs of a text: `code` spans and the plain text around them. */
export function runs(text: string): Run[] {
  return text.split(/(`[^`]+`)/).filter((part) => part !== '')
    .map((part) => (part.startsWith('`') && part.endsWith('`') && part.length > 1
      ? { code: true, text: part.slice(1, -1) } : { code: false, text: part }));
}

function cells(line: string): Run[][] {
  return line.trim().replace(/^\||\|$/g, '').split('|').map((cell) => runs(cell.trim()));
}

/**
 * The blocks of a description (CommonMark's subset the contract uses): blank lines separate blocks;
 * lines that all start with "- " form a list, lines that all start with "|" a table (its second line
 * the separator), and anything else a paragraph whose lines are joined with spaces.
 */
export function blocks(description: string): Block[] {
  const result: Block[] = [];
  for (const chunk of description.split(/\n\s*\n/).map((part) => part.trim()).filter((part) => part !== '')) {
    const lines = chunk.split('\n').map((line) => line.trim());
    if (lines.every((line) => line.startsWith('- '))) {
      result.push({ kind: 'list', items: lines.map((line) => runs(line.slice(2))) });
    } else if (lines.length >= 2 && lines.every((line) => line.startsWith('|')) && /^\|[\s|:-]+\|$/.test(lines[1]!)) {
      result.push({ kind: 'table', header: cells(lines[0]!), rows: lines.slice(2).map(cells) });
    } else {
      result.push({ kind: 'paragraph', runs: runs(lines.join(' ')) });
    }
  }
  return result;
}

/** The first sentence-ending paragraph of a description, as plain text (for meta descriptions). */
export function plain(text: string): string {
  return text.replace(/`/g, '').replace(/\s+/g, ' ').trim();
}
