// Counts only (plan 11.9): entries by state, mail by state, ledger rows by kind, the funnel of the
// last 30 days. It changes nothing, so production needs no approval, only --environment production --remote.
// Usage: node tools/waitlist-status.ts --keys FILE [--config worker/wrangler.local.json] [--environment NAME --remote] [--persist-to DIR]
import { parseArgs } from 'node:util';
import { q } from '../worker/src/sql.ts';
import { COMMON_OPTIONS, main, open, optionsOf, report, unreadableEntries } from './waitlist/lib.ts';
import { dayOf } from '../worker/src/time.ts';

await main(async () => {
  const { values } = parseArgs({ options: COMMON_OPTIONS });
  const tool = await open(optionsOf(values));
  const counts: Record<string, number> = {};
  const groups: [string, string][] = [
    ['entry', 'SELECT status AS k, count(*) AS n FROM waitlist_entry GROUP BY status'],
    ['suppressed', 'SELECT \'all\' AS k, count(*) AS n FROM waitlist_entry WHERE suppressed = 1'],
    ['outbox', 'SELECT kind || \'_\' || status AS k, count(*) AS n FROM email_outbox GROUP BY kind, status'],
    ['ledger', 'SELECT kind AS k, count(*) AS n FROM withdrawal_ledger GROUP BY kind'],
  ];
  for (const [group, sql] of groups) {
    for (const row of (await q(tool.db, sql).all<{ k: string; n: number }>()).results) counts[`${group}_${row.k}`] = Number(row.n);
  }
  const since = dayOf(Date.now() - 30 * 86_400_000);
  for (const row of (await q(tool.db, 'SELECT step AS k, sum(count) AS n FROM funnel_daily WHERE day >= :since GROUP BY step', { since }).all<{ k: string; n: number }>()).results) {
    counts[`funnel30d_${row.k}`] = Number(row.n);
  }
  // The counts need no key, so wrong keys are said and not refused.
  const { unreadable } = await unreadableEntries(tool);
  if (unreadable > 0) counts.entries_unreadable = unreadable;
  report(counts);
});
