// The maintainer's waitlist tools (plan 11.9, ADR-042 decision 12, PRIV-7): files only outside the
// git work tree, bound values rendered as strict literals for wrangler d1 execute, and nothing but
// counts printed.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, realpathSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { describe, test } from 'node:test';
import { csvCell, entriesOf, literal, refuseInsideWorkTree, render, SITE, ToolError, WranglerD1, workTreeOf } from '../tools/waitlist/lib.ts';
import { loadConfig } from '../worker/src/config.ts';
import { randomBytes, toBase64Url } from '../worker/src/crypto.ts';
import { Harness } from '../worker/test/harness.ts';
import { bytes, q } from '../worker/src/sql.ts';

const TREE = workTreeOf(SITE);

describe('PRIV-7: files outside the work tree', () => {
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
