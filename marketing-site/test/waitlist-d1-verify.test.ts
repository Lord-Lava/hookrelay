// The D1 verification tool (MW.5 requirement 6; decision row 333's VERIFY items): it detects a
// multi-statement command that is not atomic and a changes() that does not report per write, works on
// its own scratch table only, and refuses a remote database other than the dedicated preview database
// before any wrangler call.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { describe, test } from 'node:test';
import { verifyD1 } from '../tools/waitlist-d1-verify.ts';
import { SITE, targetOf, ToolError, WranglerD1 } from '../tools/waitlist/lib.ts';

const ID = '0f1e2d3c-4b5a-4968-8776-655443322110';

/** A stand-in for `wrangler d1 execute --json --command`, over node:sqlite, atomic or statement by statement. */
function fakeWrangler(options: { atomic: boolean; changesBroken?: boolean }) {
  const sqlite = new DatabaseSync(':memory:');
  sqlite.exec('CREATE TABLE waitlist_entry (id TEXT PRIMARY KEY)');
  const commands: string[] = [];
  const runner = (args: string[]): string => {
    const sql = args[args.indexOf('--command') + 1]!;
    commands.push(sql);
    const statements = sql.split(';\n').map((statement) => statement.trim()).filter(Boolean);
    const results: unknown[] = [];
    if (options.atomic) sqlite.exec('BEGIN');
    try {
      for (const statement of statements) {
        if (/^\s*SELECT\s+changes\(\)/i.test(statement) && options.changesBroken) {
          results.push({ results: [{ changes: 0 }], success: true, meta: {} });
        } else if (/^\s*SELECT\b/i.test(statement)) {
          results.push({ results: sqlite.prepare(statement).all(), success: true, meta: {} });
        } else {
          sqlite.exec(statement);
          results.push({ results: [], success: true, meta: {} });
        }
      }
      if (options.atomic) sqlite.exec('COMMIT');
    } catch {
      if (options.atomic) sqlite.exec('ROLLBACK');
      throw new ToolError('wrangler d1 execute failed (exit 1)');
    }
    return JSON.stringify(results);
  };
  return { sqlite, commands, db: new WranglerD1({ config: '/cfg.json', database: 'waitlist-preview', remote: false, persistTo: '/state' }, runner) };
}

const failed = (results: { check: string; result: string }[]) => results.filter((result) => result.result === 'FAIL').map((result) => result.check);

describe('the D1 verification checks', () => {
  test('givenAtomicCommandsAndPerWriteChanges_whenVerified_thenEveryCheckPasses', async () => {
    // Given
    const fake = fakeWrangler({ atomic: true });

    // When
    const results = await verifyD1(fake.db);

    // Then
    assert.deepEqual(failed(results), []);
    assert.equal(results.length, 4);
    assert.equal(fake.sqlite.prepare("SELECT count(*) AS n FROM sqlite_master WHERE name = 'verify_probe'").get()!.n, 0, 'the scratch table is dropped');
    assert.ok(fake.commands.every((sql) => !/waitlist_entry/.test(sql)), 'no waitlist table is touched');
  });

  test('givenCommandsRunStatementByStatement_whenVerified_thenAtomicityFails', async () => {
    const results = await verifyD1(fakeWrangler({ atomic: false }).db);
    assert.ok(failed(results).includes('givenMultiStatementCommand_whenItsLastStatementFails_thenNoEarlierStatementIsApplied'), JSON.stringify(results));
  });

  test('givenChangesThatDoNotReportPerWrite_whenVerified_thenTheChangesChecksFail', async () => {
    const results = await verifyD1(fakeWrangler({ atomic: true, changesBroken: true }).db);
    assert.deepEqual(failed(results), ['givenWritesInOneCommand_whenChangesSelectedAfterEach_thenEachWritesRowCount', 'givenToolBatch_whenRun_thenMetaChangesPerStatement']);
  });
});

describe('the remote target (MW.5 requirement 6)', () => {
  const write = (config: unknown) => {
    const file = path.join(mkdtempSync(path.join(tmpdir(), 'd1-verify-')), 'wrangler.json');
    writeFileSync(file, JSON.stringify(config));
    return file;
  };
  const preview = { vars: { ENVIRONMENT: 'preview' }, d1_databases: [{ binding: 'DB', database_name: 'waitlist-preview', database_id: ID }] };

  test('givenRemoteTargetOtherThanThePreviewDatabase_whenVerifyOpens_thenRefused', () => {
    const open = (config: unknown, remote: boolean, persistTo: string | null, id: string | undefined) => targetOf({ config: write(config), remote, persistTo }, { MARKETING_PREVIEW_D1_DATABASE_ID: id }).target;
    assert.equal(open(preview, true, null, ID).remote, true);
    const production = { vars: { ENVIRONMENT: 'production' }, d1_databases: [{ binding: 'DB', database_name: 'waitlist', database_id: ID }] };
    assert.throws(() => open(production, true, null, ID), /only the preview database waitlist-preview/);
    assert.throws(() => open(preview, true, null, undefined), /MARKETING_PREVIEW_D1_DATABASE_ID/);
    assert.throws(() => open(preview, true, null, '00000000-0000-4000-8000-000000000001'), /not the preview database's/);
    assert.throws(() => open(preview, true, '/state', ID), /local database only/);
    // A local database needs no such check (the integration suite runs it on workerd's D1), but production's configuration is never used locally.
    assert.equal(open(preview, false, '/state', undefined).remote, false);
    assert.throws(() => open(production, false, '/state', undefined), /needs --environment production --remote/);
  });

  test('givenRemoteFlagWithTheLocalConfig_whenToolRuns_thenRefusedBeforeAnyWranglerCall', () => {
    const result = spawnSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-d1-verify.ts'), '--config', path.join(SITE, 'worker', 'wrangler.local.json'), '--remote'],
      { encoding: 'utf8', env: { ...process.env, MARKETING_PREVIEW_D1_DATABASE_ID: ID } });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /only the preview database waitlist-preview/);
    assert.equal(result.stdout, '');
  });
});
