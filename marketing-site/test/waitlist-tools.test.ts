// The maintainer's waitlist tools (plan 11.9, ADR-042 decision 12, PRIV-7): files only outside the
// git work tree, bound values rendered as strict literals for wrangler d1 execute, and nothing but
// counts printed.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs, { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, symlinkSync, writeFileSync } from 'node:fs';
import { syncBuiltinESMExports } from 'node:module';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { csvCell, entriesOf, literal, open, reconcileOrStayClosed, refuseInsideWorkTree, remoteTargetProblem, render, requireRunnableSchema, SITE, ToolError, WranglerD1, workTreeOf, writePrivate } from '../tools/waitlist/lib.ts';
import { SqliteD1 } from '../worker/test/d1-sqlite.ts';
import { loadConfig } from '../worker/src/config.ts';
import { randomBytes, toBase64Url } from '../worker/src/crypto.ts';
import { Harness } from '../worker/test/harness.ts';
import { bytes, q } from '../worker/src/sql.ts';

const TREE = workTreeOf(SITE);

describe('PRIV-7: files outside the work tree', () => {
  test('givenKeyPathThatIsMissingOrADirectory_whenAToolOpens_thenRefusedBeforeTheConfigurationIsRead', async () => {
    const work = mkdtempSync(path.join(tmpdir(), 'waitlist-keys-'));
    mkdirSync(path.join(work, 'directory'));
    for (const name of ['missing.json', 'directory']) {
      await assert.rejects(open({ config: path.join(work, 'no-config.json'), keys: path.join(work, name), remote: false, persistTo: null }),
        (error) => error instanceof ToolError && /not a regular file/.test(error.message), name);
    }
  });

  test('givenExportPathInsideWorkTree_whenExporting_thenRefused', () => {
    assert.notEqual(TREE, null);
    const inside = path.join(SITE, 'build', 'leads.csv');
    assert.throws(() => refuseInsideWorkTree(inside, 'the export'), ToolError);
    const result = spawnSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-export.ts'), '--keys', path.join(tmpdir(), 'none.json'), '--out', inside], { encoding: 'utf8' });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /must be outside the git work tree/);
    assert.equal(result.stdout, '');
    assert.equal(existsSync(inside), false);
  });

  test('givenSymlinkIntoWorkTree_whenExporting_thenRefused', () => {
    const outside = mkdtempSync(path.join(tmpdir(), 'waitlist-tools-'));
    const link = path.join(outside, 'into-tree');
    symlinkSync(SITE, link);
    assert.throws(() => refuseInsideWorkTree(path.join(link, 'leads.csv'), 'the export'), ToolError);
    assert.equal(refuseInsideWorkTree(path.join(outside, 'leads.csv'), 'the export'), path.join(realpathSync(outside), 'leads.csv'));
  });

  test('givenKeyFileInsideWorkTree_whenToolOpens_thenRefused', () => {
    const result = spawnSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-status.ts'), '--keys', path.join(SITE, 'package.json')], { encoding: 'utf8' });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /the key file must be outside the git work tree/);
  });

  test('givenAddressTool_whenAddressGivenAsArgument_thenNotAccepted', () => {
    // The address is read from standard input only, so it never lands in argv or shell history.
    const result = spawnSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-erase.ts'), '--keys', path.join(tmpdir(), 'none.json'), 'person@mail.example'], { encoding: 'utf8', input: '' });
    assert.equal(result.status, 1);
    assert.ok(!result.stderr.includes('person@mail.example'));
  });
});

describe('literals for wrangler d1 execute', () => {
  test('givenBoundValues_whenRendered_thenStrictLiterals', () => {
    assert.equal(literal(null), 'NULL');
    assert.equal(literal(42), '42');
    assert.equal(literal(new Uint8Array([0, 15, 255])), "X'000fff'");
    assert.equal(literal("it's"), "'it''s'");
    for (const bad of [1.5, Number.NaN, 2 ** 60, 'line\nbreak', 'é', true, undefined, {}]) assert.throws(() => literal(bad), ToolError, String(bad));
    assert.equal(render('SELECT ?1, ?2, ?1', ['a', 2]), "SELECT 'a', 2, 'a'");
    assert.throws(() => render('SELECT ?3', [1]), ToolError);
  });

  test('givenBatch_whenRunThroughWrangler_thenOneCommandAndNoValueInErrors', async () => {
    const calls: string[][] = [];
    const db = new WranglerD1({ config: '/cfg.json', database: 'waitlist-local', remote: false, persistTo: '/state' }, (args) => {
      calls.push(args);
      return 'warning text\n[{"results":[],"success":true,"meta":{"duration":0}},{"results":[{"changes":1}],"success":true,"meta":{}},{"results":[{"n":2}],"success":true,"meta":{"duration":0}}]';
    });
    const results = await db.batch([q(db, 'DELETE FROM t WHERE k = :k', { k: new Uint8Array([1]) }), q(db, 'SELECT count(*) AS n FROM t')]);
    assert.equal(results[0]!.meta.changes, 1);
    assert.deepEqual(results[1]!.results, [{ n: 2 }]);
    assert.equal(calls.length, 1);
    assert.deepEqual(calls[0]!.slice(0, 8), ['d1', 'execute', 'waitlist-local', '--config', '/cfg.json', '--json', '--local', '--persist-to']);
    assert.equal(calls[0]!.at(-1), "DELETE FROM t WHERE k = X'01';\nSELECT changes() AS changes;\nSELECT count(*) AS n FROM t");
    await assert.rejects(db.batch([q(db, 'SELECT 1')]), ToolError, 'a result count that differs from the statements is refused');
  });
  test('givenBlobAsWranglerText_whenRead_thenBytesAndNothingElseAccepted', () => {
    assert.deepEqual(bytes('[0, 255, 7]'), new Uint8Array([0, 255, 7]));
    assert.deepEqual(bytes('[]'), new Uint8Array([]));
    for (const text of ['[256]', '[1,-2]', 'abc', '[1.5]', '[0, 1] ']) assert.throws(() => bytes(text), /not a BLOB value/, text);
  });
});

describe('key rotation', () => {
  test('givenEntryHashedUnderOlderKeyVersion_whenToolLooksTheAddressUp_thenFound', async () => {
    const h = new Harness();
    await h.submit('rotated@mail.example');
    // The hash key rotates to dev-2 without a re-key: the entry stays under dev-1.
    const ring = JSON.parse(String(h.env.EMAIL_HASH_KEYS)) as Record<string, string>;
    const config = await loadConfig({ ...h.env, EMAIL_HASH_KEYS: JSON.stringify({ ...ring, 'dev-2': toBase64Url(randomBytes(32)) }), EMAIL_HASH_KEY_ID: 'dev-2' } as never);
    const tool = { db: h.db, config, vars: {}, target: { config: '', database: '', remote: false, persistTo: null } };
    const found = await entriesOf(tool, 'rotated@mail.example', 'id, email_hash_version');
    assert.equal(found.length, 1);
    assert.equal(Number(found[0]!.email_hash_version), 1);
    assert.deepEqual(await entriesOf(tool, 'other@mail.example', 'id'), []);
  });
});

describe('the export file', () => {
  test('givenDiskThatFillsWhileWriting_whenAPrivateFileIsWritten_thenNoPartIsLeftAndAnEarlierFileStays', (t) => {
    const outside = mkdtempSync(path.join(tmpdir(), 'waitlist-tools-'));
    const write = fs.writeFileSync;
    t.mock.method(fs, 'writeFileSync', (file: number | string, content: string, options: object) => {
      write(file, content.slice(0, 3), options);
      throw Object.assign(new Error('no space'), { code: 'ENOSPC' });
    });
    syncBuiltinESMExports();
    try {
      const file = path.join(outside, 'leads.csv');
      assert.throws(() => writePrivate(file, 'addresses', 'the export'), /the export could not be written/);
      assert.equal(existsSync(file), false);
      const earlier = path.join(outside, 'earlier.csv');
      write(earlier, 'earlier');
      assert.throws(() => writePrivate(earlier, 'addresses', 'the export'), /the export could not be written/);
      assert.equal(readFileSync(earlier, 'utf8'), 'earlier');
    } finally {
      t.mock.restoreAll();
      syncBuiltinESMExports();
    }
  });

  test('givenFormulaLikeCell_whenWrittenToCsv_thenNeutralisedAndQuoted', () => {
    assert.equal(csvCell('=cmd@mail.example'), `"'=cmd@mail.example"`);
    assert.equal(csvCell('+1@mail.example'), `"'+1@mail.example"`);
    assert.equal(csvCell('a"b'), '"a""b"');
    assert.equal(csvCell(null), '""');
    assert.equal(csvCell(1), '"1"');
  });

  test('givenOutputFile_whenItExists_thenNotOverwritten', () => {
    const outside = mkdtempSync(path.join(tmpdir(), 'waitlist-tools-'));
    const file = path.join(outside, 'leads.csv');
    writeFileSync(file, 'earlier');
    assert.throws(() => writeFileSync(file, 'later', { flag: 'wx' }));
  });
});

// ==================== MW.5 REQUIREMENT 6: REMOTE D1 ONLY ON waitlist-preview ====================

describe('remote D1 scope (MW.5 requirement 6)', () => {
  const ID = '0f1e2d3c-4b5a-4968-8776-655443322110';
  const config = (name: string, id: string, environment = 'preview') => ({ vars: { ENVIRONMENT: environment }, d1_databases: [{ binding: 'DB', database_name: name, database_id: id }] });

  const shell = (id: string | undefined) => ({ MARKETING_PREVIEW_D1_DATABASE_ID: id });

  test('givenRemoteTargetOtherThanThePreviewDatabase_whenToolOpens_thenRefused', () => {
    assert.equal(remoteTargetProblem(config('waitlist-preview', ID), shell(ID)), null);
    assert.match(String(remoteTargetProblem(config('waitlist', ID), shell(ID))), /only the preview database waitlist-preview/);
    assert.match(String(remoteTargetProblem(config('waitlist-preview', ID, 'production'), shell(ID))), /ENVIRONMENT=preview/);
    assert.match(String(remoteTargetProblem(config('waitlist-preview', ID), shell(undefined))), /MARKETING_PREVIEW_D1_DATABASE_ID/);
    assert.match(String(remoteTargetProblem(config('waitlist-preview', ID), shell('not-a-uuid'))), /MARKETING_PREVIEW_D1_DATABASE_ID/);
    assert.match(String(remoteTargetProblem(config('waitlist-preview', ID), shell('00000000-0000-4000-8000-000000000001'))), /database id is not the preview database's/);
    assert.match(String(remoteTargetProblem({ ...config('waitlist-preview', ID), d1_databases: [...config('waitlist-preview', ID).d1_databases, { binding: 'DB2', database_name: 'waitlist-preview', database_id: ID }] }, shell(ID))), /exactly one D1 database/);
  });

  test('givenRemoteFlagWithTheLocalConfig_whenToolRuns_thenRefusedBeforeAnyWranglerCall', () => {
    const keys = path.join(mkdtempSync(path.join(tmpdir(), 'waitlist-remote-')), 'keys.json');
    writeFileSync(keys, '{}', { mode: 0o600 });
    const result = spawnSync(process.execPath, [path.join(SITE, 'tools', 'waitlist-status.ts'), '--keys', keys, '--remote'], { encoding: 'utf8', env: { ...process.env, MARKETING_PREVIEW_D1_DATABASE_ID: ID } });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /only the preview database waitlist-preview/);
    assert.equal(result.stdout, '');
  });
});

// ==================== MW.5 REQUIREMENT 7: A FAILED RECONCILIATION SAYS MAINTENANCE STAYS ON ====================

describe('restore tool failure (MW.5 requirement 7)', () => {
  test('givenFailedReconciliation_whenToolReports_thenMaintenanceStaysOnAndNoSecretCommandRuns', async () => {
    const calls: string[][] = [];
    const failing = async () => {
      calls.push(['apply']);
      throw new Error('simulated D1 failure with a value 0123456789abcdef');
    };
    await assert.rejects(reconcileOrStayClosed(failing), (error: unknown) => error instanceof ToolError
      && /maintenance mode stays ON/.test(error.message) && /run apply again with the same export/.test(error.message)
      && !error.message.includes('0123456789abcdef'));
    assert.deepEqual(calls, [['apply']]);
    assert.deepEqual(await reconcileOrStayClosed(async () => ({ erased: 1 })), { erased: 1 });
  });

  test('givenRestorePointBeforeAMigration_whenApplyStarts_thenRefusedBeforeAnyChange', async () => {
    // Given: Time Travel rewound the schema to the first migration (no min_code_level, no restore lock)
    const rewound = new SqliteD1();
    rewound.sqlite.exec('CREATE TABLE schema_version (id INTEGER PRIMARY KEY CHECK (id = 1), version INTEGER NOT NULL) STRICT; INSERT INTO schema_version VALUES (1, 1)');

    // Then
    await assert.rejects(requireRunnableSchema(rewound), (error: unknown) => error instanceof ToolError && /maintenance mode stays ON; apply worker\/migrations\//.test(error.message));
    const current = new SqliteD1();
    current.migrate({ preview: true });
    await requireRunnableSchema(current);
  });
});
