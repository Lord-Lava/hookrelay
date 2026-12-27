// Shared plumbing of the maintainer's waitlist tools (plan 11.9; ADR-042 decision 12): no admin
// interface, scripts that run on the maintainer's machine against the local, preview or production
// D1 through the admitted Wrangler (marketing-site/deploy), with the key rings from a file outside
// the git work tree. The tools print counts and outcomes, never an address, a token or a key, and
// write files only outside the work tree (PRIV-7).
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync, realpathSync } from 'node:fs';
import path from 'node:path';
import { readRegularFile } from '../../../docs-site/scripts/lib/regular-file.ts';
import { loadConfig, type Config, type Env } from '../../worker/src/config.ts';
import type { D1Database, D1PreparedStatement, D1Result } from '../../worker/src/platform.ts';
import { hmac } from '../../worker/src/crypto.ts';
import { schemaState } from '../../worker/src/schema-gate.ts';
import { q } from '../../worker/src/sql.ts';

export const SITE = path.resolve(import.meta.dirname, '..', '..');
export const WRANGLER = path.join(SITE, 'deploy', 'node_modules', '.bin', 'wrangler');

export class ToolError extends Error {}

/**
 * The User-Agent of the tools' HTTP requests. Cloudflare runs Browser Integrity Check on every
 * workers.dev host, and a default library User-Agent can be refused with error 1010 before the Worker
 * runs; Cloudflare recommends a descriptive one (developers.cloudflare.com/workers/configuration/
 * routing/workers-dev/, read 2026-12-16).
 */
export const TOOL_USER_AGENT = 'marketing-waitlist-tools/1 (maintainer tool)';

/** The root of the git work tree that holds `start` (a directory with .git), or null. */
export function workTreeOf(start: string): string | null {
  let directory = path.resolve(start);
  for (;;) {
    if (existsSync(path.join(directory, '.git'))) return directory;
    const parent = path.dirname(directory);
    if (parent === directory) return null;
    directory = parent;
  }
}

/** The real path of `file` (or of its nearest existing parent, for a file still to be written). */
function realish(file: string): string {
  let candidate = path.resolve(file);
  const rest: string[] = [];
  while (!existsSync(candidate)) {
    rest.unshift(path.basename(candidate));
    const parent = path.dirname(candidate);
    if (parent === candidate) break;
    candidate = parent;
  }
  return path.join(realpathSync(candidate), ...rest);
}

/** Refuses a path inside this repository's work tree (exports, key files, registers), symlinks resolved. */
export function refuseInsideWorkTree(file: string, what: string, tree: string | null = workTreeOf(SITE)): string {
  const resolved = realish(file);
  if (tree !== null) {
    const root = realpathSync(tree);
    if (resolved === root || resolved.startsWith(root + path.sep)) throw new ToolError(`${what} must be outside the git work tree`);
  }
  return resolved;
}

/** Renders a bound value as an SQL literal for `wrangler d1 execute`, which takes no parameters. */
export function literal(value: unknown): string {
  if (value === null) return 'NULL';
  if (typeof value === 'number') {
    if (!Number.isSafeInteger(value)) throw new ToolError('only integers are bound by the tools');
    return String(value);
  }
  if (value instanceof Uint8Array) return `X'${Array.from(value, (byte) => byte.toString(16).padStart(2, '0')).join('')}'`;
  if (typeof value === 'string') {
    if (!/^[\x20-\x7e]*$/.test(value)) throw new ToolError('only printable ASCII strings are bound by the tools');
    return `'${value.replace(/'/g, "''")}'`;
  }
  throw new ToolError('unsupported bound value');
}

/** Replaces ?N placeholders (the only form src/sql.ts produces) with literals of the bound values. */
export function render(sql: string, values: readonly unknown[]): string {
  return sql.replace(/\?(\d+)/g, (_match, index: string) => {
    const position = Number(index) - 1;
    if (position < 0 || position >= values.length) throw new ToolError('a placeholder without a value');
    return literal(values[position]);
  });
}

export interface WranglerTarget {
  config: string;
  database: string;
  remote: boolean;
  persistTo: string | null;
}

/** A D1Database over `wrangler d1 execute --json`; a batch runs as one multi-statement command. */
export class WranglerD1 implements D1Database {
  readonly target: WranglerTarget;
  readonly runner: (args: string[]) => string;

  constructor(target: WranglerTarget, runner?: (args: string[]) => string) {
    this.target = target;
    this.runner = runner ?? ((args) => {
      try {
        return execFileSync(WRANGLER, args, {
          encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'],
          env: { ...process.env, WRANGLER_SEND_METRICS: 'false' },
        });
      } catch (error) {
        // Never echo the command line: it holds the statement, whose literals are hashes and ids.
        throw new ToolError(`wrangler d1 execute failed (exit ${String((error as { status?: unknown }).status ?? 'unknown')})`);
      }
    });
  }

  prepare(query: string): D1PreparedStatement {
    return new WranglerStatement(this, query, []);
  }

  execute(sql: string): D1Result[] {
    const args = ['d1', 'execute', this.target.database, '--config', this.target.config, '--json', this.target.remote ? '--remote' : '--local'];
    if (!this.target.remote && this.target.persistTo !== null) args.push('--persist-to', this.target.persistTo);
    args.push('--command', sql);
    const output = this.runner(args);
    const start = output.indexOf('[');
    if (start < 0) throw new ToolError('wrangler returned no JSON');
    return JSON.parse(output.slice(start)) as D1Result[];
  }

  /**
   * Runs the statements as one command. `wrangler d1 execute --json` reports no per-statement change
   * count for local databases, so each write is followed by SELECT changes(), whose answer becomes
   * that statement's meta.changes (the Worker's code decides on change counts).
   */
  async batch(statements: D1PreparedStatement[]): Promise<D1Result[]> {
    const list = statements as WranglerStatement[];
    if (list.length === 0) return [];
    const writes = list.map((statement) => !/^\s*(?:SELECT|WITH)\b/i.test(statement.sql));
    const sql = list.map((statement, index) => `${statement.rendered()}${writes[index] ? ';\nSELECT changes() AS changes' : ''}`).join(';\n');
    const raw = this.execute(sql);
    const expected = list.length + writes.filter(Boolean).length;
    if (raw.length !== expected) throw new ToolError(`wrangler returned ${raw.length} results for ${expected} statements`);
    const results: D1Result[] = [];
    let index = 0;
    for (const write of writes) {
      const result = raw[index++]!;
      if (write) {
        const changes = Number((raw[index++]!.results[0] as { changes?: unknown } | undefined)?.changes ?? Number.NaN);
        results.push({ ...result, meta: { ...result.meta, changes } });
      } else {
        results.push({ ...result, meta: { ...result.meta, changes: 0 } });
      }
    }
    return results;
  }
}

class WranglerStatement implements D1PreparedStatement {
  readonly owner: WranglerD1;
  readonly sql: string;
  readonly values: unknown[];

  constructor(owner: WranglerD1, sql: string, values: unknown[]) {
    this.owner = owner;
    this.sql = sql;
    this.values = values;
  }

  bind(...values: unknown[]): D1PreparedStatement {
    return new WranglerStatement(this.owner, this.sql, values);
  }

  rendered(): string {
    return render(this.sql, this.values);
  }

  async first<T>(): Promise<T | null> {
    return ((await this.all<T>()).results[0] ?? null) as T | null;
  }

  async all<T>(): Promise<D1Result<T>> {
    return (await this.owner.batch([this]))[0] as D1Result<T>;
  }

  async run(): Promise<D1Result> {
    return (await this.owner.batch([this]))[0]!;
  }
}

/** The only remote database the tools may reach (MW.5 requirement 6): the dedicated preview database. */
export const PREVIEW_DATABASE = 'waitlist-preview';
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/**
 * Why a remote target is refused, or null (MW.5 requirement 6). Until a reviewed step opens production's tools,
 * remote use is limited to the preview: the configuration names exactly one D1 database, called
 * waitlist-preview, with ENVIRONMENT=preview, and its id equals MARKETING_PREVIEW_D1_DATABASE_ID of the
 * maintainer's shell (the id is never committed), so a configuration pointed at another database
 * fails before any wrangler call.
 */
export function remoteTargetProblem(wrangler: { vars?: Record<string, string>; d1_databases?: { database_name?: string; database_id?: string }[] }, expectedId: string | undefined): string | null {
  const databases = wrangler.d1_databases ?? [];
  if (databases.length !== 1) return 'a remote configuration must name exactly one D1 database';
  const [database] = databases as [{ database_name?: string; database_id?: string }];
  if (database.database_name !== PREVIEW_DATABASE) return `remote use is limited to only the preview database ${PREVIEW_DATABASE}`;
  if (wrangler.vars?.ENVIRONMENT !== 'preview') return 'remote use needs a preview configuration (ENVIRONMENT=preview)';
  if (expectedId === undefined || !UUID.test(expectedId)) return 'set MARKETING_PREVIEW_D1_DATABASE_ID to the preview database id (wrangler d1 info) for remote use';
  if (database.database_id !== expectedId) return "the configuration's database id is not the preview database's (MARKETING_PREVIEW_D1_DATABASE_ID)";
  return null;
}

/**
 * Refuses a reconciliation on a database whose schema this code cannot run against: a Time Travel
 * restore rewinds the schema with the data, so a restore point before a migration (or a database that
 * was never migrated) needs the migrations again before `apply` (MW-D25; maintenance mode stays on).
 */
export async function requireRunnableSchema(db: D1Database): Promise<void> {
  const state = await schemaState(db);
  if (!state.current) {
    throw new ToolError('the restored database is not at a schema this code runs against (the restore point is before a migration): '
      + 'maintenance mode stays ON; apply worker/migrations/ to the preview database again, then run apply');
  }
}

/** The message of a failed restore reconciliation (MW.5 requirement 7); it never holds the cause's text. */
export const RECONCILIATION_FAILED = 'the reconciliation failed: maintenance mode stays ON (MAINTENANCE_MODE and the restore lock keep the Worker closed); '
  + 'do not clear MAINTENANCE_MODE; fix the cause, then run apply again with the same export within the hour';

/** Runs the reconciliation; any failure becomes RECONCILIATION_FAILED, and nothing here can re-open the Worker. */
export async function reconcileOrStayClosed<T>(run: () => Promise<T>): Promise<T> {
  try {
    return await run();
  } catch {
    throw new ToolError(RECONCILIATION_FAILED);
  }
}

const SECRET_NAMES = ['EMAIL_HASH_KEYS', 'EMAIL_ENC_KEYS', 'MANAGE_LINK_KEYS', 'RATE_BUCKET_KEY', 'CAPTURE_KEYS', 'TURNSTILE_SECRET'] as const;

export interface ToolContext {
  db: D1Database;
  config: Config;
  vars: Record<string, string>;
  target: WranglerTarget;
}

/**
 * Builds the tool context: the wrangler configuration's vars, the secrets from `keysFile` (a JSON
 * object of secret names, outside the work tree, never printed) and the Worker's own configuration
 * check, so a tool refuses what the Worker would refuse.
 */
export async function open(options: { config: string; keys: string; remote: boolean; persistTo: string | null }, runner?: (args: string[]) => string): Promise<ToolContext> {
  const keysFile = refuseInsideWorkTree(options.keys, 'the key file');
  // Checked and read through one descriptor, so the file that is read is the one that was checked.
  const keysText = readRegularFile(keysFile)?.toString('utf8');
  if (keysText === undefined) throw new ToolError('the key file is missing, unreadable or not a regular file');
  const wrangler = JSON.parse(readFileSync(options.config, 'utf8')) as { vars?: Record<string, string>; d1_databases?: { database_name: string }[] };
  const secrets = JSON.parse(keysText) as Record<string, unknown>;
  const env: Record<string, unknown> = { ...wrangler.vars, DB: null };
  for (const name of SECRET_NAMES) if (secrets[name] !== undefined) env[name] = typeof secrets[name] === 'string' ? secrets[name] : JSON.stringify(secrets[name]);
  if (options.remote) {
    const problem = remoteTargetProblem(wrangler as Parameters<typeof remoteTargetProblem>[0], process.env.MARKETING_PREVIEW_D1_DATABASE_ID);
    if (problem !== null) throw new ToolError(problem);
  }
  const database = wrangler.d1_databases?.[0]?.database_name;
  if (database === undefined) throw new ToolError('the wrangler configuration names no D1 database');
  const target: WranglerTarget = { config: path.resolve(options.config), database, remote: options.remote, persistTo: options.persistTo };
  const db = new WranglerD1(target, runner);
  env.DB = db;
  const config = await loadConfig(env as unknown as Env);
  return { db, config, vars: wrangler.vars ?? {}, target };
}

/** Reads one line (an address) from standard input, so it never appears in argv or shell history. */
/**
 * The entries of an address under every version of the hash key ring, not only the current one: after
 * a key rotation without a re-key, an erasure or revocation must still find an entry hashed under an
 * older version (security review).
 */
export async function entriesOf(tool: ToolContext, normalised: string, columns: string): Promise<Record<string, unknown>[]> {
  const found: Record<string, unknown>[] = [];
  for (const [version, key] of tool.config.emailHashKeys.keys) {
    const hash = await hmac(key, `email|${normalised}`);
    const rows = await q(tool.db, `SELECT ${columns} FROM waitlist_entry WHERE email_hash = :h AND email_hash_version = :v`, { h: hash, v: version }).all();
    found.push(...rows.results);
  }
  return found;
}

export function readStdinLine(): string {
  const text = readFileSync(0, 'utf8');
  const line = text.split('\n')[0]!.trim();
  if (line === '') throw new ToolError('no address on standard input');
  return line;
}

/** Prints counts as one JSON line: the only output of a tool besides refusals. */
export function report(fields: Record<string, number | string | boolean>): void {
  console.log(JSON.stringify(fields));
}

export const COMMON_OPTIONS = {
  config: { type: 'string', default: path.join(SITE, 'worker', 'wrangler.local.json') },
  keys: { type: 'string' },
  remote: { type: 'boolean', default: false },
  'persist-to': { type: 'string' },
} as const;

export async function main(run: () => Promise<void>): Promise<void> {
  try {
    await run();
  } catch (error) {
    // Only the tools' own refusals are printed with their message (written never to hold an address,
    // a token or a key); any other error, an argument parser's included (it echoes arguments), by its
    // kind only.
    const tool = path.basename(process.argv[1] ?? 'tool');
    if (error instanceof ToolError) console.error(`${tool}: ${error.message}`);
    else if (String((error as { code?: unknown }).code ?? '').startsWith('ERR_PARSE_ARGS')) console.error(`${tool}: invalid arguments (see the usage at the top of the tool)`);
    else console.error(`${tool}: failed (${error instanceof Error ? error.name : 'error'})`);
    process.exitCode = 1;
  }
}

/** One CSV cell: quoted, quotes doubled, and a leading formula character neutralised (CSV injection). */
export function csvCell(value: string | number | null): string {
  let text = value === null ? '' : String(value);
  if (/^[=+\-@\t\r]/.test(text)) text = `'${text}`;
  return `"${text.replace(/"/g, '""')}"`;
}

export const EXPORT_HEADER = ['id', 'email', 'confirmed_at', 'design_partner_contact', 'use_case', 'monthly_volume', 'receiver_region'];
