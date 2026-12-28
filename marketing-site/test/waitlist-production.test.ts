// The maintainer's tools on production (MW.6): closed today; once production may open, only for a command
// that names it, on exactly its database, with its own keys, and with a typed approval for everything that
// changes or exports data. The tools run as the maintainer runs them, in a copy of the site
// (production-site.ts) whose Wrangler is a stand-in over node:sqlite. Addresses are synthetic, keys fresh.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { closeSync, existsSync, fstatSync, mkdirSync, mkdtempSync, openSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { describe, test } from 'node:test';
import { approved } from '../tools/waitlist/approval.ts';
import { remoteTargetProblem, SITE, ToolError } from '../tools/waitlist/lib.ts';
import { randomBytes, toBase64Url } from '../worker/src/crypto.ts';
import { entrySql, healthStub, PREVIEW_ID, PRODUCTION_ID, PRODUCTION_ORIGIN, productionSite, renderProduction, runTool, type Keys, type ToolRun } from './production-site.ts';

/**
 * Wrangler over the SQLite file of WAITLIST_DB: `d1 info`, which knows the two databases of the account by
 * their ids, and `d1 execute --remote --json`, one command as one transaction. It notes every call and
 * refuses one that would leave a log. WAITLIST_MEANWHILE is somebody else's SQL, run just before `execute`
 * number WAITLIST_AT.
 */
const WRANGLER = `
import { appendFileSync, readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
const args = process.argv.slice(2);
if (process.env.WRANGLER_WRITE_LOGS !== 'false') throw new Error('this call would write a log file');
appendFileSync(process.env.WAITLIST_CALLS, JSON.stringify(args.includes('--command') ? args.slice(0, args.indexOf('--command')) : args) + '\\n');
if (args[1] === 'info') {
  const id = JSON.parse(readFileSync(args[args.indexOf('--config') + 1], 'utf8')).d1_databases[0].database_id;
  console.log(JSON.stringify({ uuid: id, name: { '${PRODUCTION_ID}': 'waitlist', '${PREVIEW_ID}': 'waitlist-preview' }[id], num_tables: 9, ...JSON.parse(process.env.WAITLIST_INFO ?? '{}') }, null, 2));
  process.exit(0);
}
const db = new DatabaseSync(process.env.WAITLIST_DB);
const calls = readFileSync(process.env.WAITLIST_CALLS, 'utf8').split('\\n').filter((line) => line.includes('"execute"')).length;
if (process.env.WAITLIST_MEANWHILE && calls === Number(process.env.WAITLIST_AT)) db.exec(process.env.WAITLIST_MEANWHILE);
db.exec('PRAGMA foreign_keys = ON; BEGIN IMMEDIATE');
const text = (row) => Object.fromEntries(Object.entries(row).map(([name, value]) => [name, value instanceof Uint8Array ? '[' + [...value].join(', ') + ']' : value]));
const results = args[args.indexOf('--command') + 1].split(';\\n').map((sql) => ({ results: db.prepare(sql).all().map(text), success: true, meta: {} }));
db.exec('COMMIT');
console.log(JSON.stringify(results));
`;

const base = mkdtempSync(path.join(tmpdir(), 'waitlist-production-'));
const site = productionSite(base, WRANGLER);
const CONFIG = renderProduction(site, 'tools', path.join(base, 'wrangler.production-tools.json'));

const ring = (prefix: string) => ({ [`${prefix}-1`]: toBase64Url(randomBytes(32)) });
const freshKeys = (prefix = 'prod'): Keys => ({ EMAIL_HASH_KEYS: ring(prefix), EMAIL_ENC_KEYS: ring(prefix), MANAGE_LINK_KEYS: ring(prefix), RATE_BUCKET_KEY: toBase64Url(randomBytes(32)) });

/** A file's permissions and content, both read through one descriptor, so that they belong to the same file. */
function modeAndText(file: string): { mode: number; text: string } {
  const descriptor = openSync(file, 'r');
  try {
    return { mode: fstatSync(descriptor).mode & 0o777, text: readFileSync(descriptor, 'utf8') };
  } finally {
    closeSync(descriptor);
  }
}

/** One production database with its own keys and directory. */
class Production {
  readonly home = mkdtempSync(path.join(base, 'case-'));
  readonly keys = freshKeys();
  readonly db: DatabaseSync;
  readonly keyFile: string;

  constructor() {
    this.db = new DatabaseSync(path.join(this.home, 'waitlist.sqlite'));
    for (const file of readdirSync(path.join(SITE, 'worker', 'migrations')).sort()) this.db.exec(readFileSync(path.join(SITE, 'worker', 'migrations', file), 'utf8'));
    this.keyFile = this.file('keys.json', JSON.stringify(this.keys));
    this.file('calls', '');
  }

  file(name: string, content: string, mode = 0o600): string {
    writeFileSync(path.join(this.home, name), content, { mode });
    return path.join(this.home, name);
  }

  async add(...emails: string[]): Promise<this> {
    for (const email of emails) this.db.exec(await entrySql(this.keys, email));
    return this;
  }

  count(table: string, where = '1'): number {
    return Number(this.db.prepare(`SELECT count(*) AS n FROM ${table} WHERE ${where}`).get()!.n);
  }

  calls(): string[][] {
    return readFileSync(path.join(this.home, 'calls'), 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line) as string[]);
  }

  /** A tool with the flags of production; `flags` replaces them. */
  run(tool: string, args: string[] = [], options: { input?: string; typed?: string; flags?: string[]; keys?: string; config?: string; env?: Record<string, string> } = {}): ToolRun {
    const keys = tool === 'waitlist-d1-verify.ts' ? [] : ['--keys', options.keys ?? this.keyFile];
    return runTool({
      site, tool, args: [...args, ...keys, '--config', options.config ?? CONFIG, ...(options.flags ?? ['--environment', 'production', '--remote'])],
      env: {
        WAITLIST_DB: path.join(this.home, 'waitlist.sqlite'), WAITLIST_CALLS: path.join(this.home, 'calls'), WAITLIST_MAINTENANCE: tool === 'waitlist-restore.ts' ? 'on' : 'off', NODE_OPTIONS: `--import=${healthStub(base)}`,
        MARKETING_PRODUCTION_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PREVIEW_D1_DATABASE_ID: PREVIEW_ID,
        // The tools' own setting wins over the shell's.
        WRANGLER_WRITE_LOGS: 'true', ...options.env,
      },
      ...(options.input === undefined ? {} : { input: options.input }), ...(options.typed === undefined ? {} : { typed: options.typed }),
    });
  }
}

/** The number of the first `execute` after the approval: the check for a restore comes before anything else. */
const CHANGE_AT = { 'waitlist-erase.ts': '4', 'waitlist-revoke.ts': '4', 'waitlist-send.ts': '5' } as const;

const refused = (result: ToolRun, message: RegExp) => {
  assert.equal(result.status, 1, result.stdout);
  assert.match(result.stderr, message);
};
const ANN = 'ann@mail.example';
const BOB = 'bob@mail.example';
const TEMPLATE = 'beta-update-t1-placeholder';

/** A preview configuration for the database `id`, and the health answers of the preview's origin. */
function previewOf(p: Production, id: string): { config: string; health: string } {
  const origin = 'https://marketing-preview.example.workers.dev';
  const config = path.join(p.home, 'preview.json');
  const rendered = spawnSync(process.execPath, [path.join(site, 'scripts', 'wrangler-config.ts'), '--environment', 'preview', '--purpose', 'tools', '--site-origin', origin, '--database-id', id, '--out', config]);
  assert.equal(rendered.status, 0);
  return { config, health: healthStub(p.home, origin) };
}

/** Every tool that changes or exports data: its arguments, the dry run and the phrase for one confirmed entry. */
const CHANGES: { tool: string; args: (p: Production) => string[]; input?: string; dryRun: string; phrase: string }[] = [
  { tool: 'waitlist-erase.ts', args: () => [], input: ANN, dryRun: '{"dryRun":true,"entriesToErase":1,"entriesUnreadable":0}', phrase: 'erase 1 on production' },
  { tool: 'waitlist-revoke.ts', args: () => [], input: ANN, dryRun: '{"dryRun":true,"entriesToRevoke":1,"entriesUnreadable":0}', phrase: 'revoke 1 on production' },
  { tool: 'waitlist-send.ts', args: () => ['--template', TEMPLATE], dryRun: '{"dryRun":true,"mailsToQueue":1,"capacity":210,"alreadyQueued":0}', phrase: 'send 1 on production' },
  { tool: 'waitlist-export.ts', args: (p) => ['--out', path.join(p.home, 'leads.csv')], dryRun: '{"dryRun":true,"entriesToExport":1}', phrase: 'export 1 on production' },
  { tool: 'waitlist-d1-verify.ts', args: () => [], dryRun: '{"dryRun":true,"scratchTable":"verify_probe"}', phrase: 'verify on production' },
  { tool: 'waitlist-restore.ts', args: (p) => ['export', '--origin', PRODUCTION_ORIGIN, '--out', path.join(p.home, 'restore.json')], dryRun: '{"dryRun":true,"ledgerRows":0,"epochs":0}', phrase: 'export 0 ledger rows on production' },
];
/** The tools whose work a restore would undo. */
const WITHDRAWALS_AND_MAIL = CHANGES.slice(0, 3);
const TOOLS: Pick<(typeof CHANGES)[number], 'tool' | 'args' | 'input'>[] = [...CHANGES, { tool: 'waitlist-status.ts', args: () => [] }];
/** Everything a change could touch. */
const snapshot = (p: Production) => JSON.stringify([
  p.db.prepare('SELECT id, status, manage_epoch FROM waitlist_entry ORDER BY id').all(), p.count('email_outbox'), p.count('withdrawal_ledger'), p.count('sqlite_master'),
  existsSync(path.join(p.home, 'leads.csv')), existsSync(path.join(p.home, 'restore.json')),
]);

// ==================== CLOSED TODAY ====================

describe('production is closed while its domain, texts and widget are placeholders', () => {
  test('givenThisRepository_whenProductionConfigurationRendered_thenRefusedAndNothingWritten', () => {
    for (const purpose of ['tools', 'migrations']) {
      const out = path.join(base, `today-${purpose}.json`);
      const result = spawnSync(process.execPath, [path.join(SITE, 'scripts', 'wrangler-config.ts'), '--environment', 'production', '--purpose', purpose, '--database-id', PRODUCTION_ID, '--out', out], { encoding: 'utf8' });
      assert.equal(result.status, 1);
      assert.match(result.stderr, /placeholder_origin_on_production/);
      assert.equal(existsSync(out), false);
    }
  });

  test('givenThisRepository_whenAnyToolNamesProduction_thenRefusedBeforeAnyWranglerCall', async () => {
    const p = await new Production().add(ANN);
    for (const { tool, args, input = '' } of TOOLS) {
      const keys = tool === 'waitlist-d1-verify.ts' ? [] : ['--keys', p.keyFile];
      const result = spawnSync(process.execPath, [path.join(SITE, 'tools', tool), ...args(p), ...keys, '--config', CONFIG, '--environment', 'production', '--remote'],
        { encoding: 'utf8', input, env: { ...process.env, MARKETING_PRODUCTION_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PREVIEW_D1_DATABASE_ID: PREVIEW_ID } });
      assert.equal(result.status, 1, tool);
      assert.match(result.stderr, /production stays closed: vars\.SITE_ORIGIN must be the site origin/, tool);
      assert.equal(result.stdout, '', tool);
    }
  });
});

// ==================== THE OPT-IN AND THE TARGET ====================

describe('production only when named, and only its own database', () => {
  test('givenProductionConfigurationWithoutItsName_whenAnyToolRuns_thenRefusedBeforeAnyWranglerCall', async () => {
    const p = await new Production().add(ANN);
    for (const { tool, args, input } of TOOLS) {
      const run = (flags: string[]) => p.run(tool, args(p), { flags, ...(input === undefined ? {} : { input }) });
      refused(run(['--remote']), /only the preview database waitlist-preview/);
      refused(run(['--environment', 'preview', '--remote']), /only the preview database waitlist-preview/);
      refused(run(['--environment', 'production']), /need --remote/);
      refused(run(['--environment', 'local', '--remote']), /need --remote, and local refuses it/);
      refused(run(['--environment', 'prod', '--remote']), /must be local, preview or production/);
      refused(run([]), /needs --environment production --remote/);
    }
    assert.deepEqual(p.calls(), []);
  });

  test('givenAnotherDatabase_whenProductionNamed_thenRefused', () => {
    const rendered = JSON.parse(readFileSync(CONFIG, 'utf8')) as { vars: Record<string, string>; d1_databases: { database_name: string; database_id: string }[] };
    const shell = { MARKETING_PRODUCTION_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PREVIEW_D1_DATABASE_ID: PREVIEW_ID };
    const change = (edit: (config: typeof rendered) => void) => {
      const config = structuredClone(rendered);
      edit(config);
      return config;
    };
    const problem = (config: typeof rendered, ids: Record<string, string> = shell) => String(remoteTargetProblem(config, ids, 'production'));
    assert.match(problem(change((config) => { config.d1_databases[0]!.database_name = 'waitlist-preview'; })), /only the production database waitlist$/);
    assert.match(problem(change((config) => { config.d1_databases.push(config.d1_databases[0]!); })), /exactly one D1 database/);
    assert.match(problem(change((config) => { config.vars.ENVIRONMENT = 'preview'; })), /ENVIRONMENT=production/);
    assert.match(problem(change((config) => { config.d1_databases[0]!.database_id = PREVIEW_ID; })), /not the production database's/);
    assert.match(problem(rendered, { MARKETING_PREVIEW_D1_DATABASE_ID: PREVIEW_ID }), /set MARKETING_PRODUCTION_D1_DATABASE_ID/);
    assert.match(problem(rendered, { ...shell, MARKETING_PREVIEW_D1_DATABASE_ID: PRODUCTION_ID }), /hold the same id/);
    // The preview's side of the same rule.
    const preview = { vars: { ENVIRONMENT: 'preview' }, d1_databases: [{ database_name: 'waitlist-preview', database_id: PRODUCTION_ID }] };
    assert.match(String(remoteTargetProblem(preview, { MARKETING_PREVIEW_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PRODUCTION_D1_DATABASE_ID: PRODUCTION_ID })), /hold the same id/);
  });

  test('givenEditedProductionConfiguration_whenToolRuns_thenRefusedByTheDeployRules', () => {
    const p = new Production();
    const rendered = JSON.parse(readFileSync(CONFIG, 'utf8')) as Record<string, unknown> & { vars: Record<string, string> };
    for (const [name, config] of [['env', { ...rendered, env: { other: {} } }], ['MAIL_TRANSPORT', { ...rendered, vars: { ...rendered.vars, MAIL_TRANSPORT: 'capture' } }]] as const) {
      refused(p.run('waitlist-status.ts', [], { config: p.file(`${name}.json`, JSON.stringify(config)) }), /production stays closed/);
    }
    assert.deepEqual(p.calls(), []);
  });

  test('givenTestDataTools_whenProductionNamed_thenRefused', () => {
    const p = new Production();
    const state = path.join(p.home, 'state.json');
    refused(p.run('waitlist-preview-roundtrip.ts', ['--origin', PRODUCTION_ORIGIN]), /the round trip works with test data only, never on production/);
    for (const command of ['seed', 'withdraw', 'verify']) {
      refused(p.run('waitlist-restore-drill.ts', [command, '--origin', PRODUCTION_ORIGIN, '--state', state, '--expect', 'restored']), /the restore drill works with test data only, never on production/);
    }
    assert.deepEqual(p.calls(), []);
    assert.equal(existsSync(state), false);
  });
});

describe("the account's own answer", () => {
  test('givenPreviewNamesThatHoldProductionsId_whenAnyPreviewToolRuns_thenRefusedByTheDatabasesRealName', async () => {
    const p = await new Production().add(ANN);
    const { config, health } = previewOf(p, PRODUCTION_ID);
    const keys = p.file('prev.json', JSON.stringify({ ...freshKeys('prev'), CAPTURE_KEYS: ring('prev') }));
    for (const { tool, args, input } of TOOLS) {
      refused(p.run(tool, args(p), { config, keys, flags: ['--remote'], env: { MARKETING_PREVIEW_D1_DATABASE_ID: PRODUCTION_ID, MARKETING_PRODUCTION_D1_DATABASE_ID: '', NODE_OPTIONS: `--import=${health}` }, ...(input === undefined ? {} : { input }) }),
        /Cloudflare does not show this id as the preview database waitlist-preview/);
    }
    assert.ok(p.calls().every((args) => args[1] === 'info'), 'no SQL is sent');
    assert.equal(p.count('email_outbox'), 0);
  });

  test('givenAnotherNameOrIdInTheAnswer_whenProductionNamed_thenRefusedBeforeAnySql', () => {
    const p = new Production();
    for (const info of [{ name: 'waitlist-preview' }, { uuid: PREVIEW_ID }, { name: null }]) {
      refused(p.run('waitlist-status.ts', [], { env: { WAITLIST_INFO: JSON.stringify(info) } }), /does not show this id as the production database waitlist/);
    }
    assert.ok(p.calls().every((args) => args[1] === 'info'));
  });

  test('givenPreviewIdUnsetOrInvalid_whenProductionNamed_thenRefusedBeforeAnyWranglerCall', () => {
    const p = new Production();
    for (const id of ['', 'waitlist-preview']) refused(p.run('waitlist-status.ts', [], { env: { MARKETING_PREVIEW_D1_DATABASE_ID: id } }), /set MARKETING_PREVIEW_D1_DATABASE_ID/);
    assert.deepEqual(p.calls(), []);
  });
});

// ==================== NOTHING BETWEEN A RESTORE'S EXPORT AND ITS APPLY ====================

describe('a restore in progress', () => {
  test('givenMaintenanceOrNoAnswerOrTheRestoreLock_whenErasingRevokingOrSending_thenRefusedAndNothingChanged', async () => {
    for (const { tool, args, input } of WITHDRAWALS_AND_MAIL) {
      const p = await new Production().add(ANN);
      const run = (maintenance: string) => p.run(tool, args(p), { env: { WAITLIST_MAINTENANCE: maintenance }, ...(input === undefined ? {} : { input }) });
      refused(run('on'), /the Worker is in maintenance mode: a restore would undo this/);
      refused(run('none'), /did not answer its health check/);
      p.db.exec('INSERT INTO restore_lock (id, started_at) VALUES (1, 1)');
      refused(run('off'), /a restore is not finished \(the restore lock\)/);
    }
  });

  test('givenDatabaseThatCannotSayWhetherARestoreRuns_whenChanging_thenRefused', async () => {
    for (const damage of ['DROP TABLE restore_lock', 'UPDATE schema_version SET min_code_level = 99']) {
      for (const { tool, args, input } of WITHDRAWALS_AND_MAIL) {
        const p = await new Production().add(ANN);
        p.db.exec(damage);
        refused(p.run(tool, args(p), input === undefined ? {} : { input }), /the database does not say whether a restore is running/);
      }
    }
  });

  test('givenWorkerClosedWithoutARestore_whenErasingOrRevokingWithTheFlag_thenItsOwnPhraseIsNeeded', async () => {
    const flag = '--worker-closed-without-restore';
    for (const { tool, input, phrase } of CHANGES.slice(0, 2)) {
      for (const maintenance of ['on', 'none']) {
        const p = await new Production().add(ANN);
        const before = snapshot(p);
        const run = (args: string[], typed?: string) => p.run(tool, [flag, ...args], { input: input!, env: { WAITLIST_MAINTENANCE: maintenance }, ...(typed === undefined ? {} : { typed }) });
        assert.equal(run([]).status, 0, 'the dry run');
        // The usual phrase does not say that no restore is running.
        assert.match(run(['--execute'], phrase).stdout, /not confirmed/);
        assert.equal(snapshot(p), before);
        // The restore lock still counts.
        p.db.exec('INSERT INTO restore_lock (id, started_at) VALUES (1, 1)');
        refused(run([]), /the restore lock/);
        p.db.exec('DELETE FROM restore_lock');
        const done = run(['--execute'], `no restore is running: ${phrase}`);
        assert.equal(done.status, 0, done.stdout);
        assert.notEqual(snapshot(p), before);
      }
    }
  });

  test('givenTheFlag_whenSendingOrOutsideProduction_thenRefused', async () => {
    const p = await new Production().add(ANN);
    refused(p.run('waitlist-send.ts', ['--template', TEMPLATE, '--worker-closed-without-restore']), /invalid arguments/);
    refused(p.run('waitlist-erase.ts', ['--worker-closed-without-restore'], { input: ANN, flags: ['--remote'] }), /--worker-closed-without-restore is for production/);
  });
});

// ==================== THE KEYS ====================

describe("production's own keys", () => {
  test('givenPreviewOrLocalOrCaptureKeys_whenProductionNamed_thenRefusedBeforeAnyWranglerCall', () => {
    const p = new Production();
    for (const prefix of ['prev', 'dev']) refused(p.run('waitlist-status.ts', [], { keys: p.file(`${prefix}.json`, JSON.stringify(freshKeys(prefix))) }), /holds_non_production_version/);
    refused(p.run('waitlist-status.ts', [], { keys: p.file('capture.json', JSON.stringify({ ...p.keys, CAPTURE_KEYS: ring('prod') })) }), /capture_keys_on_production/);
    assert.deepEqual(p.calls(), []);
  });

  test('givenProductionKeys_whenPreviewOpened_thenRefusedBeforeAnyWranglerCall', () => {
    const p = new Production();
    const { config } = previewOf(p, PREVIEW_ID);
    refused(p.run('waitlist-status.ts', [], { config, flags: ['--remote'], keys: p.file('prod-capture.json', JSON.stringify({ ...p.keys, CAPTURE_KEYS: ring('prod') })) }), /email_hash_keys_version_prefix/);
    // With its own keys the preview opens as before, without --environment.
    const own = p.run('waitlist-status.ts', [], { config, flags: ['--remote'], keys: p.file('prev-capture.json', JSON.stringify({ ...freshKeys('prev'), CAPTURE_KEYS: ring('prev') })) });
    assert.equal(own.status, 0, own.stderr);
    assert.ok(p.calls().length > 0 && p.calls().every((args) => args[2] === 'waitlist-preview'));
  });

  test('givenKeysOfAnotherDatabaseOrAMissingVersion_whenErasing_thenRefusedInsteadOfNobodyFound', async () => {
    const p = await new Production().add(ANN);
    const wrong = /one of the 1 of 1 entries that cannot be read \(wrong keys or a damaged entry\)/;
    refused(p.run('waitlist-erase.ts', [], { input: ANN, keys: p.file('other.json', JSON.stringify(freshKeys())) }), wrong);
    // The right encryption key beside another hash key finds nobody either.
    refused(p.run('waitlist-erase.ts', [], { input: ANN, keys: p.file('mixed.json', JSON.stringify({ ...freshKeys(), EMAIL_ENC_KEYS: p.keys.EMAIL_ENC_KEYS })) }), wrong);
    p.db.exec(await entrySql({ EMAIL_HASH_KEYS: { 'prod-2': toBase64Url(randomBytes(32)) }, EMAIL_ENC_KEYS: { 'prod-2': toBase64Url(randomBytes(32)) } }, BOB, { version: 2 }));
    refused(p.run('waitlist-erase.ts', [], { input: BOB }), /1 of 2 entries that cannot be read/);
    for (const [tool, args] of [['waitlist-send.ts', ['--template', TEMPLATE]], ['waitlist-export.ts', ['--out', path.join(p.home, 'leads.csv')]]] as const) refused(p.run(tool, [...args]), /1 of 2 entries cannot be read/);
    assert.equal(p.count('waitlist_entry'), 2);
    // A status needs no key: it answers, and says so.
    assert.match(p.run('waitlist-status.ts').stdout, /"entries_unreadable":1/);
  });

  test('givenEntryUnderAnotherRingOfTheSameVersion_whenItsPersonIsErased_thenNeverReportedAsDone', async () => {
    const p = await new Production().add(ANN);
    p.db.exec(await entrySql(freshKeys(), BOB));
    for (const tool of ['waitlist-erase.ts', 'waitlist-revoke.ts']) refused(p.run(tool, [], { input: BOB }), /no entry of this address was found, but it may be one of the 1 of 2 entries that cannot be read/);
    // Whoever can be found is erased, and the tool still does not call it complete.
    assert.equal(p.run('waitlist-erase.ts', [], { input: ANN }).stdout, '{"dryRun":true,"entriesToErase":1,"entriesUnreadable":1}\n');
    const found = p.run('waitlist-erase.ts', ['--execute'], { input: ANN, typed: 'erase 1 on production' });
    assert.equal(found.status, 1);
    assert.match(found.stdout, /\{"erased":1\}\n[^]*1 entry of this address was erased, but a second one cannot be ruled out: 1 of 2 entries cannot be read/);
    assert.equal(p.count('waitlist_entry'), 1);
  });

  test('givenKeyFileThatOthersCanReadOrInAnyWorkTree_whenProductionNamed_thenRefused', () => {
    const p = new Production();
    refused(p.run('waitlist-status.ts', [], { keys: p.file('open.json', JSON.stringify(p.keys), 0o644) }), /readable by its owner only/);
    mkdirSync(path.join(p.home, 'other', '.git'), { recursive: true });
    refused(p.run('waitlist-status.ts', [], { keys: p.file('other/keys.json', JSON.stringify(p.keys)) }), /outside every git work tree/);
  });
});

// ==================== THE DRY RUN AND THE TYPED APPROVAL ====================

describe('the approval of a change or an export', () => {
  test('givenProduction_whenRunWithoutExecute_thenDryRunAndNothingChanged', async () => {
    for (const { tool, args, input, dryRun } of CHANGES) {
      const p = await new Production().add(ANN);
      const before = snapshot(p);
      const result = p.run(tool, args(p), input === undefined ? {} : { input });
      assert.equal(result.status, 0, `${tool}: ${result.stderr}`);
      assert.equal(result.stdout, `${dryRun}\n`, tool);
      assert.match(result.stderr, /dry run: nothing was changed or exported/, tool);
      assert.equal(snapshot(p), before, tool);
    }
  });

  test('givenExecuteWithoutATerminal_whenRun_thenRefusedAndNothingChanged', async () => {
    for (const { tool, args, input, phrase } of CHANGES) {
      const p = await new Production().add(ANN);
      const before = snapshot(p);
      // The phrase on standard input approves nothing.
      refused(p.run(tool, [...args(p), '--execute'], { input: `${input ?? phrase}\n${phrase}\n` }), /needs a person at a terminal: nothing was changed or exported/);
      assert.equal(snapshot(p), before, tool);
    }
  });

  test('givenExecuteAndAnotherPhrase_whenTyped_thenRefusedAndNothingChanged', async () => {
    for (const { tool, args, input } of CHANGES) {
      const p = await new Production().add(ANN);
      const before = snapshot(p);
      const result = p.run(tool, [...args(p), '--execute'], { typed: 'yes', ...(input === undefined ? {} : { input }) });
      assert.equal(result.status, 1, tool);
      assert.match(result.stdout, /not confirmed: nothing was changed or exported/, tool);
      assert.equal(snapshot(p), before, tool);
    }
  });

  test('givenAnswers_whenApprovalAsked_thenOnlyTheExactPhrase', () => {
    const ask = (answer: string) => approved({ environment: 'production', execute: true }, 'erase 2', {}, () => answer);
    assert.equal(ask('erase 2 on production'), true);
    for (const answer of ['', 'y', 'erase 1 on production', 'Erase 2 on production', 'erase 2 on production ', 'erase 2']) assert.throws(() => ask(answer), ToolError, answer);
    // Elsewhere the tools act as before, and a flag that would promise a dry run is refused.
    assert.equal(approved({ environment: undefined, execute: false }, 'erase 2', {}, () => assert.fail('asked')), true);
    assert.throws(() => approved({ environment: 'preview', execute: true }, 'erase 2', {}), /--execute is for production/);
  });
});

// ==================== WHAT AN APPROVED RUN DOES ====================

describe('an approved run on production', () => {
  const approve = (p: Production, tool: string, args: string[], typed: string, input?: string) => {
    const result = p.run(tool, [...args, '--execute'], { typed, ...(input === undefined ? {} : { input }) });
    assert.equal(result.status, 0, result.stdout);
    assert.ok(!/@/.test(result.stdout + result.stderr), 'no address is printed');
    return result;
  };

  test('givenStatus_whenRun_thenCountsFromTheProductionDatabaseOnly', async () => {
    const p = await new Production().add(ANN, BOB);
    const result = p.run('waitlist-status.ts');
    assert.equal(result.stdout, '{"entry_confirmed":2,"suppressed_all":0}\n');
    const [info, ...rest] = p.calls();
    assert.deepEqual(info, ['d1', 'info', 'waitlist', '--json', '--config', CONFIG]);
    assert.ok(rest.length > 0 && rest.every((args) => args.slice(0, 3).join(' ') === 'd1 execute waitlist' && args.includes('--remote') && args[args.indexOf('--config') + 1] === CONFIG));
  });

  test('givenAddress_whenErased_thenEntryGoneLedgerRowKeptAndExportsRemembered', async () => {
    const p = await new Production().add(ANN, BOB);
    const result = approve(p, 'waitlist-erase.ts', [], 'erase 1 on production', ANN);
    assert.match(result.stdout, /\{"erased":1\}/);
    assert.match(result.stdout, /reminder: an earlier export may still hold this address/);
    assert.deepEqual([p.count('waitlist_entry'), p.count('withdrawal_ledger', "kind = 'erased'")], [1, 1]);
    // An unknown address needs no approval, because nothing changes.
    assert.equal(p.run('waitlist-erase.ts', [], { input: ANN }).stdout, '{"erased":0}\n');
  });

  test('givenAddress_whenRevoked_thenOnlyThatEntrysEpochMoves', async () => {
    const p = await new Production().add(ANN, BOB);
    assert.match(approve(p, 'waitlist-revoke.ts', [], 'revoke 1 on production', ANN).stdout, /\{"revoked":1\}/);
    assert.deepEqual([p.count('waitlist_entry', 'manage_epoch = 2'), p.count('waitlist_entry', 'manage_epoch = 1')], [1, 1]);
  });

  test('givenTemplate_whenSent_thenQueuedOnceAndTheNextDryRunSaysSo', async () => {
    const p = await new Production().add(ANN, BOB);
    assert.match(approve(p, 'waitlist-send.ts', ['--template', TEMPLATE], 'send 2 on production').stdout, /\{"queued":2\}/);
    assert.equal(p.count('email_outbox', "status = 'pending' AND kind = 'beta_update'"), 2);
    const again = p.run('waitlist-send.ts', ['--template', TEMPLATE]);
    assert.equal(again.stdout, '{"queued":0,"alreadyQueued":2}\n');
    assert.equal(again.status, 0);
  });

  test('givenMailingNearTheEndOfTheWaitlist_whenItHasNoRoom_thenTheRefusalNamesTheDaysThatAreLeft', async () => {
    const p = await new Production().add(...Array.from({ length: 46 }, (_, index) => `person${index}@mail.example`));
    const file = path.join(site, 'src', 'config', 'waitlist-end.json');
    const dates = readFileSync(file, 'utf8');
    // Between three and four days from now: three whole days for mail.
    const close = `${new Date(Date.now() + 4 * 86_400_000).toISOString().slice(0, 10)}T00:00:00Z`;
    writeFileSync(file, dates.replace(/"signUpsEnd": "[^"]+"/, `"signUpsEnd": "${close}"`));
    try {
      refused(p.run('waitlist-send.ts', ['--template', TEMPLATE]), /room for at most 45 updates in 3 days, before the waitlist ends, not 46: nothing was queued/);
    } finally {
      writeFileSync(file, dates);
    }
  });

  test('givenMailingThatStoppedHalfWay_whenRunAgain_thenOnlyThePeopleStillMissing', async () => {
    const people = Array.from({ length: 60 }, (_, index) => `person${index}@mail.example`);
    const p = await new Production().add(...people);
    // The second batch of 50 fails.
    const stopped = p.run('waitlist-send.ts', ['--template', TEMPLATE, '--execute'], { typed: 'send 60 on production', env: { WAITLIST_MEANWHILE: 'NO SQL', WAITLIST_AT: '9' } });
    assert.equal(stopped.status, 1);
    assert.equal(p.count('email_outbox'), 50);
    const rest = approve(p, 'waitlist-send.ts', ['--template', TEMPLATE], 'send 10 on production');
    assert.match(rest.stdout, /"mailsToQueue":10,"capacity":160,"alreadyQueued":50\}/);
    assert.deepEqual([p.count('email_outbox'), p.count('(SELECT entry_id FROM email_outbox GROUP BY entry_id)')], [60, 60]);
  });

  test('givenTemplateOfAnOldMailing_whenSentAgain_thenRefusedOrWarned', async () => {
    const p = await new Production().add(ANN);
    approve(p, 'waitlist-send.ts', ['--template', TEMPLATE], 'send 1 on production');
    await p.add(BOB);
    // Outbox rows are deleted 30 days after their end, so after half of that nobody can tell who had this mail.
    p.db.exec(`UPDATE email_outbox SET created_at = created_at - ${15 * 86_400_000}`);
    refused(p.run('waitlist-send.ts', ['--template', TEMPLATE]), /started 15 or more days ago.*use a new template version/);
    p.db.exec('DELETE FROM email_outbox');
    assert.match(p.run('waitlist-send.ts', ['--template', TEMPLATE]).stderr, /no mail of this template is on record, and records last 30 days: go on only if it was never sent/);
  });

  test('givenPlaceholderTemplate_whenSentOnProduction_thenRefused', async () => {
    const p = await new Production().add(ANN);
    refused(p.run('waitlist-send.ts', ['--template', 'beta-update-t0-placeholder']), /a placeholder template is never sent on production/);
    assert.equal(p.count('email_outbox'), 0);
  });

  test('givenExport_whenApproved_thenPrivateFileRegisterAndReminderAndNoAddressPrinted', async () => {
    const p = await new Production().add(ANN, BOB);
    const out = path.join(p.home, 'leads.csv');
    const result = approve(p, 'waitlist-export.ts', ['--out', out], 'export 2 on production');
    assert.match(result.stdout, /\{"exported":2\}/);
    assert.match(result.stdout, /reminder: leads\.csv holds decrypted addresses: .*delete it as soon as it is used/);
    const { mode, text: csv } = modeAndText(out);
    assert.equal(mode, 0o600);
    assert.ok(csv.includes(ANN) && csv.includes(BOB));
    const register = readFileSync(path.join(p.home, 'waitlist-exports.register.jsonl'), 'utf8');
    assert.ok(/"rows":2/.test(register) && !register.includes('@'));
  });

  test('givenExportToTheTerminalAnExistingFileOrAnyWorkTree_whenApproved_thenRefused', async () => {
    const p = await new Production().add(ANN);
    const register = path.join(p.home, 'register.jsonl');
    const earlier = p.file('earlier.csv', 'earlier');
    for (const out of ['/dev/stdout', '/dev/tty', earlier]) {
      const result = p.run('waitlist-export.ts', ['--out', out, '--register', register, '--execute'], { typed: 'export 1 on production' });
      assert.equal(result.status, 1, out);
      assert.match(result.stdout, /could not be written/, out);
      assert.ok(!result.stdout.includes('@'), out);
    }
    assert.equal(readFileSync(earlier, 'utf8'), 'earlier');
    assert.equal(existsSync(register), false);
    refused(p.run('waitlist-export.ts', ['--out', path.join(site, 'leads.csv')]), /outside the git work tree/);
    mkdirSync(path.join(p.home, 'other', '.git'), { recursive: true });
    refused(p.run('waitlist-export.ts', ['--out', path.join(p.home, 'other', 'leads.csv')]), /outside every git work tree/);
  });

  test('givenRegisterThatCannotBeWritten_whenExportApproved_thenNoFileOfAddressesIsLeft', async () => {
    const p = await new Production().add(ANN);
    const out = path.join(p.home, 'leads.csv');
    mkdirSync(path.join(p.home, 'register'));
    const result = p.run('waitlist-export.ts', ['--out', out, '--register', path.join(p.home, 'register'), '--execute'], { typed: 'export 1 on production' });
    assert.equal(result.status, 1);
    assert.match(result.stdout, /the export register could not be written: nothing was exported/);
    assert.equal(existsSync(out), false);
  });

  test('givenD1Verification_whenApproved_thenFourChecksAndNoScratchTableLeft', () => {
    const p = new Production();
    const before = p.count('sqlite_master');
    assert.equal(approve(p, 'waitlist-d1-verify.ts', [], 'verify on production').stdout.match(/"result":"PASS"/g)?.length, 4);
    assert.equal(p.count('sqlite_master'), before);
  });
});

describe('a change while the person types', () => {
  test('givenNewRecipientMeanwhile_whenSendApproved_thenNothingQueued', async () => {
    const p = await new Production().add(ANN);
    const result = p.run('waitlist-send.ts', ['--template', TEMPLATE, '--execute'], { typed: 'send 1 on production', env: { WAITLIST_MEANWHILE: await entrySql(p.keys, BOB), WAITLIST_AT: CHANGE_AT['waitlist-send.ts'] } });
    assert.equal(result.status, 1);
    assert.match(result.stdout, /the number of recipients changed meanwhile: nothing was queued/);
    assert.deepEqual([p.count('waitlist_entry'), p.count('email_outbox')], [2, 0]);
  });

  test('givenEntryChangedMeanwhile_whenErasureApproved_thenReportedAsNotErased', async () => {
    const p = await new Production().add(ANN);
    const result = p.run('waitlist-erase.ts', ['--execute'], { input: ANN, typed: 'erase 1 on production', env: { WAITLIST_MEANWHILE: 'UPDATE waitlist_entry SET manage_epoch = 5', WAITLIST_AT: CHANGE_AT['waitlist-erase.ts'] } });
    assert.equal(result.status, 1);
    assert.match(result.stdout, /\{"erased":0\}\n[^]*an entry of this address is still there: run the tool again/);
    assert.equal(p.count('waitlist_entry'), 1);
  });

  test('givenPersonErasedAndJoinedAgainMeanwhile_whenApproved_thenNotReportedAsDone', async () => {
    for (const [tool, phrase] of [['waitlist-erase.ts', 'erase 1 on production'], ['waitlist-revoke.ts', 'revoke 1 on production']] as const) {
      const p = await new Production().add(ANN);
      const again = await entrySql(p.keys, ANN);
      const result = p.run(tool, ['--execute'], { input: ANN, typed: phrase, env: { WAITLIST_MEANWHILE: `DELETE FROM waitlist_entry; ${again}`, WAITLIST_AT: CHANGE_AT[tool] } });
      assert.equal(result.status, 1, result.stdout);
      assert.match(result.stdout, /run the tool again/, tool);
      assert.equal(p.count('waitlist_entry'), 1);
    }
  });

  test('givenEntryGoneMeanwhile_whenRevocationApproved_thenNotASuccess', async () => {
    const p = await new Production().add(ANN);
    const result = p.run('waitlist-revoke.ts', ['--execute'], { input: ANN, typed: 'revoke 1 on production', env: { WAITLIST_MEANWHILE: 'DELETE FROM waitlist_entry', WAITLIST_AT: CHANGE_AT['waitlist-revoke.ts'] } });
    assert.equal(result.status, 1);
    assert.match(result.stdout, /\{"revoked":0\}\n.*run the tool again/);
  });

  test('givenMaintenanceStartedMeanwhile_whenChangeApproved_thenNothingChanged', async () => {
    for (const { tool, args, input, phrase } of WITHDRAWALS_AND_MAIL) {
      const p = await new Production().add(ANN);
      const before = snapshot(p);
      const result = p.run(tool, [...args(p), '--execute'], { typed: phrase, env: { WAITLIST_MAINTENANCE: 'off,on' }, ...(input === undefined ? {} : { input }) });
      assert.equal(result.status, 1, tool);
      assert.match(result.stdout, /in maintenance mode/, tool);
      assert.equal(snapshot(p), before, tool);
    }
  });

  test('givenWorkerReopenedMeanwhile_whenRestoreApproved_thenNothingApplied', async () => {
    const p = await new Production().add(ANN);
    const exported = p.file('export.json', JSON.stringify({ format: 'waitlist-restore-export/2', exportedAt: Date.now(), ledger: [], epochs: [], choices: [], sendCounters: [] }));
    const result = p.run('waitlist-restore.ts', ['apply', '--origin', PRODUCTION_ORIGIN, '--export', exported, '--point', new Date(Date.now() - 30_000).toISOString(), '--execute'],
      { typed: 'apply 0 ledger rows on production', env: { WAITLIST_MAINTENANCE: 'on,off' } });
    assert.equal(result.status, 1);
    assert.match(result.stdout, /not in maintenance mode/);
    assert.equal(p.count('restore_lock'), 0);
  });
});

describe('the restore on production', () => {
  const at = (ms: number) => new Date(Date.now() - ms).toISOString();

  test('givenDamagedEntry_whenExportedAndApplied_thenTheRestoreIsNotBlocked', async () => {
    const p = await new Production().add(ANN, BOB);
    p.db.exec("UPDATE waitlist_entry SET email_ciphertext = zeroblob(60) WHERE id = (SELECT min(id) FROM waitlist_entry)");
    const out = path.join(p.home, 'restore.json');
    const exported = p.run('waitlist-restore.ts', ['export', '--origin', PRODUCTION_ORIGIN, '--out', out, '--execute'], { typed: 'export 0 ledger rows on production' });
    assert.equal(exported.status, 0, exported.stdout);
    const applied = p.run('waitlist-restore.ts', ['apply', '--origin', PRODUCTION_ORIGIN, '--export', out, '--point', at(30_000), '--execute'], { typed: 'apply 0 ledger rows on production' });
    assert.equal(applied.status, 0, applied.stdout);
  });

  test('givenErasureAfterTheRestorePoint_whenExportedRestoredAndApplied_thenErasedAgain', async () => {
    // Given: an erasure after the point, exported; then Time Travel brings the entry back
    const p = await new Production().add(ANN, BOB);
    const entries = p.db.prepare('SELECT * FROM waitlist_entry ORDER BY id').all();
    assert.equal(p.run('waitlist-erase.ts', ['--execute'], { input: ANN, typed: 'erase 1 on production' }).status, 0);
    const out = path.join(p.home, 'restore.json');
    const exported = p.run('waitlist-restore.ts', ['export', '--origin', PRODUCTION_ORIGIN, '--out', out, '--execute'], { typed: 'export 1 ledger rows on production' });
    assert.equal(exported.status, 0, exported.stdout);
    assert.equal(statSync(out).mode & 0o777, 0o600);
    p.db.exec('DELETE FROM withdrawal_ledger; DELETE FROM waitlist_entry');
    for (const entry of entries) {
      const names = Object.keys(entry);
      p.db.prepare(`INSERT INTO waitlist_entry (${names.join(', ')}) VALUES (${names.map(() => '?').join(', ')})`).run(...(Object.values(entry)));
    }
    const apply = ['apply', '--origin', PRODUCTION_ORIGIN, '--export', out, '--point', at(30_000)];

    // When: first the dry run
    const dryRun = p.run('waitlist-restore.ts', apply);
    assert.match(dryRun.stdout, /^\{"dryRun":true,"ledgerRows":1,"epochs":0,"point":"/);
    assert.deepEqual([p.count('waitlist_entry'), p.count('restore_lock')], [2, 0]);
    const refusedApply = p.run('waitlist-restore.ts', [...apply, '--execute'], { typed: 'no' });
    assert.equal(refusedApply.status, 1);
    assert.deepEqual([p.count('waitlist_entry'), p.count('restore_lock')], [2, 0]);
    const applied = p.run('waitlist-restore.ts', [...apply, '--execute'], { typed: 'apply 1 ledger rows on production' });

    // Then
    assert.equal(applied.status, 0, applied.stdout);
    assert.match(applied.stdout, /"erased":1/);
    assert.deepEqual([p.count('waitlist_entry'), p.count('withdrawal_ledger'), p.count('restore_lock')], [1, 1, 0]);
  });

  test('givenOpenWorkerOrAnotherOriginOrPointOutsideTheWindow_whenRestoreRuns_thenRefused', async () => {
    const p = await new Production().add(ANN);
    const out = path.join(p.home, 'restore.json');
    refused(p.run('waitlist-restore.ts', ['export', '--origin', PRODUCTION_ORIGIN, '--out', out], { env: { WAITLIST_MAINTENANCE: 'off' } }), /not in maintenance mode/);
    refused(p.run('waitlist-restore.ts', ['export', '--origin', 'https://marketing-preview.example.workers.dev', '--out', out]), /not the site origin/);
    const exported = p.file('export.json', JSON.stringify({ format: 'waitlist-restore-export/2', exportedAt: Date.now(), ledger: [], epochs: [], choices: [], sendCounters: [] }));
    refused(p.run('waitlist-restore.ts', ['apply', '--origin', PRODUCTION_ORIGIN, '--export', exported, '--point', at(8 * 86_400_000)]), /outside the Time Travel window/);
  });
});
