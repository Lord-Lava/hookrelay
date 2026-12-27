// Shared plumbing of the maintainer's waitlist tools (plan 11.9; ADR-042 decision 12): no admin
// interface, scripts that run on the maintainer's machine against the local, preview or production
// D1 through the admitted Wrangler (marketing-site/deploy), with the key rings from a file outside
// the git work tree. The tools print counts and outcomes, never an address, a token or a key, and
// write files only outside the work tree (PRIV-7). Production opens only when the command line names it,
// and what changes or exports its data also needs an approval (./approval.ts).
import { execFileSync } from 'node:child_process';
import { closeSync, existsSync, openSync, readFileSync, realpathSync, rmSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { readRegularFile } from '../../../docs-site/scripts/lib/regular-file.ts';
import { configProblems, type WranglerConfig } from '../../scripts/wrangler-config.ts';
import { turnstile } from '../../src/config/waitlist.ts';
import { buildConfig, ConfigError, type Config, type Env } from '../../worker/src/config.ts';
import type { D1Database, D1PreparedStatement, D1Result } from '../../worker/src/platform.ts';
import { decrypt, equalBytes, hmac } from '../../worker/src/crypto.ts';
import { RestoreRefused } from '../../worker/src/restore.ts';
import { schemaState } from '../../worker/src/schema-gate.ts';
import { bytes, int, q } from '../../worker/src/sql.ts';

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

/** refuseInsideWorkTree, and on production, whose files hold real keys and addresses, outside every git work tree. */
export function privatePath(file: string, what: string, environment: string | undefined): string {
  const resolved = refuseInsideWorkTree(file, what);
  if (environment === 'production' && workTreeOf(resolved) !== null) throw new ToolError(`${what} must be outside every git work tree`);
  return resolved;
}

/** Writes a new file for the owner only; an existing file, or a device such as the terminal, is never written to. */
export function writePrivate(file: string, content: string, what: string): void {
  let descriptor: number;
  try {
    descriptor = openSync(file, 'wx', 0o600);
  } catch {
    throw new ToolError(`${what} could not be written: the file must not exist yet, and its directory must`);
  }
  try {
    writeFileSync(descriptor, content);
  } catch {
    // This call created the file, so a part of it is this call's to delete.
    rmSync(file, { force: true });
    throw new ToolError(`${what} could not be written completely, and the part was deleted`);
  } finally {
    closeSync(descriptor);
  }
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
          // Without the second setting Wrangler writes every answer, ciphertexts included, to a log file
          // that others can read and that it keeps for 30 days.
          env: { ...process.env, WRANGLER_SEND_METRICS: 'false', WRANGLER_WRITE_LOGS: 'false' },
        });
      } catch (error) {
        // Never echo the command line: it holds the statement, whose literals are hashes and ids.
        throw new ToolError(`wrangler d1 ${String(args[1])} failed (exit ${String((error as { status?: unknown }).status ?? 'unknown')})`);
      }
    });
  }

  /** What Cloudflare itself says about the configured id: a name in a local file proves nothing. */
  info(): { uuid?: unknown; name?: unknown } {
    const output = this.runner(['d1', 'info', this.target.database, '--json', '--config', this.target.config]);
    const start = output.indexOf('{');
    if (start < 0) throw new ToolError('wrangler returned no JSON');
    return JSON.parse(output.slice(start)) as { uuid?: unknown; name?: unknown };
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

type Wrangler = { vars?: Record<string, string>; d1_databases?: { database_name?: string; database_id?: string }[] };
/** The maintainer's shell: it holds the database ids, which are never committed. */
type Shell = Readonly<Record<string, string | undefined>>;

/** The remote databases, each with the variable of the maintainer's shell that holds its id. */
const REMOTE = {
  preview: { database: 'waitlist-preview', id: 'MARKETING_PREVIEW_D1_DATABASE_ID' },
  production: { database: 'waitlist', id: 'MARKETING_PRODUCTION_D1_DATABASE_ID' },
} as const;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/**
 * Why a remote target is refused, or null (MW.5 requirement 6; MW.6). The configuration names exactly one
 * D1 database, the one of `environment`, with that ENVIRONMENT, and its id is the one in the maintainer's
 * shell and not the other environment's, so a configuration pointed at another database fails before any
 * wrangler call. Production's must also pass every rule of the deployed configuration
 * (scripts/wrangler-config.ts), so it stays closed while its domain, texts or widget are placeholders.
 */
export function remoteTargetProblem(wrangler: Wrangler, shell: Shell, environment: keyof typeof REMOTE = 'preview'): string | null {
  const own = REMOTE[environment];
  const other = REMOTE[environment === 'preview' ? 'production' : 'preview'];
  const databases = wrangler.d1_databases ?? [];
  if (databases.length !== 1) return 'a remote configuration must name exactly one D1 database';
  const [database] = databases as [{ database_name?: string; database_id?: string }];
  if (database.database_name !== own.database) return `this use is limited to only the ${environment} database ${own.database}`;
  if (wrangler.vars?.ENVIRONMENT !== environment) return `this use needs a ${environment} configuration (ENVIRONMENT=${environment})`;
  const id = shell[own.id];
  if (id === undefined || !UUID.test(id)) return `set ${own.id} to the ${environment} database id (wrangler d1 info) for remote use`;
  if (database.database_id !== id) return `the configuration's database id is not the ${environment} database's (${own.id})`;
  const otherId = shell[other.id];
  // Production always exists beside a preview; the preview also works before production exists.
  if (environment === 'production' && (otherId === undefined || !UUID.test(otherId))) return `set ${other.id} to the preview database id as well: the two are compared`;
  if (id === otherId) return `${own.id} and ${other.id} hold the same id`;
  if (environment === 'production') {
    const [problem] = configProblems(wrangler as WranglerConfig, 'production', { siteSitekey: turnstile.sitekey });
    if (problem !== undefined) return `production stays closed: ${problem}`;
  }
  return null;
}

export interface TargetOptions {
  config: string;
  /** What --environment names; without it, `local`, or `preview` with --remote. */
  environment?: string | undefined;
  remote: boolean;
  persistTo: string | null;
  /** Set by a tool that works with test data only: what it is, for the refusal. */
  previewOnly?: string;
}

/** The checked D1 target of a wrangler configuration, and the configuration. */
export function targetOf(options: TargetOptions, shell: Shell = process.env): { target: WranglerTarget; wrangler: Wrangler } {
  const environment = options.environment ?? (options.remote ? 'preview' : 'local');
  if (environment !== 'local' && environment !== 'preview' && environment !== 'production') throw new ToolError('--environment must be local, preview or production');
  if (environment === 'production' && options.previewOnly !== undefined) throw new ToolError(`${options.previewOnly} works with test data only, never on production`);
  if ((environment !== 'local') !== options.remote) throw new ToolError('--environment preview and production need --remote, and local refuses it');
  const wrangler = JSON.parse(readFileSync(options.config, 'utf8')) as Wrangler;
  if (environment !== 'local') {
    const problem = remoteTargetProblem(wrangler, shell, environment);
    if (problem !== null) throw new ToolError(problem);
    if (options.persistTo !== null) throw new ToolError('--persist-to is for a local database only');
  } else if (wrangler.vars?.ENVIRONMENT === 'production') {
    // Without this, a forgotten flag would answer from an empty local database: "0 erased".
    throw new ToolError('a production configuration needs --environment production --remote');
  }
  const database = wrangler.d1_databases?.[0]?.database_name;
  if (database === undefined) throw new ToolError('the wrangler configuration names no D1 database');
  return { target: { config: path.resolve(options.config), database, remote: options.remote, persistTo: options.persistTo }, wrangler };
}

/** Refuses a remote database that is not, by Cloudflare's own answer, the one it should be; before any SQL. */
export function confirmDatabase(db: WranglerD1, wrangler: Wrangler): void {
  if (!db.target.remote) return;
  const { uuid, name } = db.info();
  if (uuid !== wrangler.d1_databases?.[0]?.database_id || name !== db.target.database) {
    throw new ToolError(`Cloudflare does not show this id as the ${String(wrangler.vars?.ENVIRONMENT)} database ${db.target.database}: nothing was read or changed`);
  }
}

/**
 * How many entries these keys do not open or do not find: each one is opened and its hash compared. An
 * address is found by its keyed hash only, so an erasure with other keys would find nobody.
 */
export async function unreadableEntries({ db, config }: Pick<ToolContext, 'db' | 'config'>): Promise<{ total: number; unreadable: number }> {
  const rows = (await q(db, 'SELECT id, email_hash, email_hash_version, email_ciphertext, email_key_version FROM waitlist_entry').all()).results;
  const readable = async (row: Record<string, unknown>): Promise<boolean> => {
    const hashKey = config.emailHashKeys.keys.get(int(row.email_hash_version)!);
    const encKey = config.emailEncKeys.keys.get(int(row.email_key_version)!);
    if (hashKey === undefined || encKey === undefined) return false;
    try {
      const address = new TextDecoder().decode(await decrypt(encKey, bytes(row.email_ciphertext)!, `waitlist_entry.email|${String(row.id)}`));
      return equalBytes(await hmac(hashKey, `email|${address}`), bytes(row.email_hash)!);
    } catch {
      return false;
    }
  };
  const answers = await Promise.all(rows.map(readable));
  return { total: rows.length, unreadable: answers.filter((answer) => !answer).length };
}

/** Refuses when some entry cannot be read. */
export function requireReadable({ total, unreadable }: { total: number; unreadable: number }): void {
  if (unreadable > 0) throw new ToolError(`${unreadable} of ${total} entries cannot be read with these keys: wrong keys or a damaged entry`);
}

/** How an erasure or a revocation ends while some entries cannot be read: never as done. */
export function requireNoneHidden({ total, unreadable }: { total: number; unreadable: number }, handled: number, done: string): void {
  if (unreadable === 0) return;
  const why = '(wrong keys or a damaged entry)';
  if (handled === 0) throw new ToolError(`no entry of this address was found, but it may be one of the ${unreadable} of ${total} entries that cannot be read ${why}`);
  throw new ToolError(`${handled} ${handled === 1 ? 'entry of this address was' : 'entries of this address were'} ${done}, but a second one cannot be ruled out: ${unreadable} of ${total} entries cannot be read ${why}`);
}

/** Whether the Worker at `origin` reports maintenance (MAINTENANCE_MODE or a restore's lock); no answer is an error. */
export async function maintenanceOf(origin: string): Promise<boolean> {
  let body: { maintenance?: unknown };
  try {
    body = (await (await fetch(new URL('/api/v1/health', origin), { redirect: 'error', signal: AbortSignal.timeout(10_000), headers: { 'User-Agent': TOOL_USER_AGENT } })).json()) as { maintenance?: unknown };
  } catch {
    throw new ToolError(`the Worker at ${origin} did not answer its health check`);
  }
  if (typeof body.maintenance !== 'boolean') throw new ToolError(`the Worker at ${origin} did not say whether it is in maintenance mode`);
  return body.maintenance;
}

/**
 * Refuses a change that a restore would undo: what happens after `restore export` is not in the export. The
 * database says whether a reconciliation is unfinished, and the Worker of a remote database whether it is
 * in maintenance mode, which every restore starts with and only the Worker knows. `workerClosed` skips the
 * Worker's answer, for a Worker that is closed or gone for another reason; the person then has to say so
 * (./approval.ts).
 */
export async function requireNoRestore(tool: ToolContext, workerClosed = false): Promise<void> {
  const state = await schemaState(tool.db);
  if (!state.current) throw new ToolError('the database does not say whether a restore is running: its schema is not current, or it did not answer');
  if (state.restoreLocked) throw new ToolError('a restore is not finished (the restore lock): it would undo this; finish it first');
  if (tool.target.remote && !workerClosed && await maintenanceOf(tool.config.siteOrigin)) throw new ToolError('the Worker is in maintenance mode: a restore would undo this; wait until it is open again');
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
      + 'maintenance mode stays ON; apply worker/migrations/ to the database again, then run apply');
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
 * Builds the tool context: the wrangler configuration's vars, the secrets from `keys` (a JSON object of
 * secret names, outside the work tree, never printed) and the Worker's own configuration check, so a
 * tool refuses what the Worker would refuse, except for the secrets that only the Worker uses.
 */
export async function open(options: TargetOptions & { keys: string }, runner?: (args: string[]) => string): Promise<ToolContext> {
  const production = options.environment === 'production';
  const keysFile = privatePath(options.keys, 'the key file', options.environment);
  // Checked and read through one descriptor, so the file that is read is the one that was checked.
  const keysText = readRegularFile(keysFile)?.toString('utf8');
  if (keysText === undefined) throw new ToolError('the key file is missing, unreadable or not a regular file');
  if (production && (statSync(keysFile).mode & 0o077) !== 0) throw new ToolError('the key file must be readable by its owner only (chmod 600)');
  const { target, wrangler } = targetOf(options);
  const secrets = JSON.parse(keysText) as Record<string, unknown>;
  const env: Record<string, unknown> = { ...wrangler.vars };
  for (const name of SECRET_NAMES) if (secrets[name] !== undefined) env[name] = typeof secrets[name] === 'string' ? secrets[name] : JSON.stringify(secrets[name]);
  const db = new WranglerD1(target, runner);
  env.DB = db;
  let config: Config;
  try {
    config = await buildConfig(env as unknown as Env, undefined, 'tools');
  } catch (error) {
    throw error instanceof ConfigError ? new ToolError(`the configuration or the key file is refused: ${error.code}`) : error;
  }
  confirmDatabase(db, wrangler);
  return { db, config, vars: wrangler.vars ?? {}, target };
}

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

/** Reads one line (an address) from standard input, so it never appears in argv or shell history. */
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
  environment: { type: 'string' },
  remote: { type: 'boolean', default: false },
  'persist-to': { type: 'string' },
} as const;

/** The options of `open` from a tool's parsed command line. */
export function optionsOf(values: { config: string; keys?: string | undefined; environment?: string | undefined; remote: boolean; 'persist-to'?: string | undefined }): TargetOptions & { keys: string } {
  if (values.keys === undefined) throw new ToolError('--keys FILE is required');
  return { config: values.config, keys: values.keys, environment: values.environment, remote: values.remote, persistTo: values['persist-to'] ?? null };
}

export async function main(run: () => Promise<void>): Promise<void> {
  try {
    await run();
  } catch (error) {
    // Only the refusals of the tools and of the restore are printed with their message (written never to hold an address,
    // a token or a key); any other error, an argument parser's included (it echoes arguments), by its
    // kind only.
    const tool = path.basename(process.argv[1] ?? 'tool');
    if (error instanceof ToolError || error instanceof RestoreRefused) console.error(`${tool}: ${error.message}`);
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
