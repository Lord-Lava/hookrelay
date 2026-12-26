// The restore procedure of ADR-042 decision 10 around a D1 Time Travel restore, under maintenance
// mode (runbook: docs/runbooks/marketing-waitlist-restore.md, MW.5):
//   export  writes the hash-only ledger and the epochs to a new file outside the work tree (step 1);
//   apply   after the maintainer has restored D1 to the restore point, re-applies the export and
//           runs steps 2 to 6 (src/restore.ts).
// Both refuse unless --origin is the configuration's site origin and the Worker there reports
// maintenance mode. `apply` refuses an export more than an hour old (one from an earlier maintenance
// window would miss later withdrawals), and a restore point earlier than the latest change of the
// address-hash version (EMAIL_HASH_KEY_SINCE) or of the Time Travel window (TIME_TRAVEL_WINDOW_SINCE,
// optional: ledger rows that expired under a shorter window are gone), or outside the window. Running
// `apply` twice with the same export changes nothing more. Prints counts only.
// A failed apply leaves the restore lock (migration 0002) and maintenance mode on (MW.5 requirement 7);
// running apply again with the same export completes it. `apply` refuses a database whose schema the
// restore rewound below this code's (a point before a migration): the migrations go first.
// Usage: node tools/waitlist-restore.ts export --keys FILE --origin URL --out FILE [--config …] [--remote] [--persist-to DIR]
//        node tools/waitlist-restore.ts apply  --keys FILE --origin URL --export FILE --point ISO-8601 [--config …] [--remote] [--persist-to DIR]
import { readFileSync, writeFileSync } from 'node:fs';
import { parseArgs } from 'node:util';
import { applyAfterRestore, checkRestorePoint, exportForRestore, parseExport } from '../worker/src/restore.ts';
import { q } from '../worker/src/sql.ts';
import { COMMON_OPTIONS, main, open, reconcileOrStayClosed, refuseInsideWorkTree, report, requireRunnableSchema, TOOL_USER_AGENT, ToolError } from './waitlist/lib.ts';

/** An export must come from the current maintenance window. */
const EXPORT_MAX_AGE_MS = 3_600_000;

async function maintenanceOf(origin: string): Promise<boolean> {
  let body: { maintenance?: unknown };
  try {
    body = (await (await fetch(new URL('/api/v1/health', origin), { redirect: 'error', signal: AbortSignal.timeout(10_000), headers: { 'User-Agent': TOOL_USER_AGENT } })).json()) as { maintenance?: unknown };
  } catch {
    throw new ToolError('the Worker at --origin did not answer its health check');
  }
  return body.maintenance === true;
}

async function requireMaintenance(origin: string): Promise<void> {
  if (!(await maintenanceOf(origin))) throw new ToolError('the Worker is not in maintenance mode: set MAINTENANCE_MODE first');
}

function instant(text: string | undefined, what: string): number {
  const value = text === undefined ? Number.NaN : Date.parse(text);
  if (!Number.isFinite(value) || !/Z$|[+-]\d\d:\d\d$/.test(text ?? '')) throw new ToolError(`${what} must be an ISO-8601 instant with a zone`);
  return value;
}

await main(async () => {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: { ...COMMON_OPTIONS, origin: { type: 'string' }, out: { type: 'string' }, export: { type: 'string' }, point: { type: 'string' } },
  });
  const command = positionals[0];
  if (values.keys === undefined || values.origin === undefined || (command !== 'export' && command !== 'apply')) {
    throw new ToolError('usage: waitlist-restore.ts export|apply --keys FILE --origin URL …');
  }
  const tool = await open({ config: values.config, keys: values.keys, remote: values.remote, persistTo: values['persist-to'] ?? null });
  let origin: string;
  try {
    origin = new URL(values.origin).origin;
  } catch {
    throw new ToolError('--origin must be a URL');
  }
  if (origin !== tool.config.siteOrigin) throw new ToolError('--origin is not the site origin of the configuration');
  await requireMaintenance(origin);
  const d1Now = async () => Number((await q(tool.db, "SELECT CAST(strftime('%s', 'now') AS INTEGER) * 1000 AS now").first<{ now: number }>())!.now);
  if (command === 'export') {
    if (values.out === undefined) throw new ToolError('--out FILE is required');
    const out = refuseInsideWorkTree(values.out, 'the restore export');
    const exported = await exportForRestore(tool.db, await d1Now());
    writeFileSync(out, `${JSON.stringify(exported)}\n`, { flag: 'wx', mode: 0o600 });
    report({ ledgerRows: exported.ledger.length, epochs: exported.epochs.length });
    return;
  }
  if (values.export === undefined) throw new ToolError('--export FILE is required');
  const exported = parseExport(JSON.parse(readFileSync(refuseInsideWorkTree(values.export, 'the restore export'), 'utf8')));
  const point = instant(values.point, '--point');
  const hashSince = instant(tool.vars.EMAIL_HASH_KEY_SINCE, 'EMAIL_HASH_KEY_SINCE (wrangler vars)');
  const windowSince = tool.vars.TIME_TRAVEL_WINDOW_SINCE === undefined ? 0 : instant(tool.vars.TIME_TRAVEL_WINDOW_SINCE, 'TIME_TRAVEL_WINDOW_SINCE (wrangler vars)');
  const now = await d1Now();
  checkRestorePoint(point, Math.max(hashSince, windowSince), now, tool.config.retention.timeTravelMs);
  if (exported.exportedAt < point) throw new ToolError('the export is older than the restore point');
  if (now - exported.exportedAt > EXPORT_MAX_AGE_MS) throw new ToolError('the export is more than an hour old: export again in this maintenance window');
  await requireRunnableSchema(tool.db);
  const counts = await reconcileOrStayClosed(() => applyAfterRestore(tool.db, tool.config, exported, point, now));
  const { cleanup, ...rest } = counts;
  report({ ...rest, ...Object.fromEntries(Object.entries(cleanup).map(([table, n]) => [`cleanup_${table}`, n])) });
  // The tool never re-opens the Worker: the maintainer clears MAINTENANCE_MODE after the post-deploy check.
  // The health tells the truth about what the lock's removal left: maintenance can also have come from the
  // restore lock alone (a MAINTENANCE_MODE cleared after a failed apply), and then the Worker is open now.
  const stillClosed = await maintenanceOf(origin).catch(() => false);
  console.error(stillClosed
    ? 'waitlist-restore.ts: reconciliation complete; the Worker stays in maintenance (MAINTENANCE_MODE) until you clear it after the post-deploy check'
    : 'waitlist-restore.ts: reconciliation complete; the Worker is OPEN now (MAINTENANCE_MODE was off): run the post-deploy check at once, or set MAINTENANCE_MODE=on');
});
