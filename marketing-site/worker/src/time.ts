// Time arithmetic of the waitlist, all in UTC epoch milliseconds: counter windows, funnel days,
// calendar-month retention periods, and the rolling send-budget windows (plan 11.5 step 9).
import type { Config } from './config.ts';
import { DAY, HOUR } from './config.ts';
import type { Params } from './sql.ts';
import { globalBucket } from './subjects.ts';

export const hourStart = (now: number): number => Math.floor(now / HOUR) * HOUR;
export const dayStart = (now: number): number => Math.floor(now / DAY) * DAY;
export const dayOf = (now: number): string => new Date(now).toISOString().slice(0, 10);

/** `months` calendar months after `instant` (UTC), clamped to the last day of a shorter month. */
export function addMonths(instant: number, months: number): number {
  const date = new Date(instant);
  const target = new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + months, 1));
  const lastDay = new Date(Date.UTC(target.getUTCFullYear(), target.getUTCMonth() + 1, 0)).getUTCDate();
  target.setUTCDate(Math.min(date.getUTCDate(), lastDay));
  target.setUTCHours(date.getUTCHours(), date.getUTCMinutes(), date.getUTCSeconds(), date.getUTCMilliseconds());
  return target.getTime();
}

/**
 * The sends counted in the rolling windows: the 24 newest hour buckets and the 31 newest day buckets,
 * the current ones included. A bucket that started inside the window's first hour (or day) counts
 * whole, which errs on the strict side.
 */
export function sentSql(scope: 'global_send_hour' | 'global_send_day', bucket: string, from: string): string {
  return `(SELECT coalesce(sum(count), 0) FROM rate_counter WHERE scope = '${scope}' AND bucket = ${bucket} AND window_start >= ${from})`;
}

/**
 * 1 when the breaker is open as the 202 reports it (`mailDelayed`): the send budget was already spent
 * by the sends of the complete hours (days) before the current one. Sends of the current hour never
 * move it, so a submission cannot flip the flag that the submitter's next answer reads, which would
 * tell whether the address it submitted got a mail (an address-state oracle; security review). The
 * flag therefore lags the breaker by up to an hour; the outbox itself counts every send at once.
 */
export function sendBudgetSql(bucket: string): string {
  const spent = (scope: string, from: string, to: string) =>
    `(SELECT coalesce(sum(count), 0) FROM rate_counter WHERE scope = '${scope}' AND bucket = ${bucket} AND window_start >= ${from} AND window_start < ${to})`;
  return `(CASE WHEN ${spent('global_send_hour', ':f24', ':fh')} >= :send24 OR ${spent('global_send_day', ':f31', ':fd')} >= :send31 THEN 1 ELSE 0 END)`;
}

export async function budgetParams(config: Config, now: number): Promise<Params> {
  return {
    sendb: await globalBucket(config),
    g24: hourStart(now) - 23 * HOUR,
    g31: dayStart(now) - 30 * DAY,
    f24: hourStart(now) - 24 * HOUR,
    fh: hourStart(now),
    f31: dayStart(now) - 31 * DAY,
    fd: dayStart(now),
    send24: config.budgets.send24h,
    send31: config.budgets.send31d,
  };
}
