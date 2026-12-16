// The schema-version gate (MW-D25, SEC-21): the code refuses to change data in a database whose
// schema is below the lowest version it can run against. Mutating routes answer 503 and the cron does
// nothing until the migration has run.
import type { D1Database } from './platform.ts';
import { q } from './sql.ts';

/** The lowest schema version this code can run against. */
export const MIN_SCHEMA_VERSION = 1;

export async function schemaCurrent(db: D1Database): Promise<boolean> {
  try {
    const row = await q(db, 'SELECT version FROM schema_version WHERE id = 1').first<{ version: number }>();
    return row !== null && Number(row.version) >= MIN_SCHEMA_VERSION;
  } catch {
    return false;
  }
}
