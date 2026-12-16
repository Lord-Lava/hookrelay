// The cron triggers (plan 11.1): every minute, the outbox's due rows and expired leases; once a day,
// the retention cleanup. Under maintenance mode the cron does nothing (a restore is in progress).
import type { Deps } from './app.ts';
import type { Config, Env } from './config.ts';
import type { MailTransport } from './mail.ts';
import { dispatchDue } from './outbox.ts';
import type { ExecutionContext } from './platform.ts';

/** The daily cron expression of the wrangler configuration; every other trigger is the minute one. */
export const DAILY_CRON = '17 3 * * *';

export async function runScheduled(cron: string, config: Config, env: Env, deps: Deps, transport: MailTransport, _ctx: ExecutionContext): Promise<{ kind: string; values: Record<string, number> }> {
  if (config.maintenance) return { kind: 'maintenance', values: {} };
  // The daily retention cleanup arrives with src/retention.ts.
  if (cron === DAILY_CRON) return { kind: 'daily', values: {} };
  return { kind: 'dispatch', values: await dispatchDue({ db: env.DB, config, transport, now: deps.now }) };
}
