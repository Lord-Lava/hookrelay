// Retention (MW-Q15, decided 2026-12-16; plan 11.9; PRIV-2). Every period is a configured var
// (src/config.ts). Write paths compute each row's end (purge_after, expires_at) when they write it,
// and sending or opening a mail never moves it; the daily cron deletes what has ended. Each statement
// deletes by a boundary at or before `now`, so a second run deletes nothing more (idempotent).
import type { Config } from './config.ts';
import type { D1Database } from './platform.ts';
import { q } from './sql.ts';
import { addMonths, dayOf } from './time.ts';

export interface CleanupCounts {
  [table: string]: number;
}

/** The daily cleanup. `captureSink` is true on local and preview databases (MW-D23). */
export async function retentionCleanup(db: D1Database, config: Config, now: number): Promise<CleanupCounts> {
  const { retention } = config;
  const statements: [string, string, Record<string, number | string>][] = [
    // First, a longer ledger period (the Time Travel window grew) reaches the rows already written.
    ['ledger_extended', LEDGER_EXTEND, { lperiod: retention.ledgerWithdrawalMs }],
    // Entries whose period has ended, with every child (consent events, tokens, answers, outbox rows).
    ['waitlist_entry', 'DELETE FROM waitlist_entry WHERE purge_after <= :now', { now }],
    ['confirmation_token', 'DELETE FROM confirmation_token WHERE expires_at <= :now', { now }],
    ['follow_up_token', 'DELETE FROM follow_up_token WHERE expires_at <= :now', { now }],
    // Outbox parameters are wiped at the terminal state (a CHECK constraint); the metadata goes after 30 days.
    ['email_outbox', 'DELETE FROM email_outbox WHERE completed_at IS NOT NULL AND completed_at <= :cutoff', { cutoff: now - retention.outboxMetadataMs }],
    ['idempotency_record', 'DELETE FROM idempotency_record WHERE expires_at <= :now', { now }],
    ['rate_counter', 'DELETE FROM rate_counter WHERE expires_at <= :now', { now }],
    ['withdrawal_ledger', 'DELETE FROM withdrawal_ledger WHERE expires_at <= :now', { now }],
    ['funnel_daily', 'DELETE FROM funnel_daily WHERE day < :cutoff', { cutoff: dayOf(addMonths(now, -retention.funnelMonths)) }],
  ];
  if (config.environment !== 'production') {
    statements.push(['captured_mail', 'DELETE FROM captured_mail WHERE captured_at <= :cutoff', { cutoff: now - retention.capturedMailMs }]);
  }
  const results = await db.batch(statements.map(([, text, params]) => q(db, text, params)));
  return Object.fromEntries(statements.map(([table], index) => [table, results[index]!.meta.changes]));
}

/** The preview's daily purge (MW-D23, SEC-18): every row of test data goes, the schema stays. */
export async function previewPurge(db: D1Database): Promise<CleanupCounts> {
  const tables = ['waitlist_entry', 'withdrawal_ledger', 'idempotency_record', 'rate_counter', 'funnel_daily', 'captured_mail'];
  const results = await db.batch(tables.map((table) => q(db, `DELETE FROM ${table}`)));
  return Object.fromEntries(tables.map((table, index) => [table, results[index]!.meta.changes]));
}

/**
 * When the D1 Time Travel window grows (Workers Free to Paid, 7 to 30 days), every existing `erased`
 * and `unsubscribed` row gets the longer period too (ADR-042 decision 10): its expiry becomes its
 * withdrawal time plus the configured period, never earlier than before. The daily cleanup runs it
 * first, so raising RETENTION_LEDGER_WITHDRAWAL_DAYS with TIME_TRAVEL_WINDOW_DAYS needs no other step;
 * withdrawals whose rows had already expired cannot be recovered, which is why the restore tool also
 * refuses a restore point before TIME_TRAVEL_WINDOW_SINCE.
 */
const LEDGER_EXTEND = `UPDATE withdrawal_ledger SET expires_at = recorded_at + :lperiod
  WHERE kind IN ('erased', 'unsubscribed') AND expires_at < recorded_at + :lperiod`;

export async function extendLedgerExpiry(db: D1Database, periodMs: number): Promise<number> {
  return (await q(db, LEDGER_EXTEND, { lperiod: periodMs }).run()).meta.changes;
}
