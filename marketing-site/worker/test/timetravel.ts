// A stand-in for D1 Time Travel in the unit tests: a copy of every row of every table at a point, and
// a restore that rewinds the same database in place to that copy (as Time Travel does, VERIFY on D1 in MW.5).
import type { SqliteD1 } from './d1-sqlite.ts';

const ORDER = ['schema_version', 'waitlist_entry', 'consent_event', 'confirmation_token', 'follow_up_token', 'follow_up_answer', 'email_outbox',
  'idempotency_record', 'rate_counter', 'withdrawal_ledger', 'funnel_daily', 'captured_mail'];

export type Snapshot = Record<string, Record<string, unknown>[]>;

export function snapshot(db: SqliteD1): Snapshot {
  return Object.fromEntries(ORDER.map((table) => [table, db.rows(table).map((row) => ({ ...row }))]));
}

export function rewind(db: SqliteD1, copy: Snapshot): void {
  db.sqlite.exec('PRAGMA foreign_keys = OFF');
  for (const table of [...ORDER].reverse()) db.sqlite.exec(`DELETE FROM ${table}`);
  for (const table of ORDER) {
    for (const row of copy[table]!) {
      const columns = Object.keys(row);
      db.sqlite.prepare(`INSERT INTO ${table} (${columns.join(', ')}) VALUES (${columns.map(() => '?').join(', ')})`)
        .run(...(columns.map((column) => row[column]) as (string | number | Uint8Array | null)[]));
    }
  }
  db.sqlite.exec('PRAGMA foreign_keys = ON');
}
