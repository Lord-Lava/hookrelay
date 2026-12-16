// Parameter binding for D1 and the node:sqlite test adapter. D1 binds ordered (?NNN) parameters
// only, so statements are written with :name placeholders for readability and converted here; every
// value is bound, never concatenated into the SQL text (AGENTS.md section 9).
import type { D1Database, D1PreparedStatement } from './platform.ts';

export type SqlValue = string | number | Uint8Array | null;
export type Params = Readonly<Record<string, SqlValue | boolean>>;

/** Prepares `text`, replacing each distinct :name with ?N and binding the values in that order. */
export function q(db: D1Database, text: string, params: Params = {}): D1PreparedStatement {
  const order: string[] = [];
  const converted = text.replace(/:([a-zA-Z_][a-zA-Z0-9_]*)/g, (_match, name: string) => {
    if (!(name in params)) throw new Error(`sql: no value for :${name}`);
    let index = order.indexOf(name);
    if (index < 0) index = order.push(name) - 1;
    return `?${index + 1}`;
  });
  const values = order.map((name) => {
    const value = params[name];
    if (value === undefined) throw new Error(`sql: undefined value for :${name}`);
    return typeof value === 'boolean' ? (value ? 1 : 0) : value;
  });
  const statement = db.prepare(converted);
  return values.length === 0 ? statement : statement.bind(...values);
}

/**
 * A BLOB column as bytes. The D1 binding returns an array of numbers (or an ArrayBuffer), node:sqlite
 * a Uint8Array, and `wrangler d1 execute --json` (the tools) the text "[0, 255, …]". Called only on
 * BLOB columns, so that text cannot be a TEXT value.
 */
export function bytes(value: unknown): Uint8Array | null {
  if (value === null || value === undefined) return null;
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (Array.isArray(value)) return Uint8Array.from(value as number[]);
  if (typeof value === 'string' && /^\[(?:\d{1,3}(?:, ?\d{1,3})*)?\]$/.test(value)) {
    const numbers = JSON.parse(value) as number[];
    if (numbers.every((byte) => byte <= 255)) return Uint8Array.from(numbers);
  }
  throw new Error('sql: not a BLOB value');
}

export function int(value: unknown): number | null {
  if (value === null || value === undefined) return null;
  const number = Number(value);
  if (!Number.isSafeInteger(number)) throw new Error('sql: not an integer value');
  return number;
}
