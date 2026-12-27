// The two D1 VERIFY items the maintainer's tools and the restore depend on (decision row 333; MW.4
// maintainer notes, "D1 remote"), to run against a remote database before any other remote use of the
// tools on it (which databases: tools/waitlist/lib.ts):
//   1. atomicity: one multi-statement `wrangler d1 execute --command` whose last statement fails leaves
//      none of its earlier statements applied (the tools send each batch as one such command);
//   2. changes(): `SELECT changes()` after each write in one command reports that write's row count, in
//      the raw command and through the tools' own batch transport (tools/waitlist/lib.ts WranglerD1).
// It works on a scratch table, verify_probe, that it creates and always drops; it never reads or writes a
// waitlist table, needs no key ring and prints one JSON line per check (PASS or FAIL), nothing else.
// On production: --environment production --remote, first without and then with --execute (./waitlist/approval.ts).
// Usage: node tools/waitlist-d1-verify.ts --config FILE [--environment NAME --remote] [--execute] [--persist-to DIR]
//   --remote needs the database's id in the shell, equal to the configuration's (tools/waitlist/lib.ts).
import { parseArgs } from 'node:util';
import { approved, CHANGE_OPTIONS } from './waitlist/approval.ts';
import { confirmDatabase, main, targetOf, ToolError, WranglerD1 } from './waitlist/lib.ts';

export interface VerifyResult { check: string; result: 'PASS' | 'FAIL'; detail?: string }

const PROBE = 'verify_probe';

/** Runs both checks on `db` and drops the scratch table whatever happens. */
export async function verifyD1(db: WranglerD1): Promise<VerifyResult[]> {
  const results: VerifyResult[] = [];
  const check = (name: string, ok: boolean, detail?: string) => results.push({ check: name, result: ok ? 'PASS' : 'FAIL', ...(ok || detail === undefined ? {} : { detail }) });
  const count = () => Number((db.execute(`SELECT count(*) AS n FROM ${PROBE}`)[0]?.results[0] as { n?: unknown } | undefined)?.n ?? Number.NaN);
  db.execute(`DROP TABLE IF EXISTS ${PROBE};\nCREATE TABLE ${PROBE} (id INTEGER PRIMARY KEY, v INTEGER NOT NULL) STRICT`);
  try {
    // 1. Atomicity: the second INSERT violates the primary key, so the command fails as a whole or not.
    let failed = false;
    try {
      db.execute(`INSERT INTO ${PROBE} (id, v) VALUES (1, 1);\nINSERT INTO ${PROBE} (id, v) VALUES (2, 2);\nINSERT INTO ${PROBE} (id, v) VALUES (1, 3)`);
    } catch {
      failed = true;
    }
    const left = count();
    check('givenMultiStatementCommand_whenItsLastStatementFails_thenTheCommandFails', failed);
    check('givenMultiStatementCommand_whenItsLastStatementFails_thenNoEarlierStatementIsApplied', left === 0, `rows left: ${left}`);
    db.execute(`DELETE FROM ${PROBE}`);

    // 2. changes() in one raw command, after each write
    const raw = db.execute(`INSERT INTO ${PROBE} (id, v) VALUES (1, 0), (2, 0), (3, 0);\nSELECT changes() AS changes;\n`
      + `UPDATE ${PROBE} SET v = 1 WHERE id <= 2;\nSELECT changes() AS changes;\nDELETE FROM ${PROBE} WHERE id = 99;\nSELECT changes() AS changes`);
    const reported = [1, 3, 5].map((index) => Number((raw[index]?.results[0] as { changes?: unknown } | undefined)?.changes ?? Number.NaN));
    check('givenWritesInOneCommand_whenChangesSelectedAfterEach_thenEachWritesRowCount', raw.length === 6 && reported.join(',') === '3,2,0',
      `results: ${raw.length}; reported: ${reported.join(',')}`);

    // 2b. the same through the tools' batch transport (one command, SELECT changes() appended per write)
    const batch = await db.batch([
      db.prepare(`UPDATE ${PROBE} SET v = 2 WHERE id = ?1`).bind(3),
      db.prepare(`DELETE FROM ${PROBE} WHERE id <= ?1`).bind(2),
      db.prepare(`SELECT count(*) AS n FROM ${PROBE}`),
    ]);
    const changes = batch.map((result) => result.meta.changes);
    const remaining = Number((batch[2]?.results[0] as { n?: unknown } | undefined)?.n ?? Number.NaN);
    check('givenToolBatch_whenRun_thenMetaChangesPerStatement', changes.join(',') === '1,2,0' && remaining === 1, `changes: ${changes.join(',')}; rows: ${remaining}`);
  } finally {
    db.execute(`DROP TABLE IF EXISTS ${PROBE}`);
  }
  return results;
}

if (import.meta.main) {
  await main(async () => {
    const { keys: _keys, ...options } = CHANGE_OPTIONS;
    const { values } = parseArgs({ options: { ...options, config: { type: 'string' } } });
    if (values.config === undefined) throw new ToolError('--config FILE is required');
    const { target, wrangler } = targetOf({ config: values.config, environment: values.environment, remote: values.remote, persistTo: values['persist-to'] ?? null });
    const db = new WranglerD1(target);
    confirmDatabase(db, wrangler);
    if (!approved(values, 'verify', { scratchTable: PROBE })) return;
    const results = await verifyD1(db);
    for (const result of results) console.log(JSON.stringify(result));
    if (results.some((result) => result.result === 'FAIL')) {
      throw new ToolError('a D1 assumption of the tools does not hold: do not use the tools remotely; record the result and stop');
    }
  });
}
