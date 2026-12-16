// A D1 adapter over node:sqlite for the Worker's unit tests (MW-D11): the subset of the D1 API the
// Worker uses (src/platform.ts), with D1's semantics where the code depends on them: ordered ?NNN
// parameters, `batch()` as one transaction (all statements or none), `meta.changes` per statement,
// and BLOB columns returned as arrays of numbers (one of the shapes D1 has returned; the Worker's
// `bytes()` accepts every shape). The integration suite runs the same SQL on D1 itself under
// `wrangler dev --local`.
import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import type { D1Database, D1PreparedStatement, D1Result } from '../src/platform.ts';

type Row = Record<string, unknown>;

function convertRow(row: Row | undefined): Row | null {
  if (row === undefined) return null;
  const out: Row = {};
  for (const [key, value] of Object.entries(row)) out[key] = value instanceof Uint8Array ? Array.from(value) : value;
  return out;
}

function isRead(sql: string): boolean {
  return /^\s*(?:SELECT|WITH)\b/i.test(sql);
}

export class SqliteD1 implements D1Database {
  readonly sqlite: DatabaseSync;
  /** The statements every batch ran, for tests that assert one batch per request. */
  readonly batches: string[][] = [];
  /** When set, the next batch fails (a simulated D1 outage) before any statement runs. */
  failNextBatch = false;
  /** When set, the statement whose SQL matches fails inside the batch (after earlier statements ran). */
  failStatement: RegExp | null = null;
  /** When set, the first statement whose SQL matches fails once (a transient error); then it clears. */
  failOnce: RegExp | null = null;
  /** When set, `run` happens just before the first single-row read whose SQL matches (a concurrent request); then it clears. */
  beforeFirst: { pattern: RegExp; run: () => Promise<void> } | null = null;

  constructor() {
    this.sqlite = new DatabaseSync(':memory:');
    this.sqlite.exec('PRAGMA foreign_keys = ON');
  }

  prepare(query: string): D1PreparedStatement {
    return new Statement(this, query, []);
  }

  async batch(statements: D1PreparedStatement[]): Promise<D1Result[]> {
    if (this.failNextBatch) {
      this.failNextBatch = false;
      throw new Error('D1_ERROR: simulated outage');
    }
    const list = statements as Statement[];
    this.batches.push(list.map((statement) => statement.sql));
    this.sqlite.exec('BEGIN IMMEDIATE');
    try {
      const results = list.map((statement) => statement.execute());
      this.sqlite.exec('COMMIT');
      return results;
    } catch (error) {
      this.sqlite.exec('ROLLBACK');
      throw new Error(`D1_ERROR: ${(error as Error).message}`, { cause: error });
    }
  }

  /** Applies the Worker's migrations (and, for local and preview databases, the capture sink). */
  migrate(options: { preview?: boolean } = { preview: true }): void {
    const root = path.resolve(import.meta.dirname, '..');
    const directories = ['migrations', ...(options.preview === false ? [] : ['migrations-preview'])];
    for (const directory of directories) {
      for (const file of readdirSync(path.join(root, directory)).filter((name) => name.endsWith('.sql')).sort()) {
        this.sqlite.exec(readFileSync(path.join(root, directory, file), 'utf8'));
      }
    }
  }

  /** Every row of a table (BLOBs as Uint8Array), for assertions. */
  rows(table: string): Row[] {
    if (!/^[a-z_]+$/.test(table)) throw new Error('rows: table name');
    return this.sqlite.prepare(`SELECT * FROM ${table}`).all() as Row[];
  }

  count(table: string, where = '1', ...values: (string | number | Uint8Array | null)[]): number {
    if (!/^[a-z_]+$/.test(table)) throw new Error('count: table name');
    return Number((this.sqlite.prepare(`SELECT count(*) AS n FROM ${table} WHERE ${where}`).get(...values) as { n: number }).n);
  }
}

class Statement implements D1PreparedStatement {
  readonly owner: SqliteD1;
  readonly sql: string;
  readonly values: unknown[];

  constructor(owner: SqliteD1, sql: string, values: unknown[]) {
    this.owner = owner;
    this.sql = sql;
    this.values = values;
  }

  bind(...values: unknown[]): D1PreparedStatement {
    for (const value of values) {
      if (value === undefined || typeof value === 'boolean' || typeof value === 'bigint') throw new Error('D1_TYPE_ERROR: unsupported bind value');
    }
    return new Statement(this.owner, this.sql, values);
  }

  private bound(): (string | number | Uint8Array | null)[] {
    return this.values as (string | number | Uint8Array | null)[];
  }

  /** The simulated failures, for statements run alone as well as in a batch. */
  private failIfAsked(): void {
    if (this.owner.failStatement?.test(this.sql)) throw new Error('simulated statement failure');
    if (this.owner.failOnce?.test(this.sql)) {
      this.owner.failOnce = null;
      throw new Error('simulated transient failure');
    }
  }

  execute(): D1Result {
    this.failIfAsked();
    const statement = this.owner.sqlite.prepare(this.sql);
    if (isRead(this.sql)) {
      const results = (statement.all(...this.bound()) as Row[]).map((row) => convertRow(row)!);
      return { results, success: true, meta: { changes: 0 } };
    }
    const info = statement.run(...this.bound());
    return { results: [], success: true, meta: { changes: Number(info.changes), last_row_id: Number(info.lastInsertRowid) } };
  }

  async first<T = Row>(): Promise<T | null> {
    const hook = this.owner.beforeFirst;
    if (hook !== null && hook.pattern.test(this.sql)) {
      this.owner.beforeFirst = null;
      await hook.run();
    }
    this.failIfAsked();
    return convertRow(this.owner.sqlite.prepare(this.sql).get(...this.bound()) as Row | undefined) as T | null;
  }

  async all<T = Row>(): Promise<D1Result<T>> {
    this.failIfAsked();
    const results = (this.owner.sqlite.prepare(this.sql).all(...this.bound()) as Row[]).map((row) => convertRow(row)!);
    return { results: results as T[], success: true, meta: { changes: 0 } };
  }

  async run(): Promise<D1Result> {
    return this.execute();
  }
}
