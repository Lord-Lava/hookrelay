// The schema of a migrated database as text, for the snapshot check (MW.4 criterion 3): every table,
// index and trigger with its SQL, in name order, excluding SQLite's and D1's own bookkeeping.
// `node worker/test/schema.ts` prints it for a reviewed update of worker/schema.snapshot.sql.
import { SqliteD1 } from './d1-sqlite.ts';

export function dumpRows(rows: readonly { type: unknown; name: unknown; sql: unknown }[]): string {
  return rows
    .filter((row) => typeof row.sql === 'string' && !/^(?:sqlite_|_cf_|d1_)/.test(String(row.name)))
    .map((row) => ({ type: String(row.type), name: String(row.name), sql: String(row.sql).replace(/\s+/g, ' ').trim() }))
    .sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))
    .map((row) => `-- ${row.type} ${row.name}\n${row.sql};\n`)
    .join('\n');
}

export function dumpSchema(options: { preview?: boolean } = {}): string {
  const db = new SqliteD1();
  db.migrate({ preview: options.preview ?? false });
  return dumpRows(db.sqlite.prepare('SELECT type, name, sql FROM sqlite_master').all() as { type: unknown; name: unknown; sql: unknown }[]);
}

if (import.meta.main) process.stdout.write(dumpSchema());
