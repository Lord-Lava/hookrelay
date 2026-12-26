// The schema gate (MW-D25, SEC-21) and the restore lock (migration 0002). The code refuses to change
// data in a database whose schema it cannot run against: below the lowest version it needs, or
// contracted past it (a contract migration raises min_code_level above this code's level). Expand
// migrations keep min_code_level, so the code of an earlier level, the target of a rollback, keeps
// running. While the restore tool's reconciliation holds the lock, the Worker is closed as under
// maintenance mode. Mutating routes answer 503 and the cron does nothing in either case.
import type { D1Database } from './platform.ts';
import { q } from './sql.ts';

/** The lowest schema version this code can run against (it reads min_code_level and restore_lock of 0002). */
export const MIN_SCHEMA_VERSION = 2;
/** The schema level this code is written for: the version its newest migration sets. */
export const CODE_SCHEMA_LEVEL = 2;

export interface SchemaState {
  /** The schema is at least MIN_SCHEMA_VERSION and has not been contracted past CODE_SCHEMA_LEVEL. */
  current: boolean;
  /** A restore reconciliation has started and not finished. */
  restoreLocked: boolean;
}

export async function schemaState(db: D1Database): Promise<SchemaState> {
  try {
    const row = await q(db, 'SELECT version, min_code_level, (SELECT count(*) FROM restore_lock) AS locked FROM schema_version WHERE id = 1')
      .first<{ version: number; min_code_level: number; locked: number }>();
    if (row === null) return { current: false, restoreLocked: false };
    return {
      current: Number(row.version) >= MIN_SCHEMA_VERSION && Number(row.min_code_level) <= CODE_SCHEMA_LEVEL,
      restoreLocked: Number(row.locked) > 0,
    };
  } catch {
    // A schema without these columns or tables is below this code's minimum.
    return { current: false, restoreLocked: false };
  }
}

/** Whether mutating requests and the cron may run: a current schema and no restore in progress. */
export async function schemaOpen(db: D1Database): Promise<boolean> {
  const state = await schemaState(db);
  return state.current && !state.restoreLocked;
}
