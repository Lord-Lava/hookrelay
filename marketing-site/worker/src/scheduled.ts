// The cron triggers (plan 11.1): every minute, the outbox's due rows and expired leases; once a day,
// the retention cleanup. Under maintenance mode or the restore lock (a restore is in progress), or with
// a schema this code cannot run against, the cron does nothing. Once the waitlist's data is deleted for good
// (src/end.ts), only the daily cleanup still looks at the database.
import type { Deps } from './app.ts';
import type { Config, Env } from './config.ts';
import { reached } from './end.ts';
import type { MailTransport } from './mail.ts';
import { dispatchDue } from './outbox.ts';
import { previewPurge, retentionCleanup } from './retention.ts';
import { schemaState } from './schema-gate.ts';
import type { ExecutionContext } from './platform.ts';

/** The daily cron expression of the wrangler configuration; every other trigger is the minute one. */
export const DAILY_CRON = '17 3 * * *';

export async function runScheduled(cron: string, config: Config, env: Env, deps: Deps, transport: MailTransport, _ctx: ExecutionContext, scheduledTime: number): Promise<{ kind: string; values: Record<string, number> }> {
  if (config.maintenance) return { kind: 'maintenance', values: {} };
  if (cron !== DAILY_CRON && reached(config, 'storageEnds', deps.now())) return { kind: 'ended', values: {} };
  // Below the schema minimum neither job runs (MW-D25): the code may not match the tables.
  // A restore reconciliation in progress (the lock of migration 0002) is maintenance too.
  const schema = await schemaState(env.DB);
  if (schema.restoreLocked) return { kind: 'maintenance', values: {} };
  if (!schema.current) return { kind: 'schema', values: {} };
  if (cron === DAILY_CRON) {
    // The preview holds test data only and is emptied every day (MW-D23); everywhere the retention
    // periods are enforced.
    const purged = config.environment === 'preview' ? await previewPurge(env.DB) : {};
    // Two clocks, the Worker's and that of Cloudflare's scheduler: the final deletion needs both to have come so far.
    const cleaned = await retentionCleanup(env.DB, config, deps.now(), Number(scheduledTime));
    return { kind: 'daily', values: { ...Object.fromEntries(Object.entries(purged).map(([table, n]) => [`purged_${table}`, n])), ...cleaned } };
  }
  return { kind: 'dispatch', values: await dispatchDue({ db: env.DB, config, transport, now: deps.now }) };
}
