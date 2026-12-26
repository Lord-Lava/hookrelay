-- MW.5, an expand-only migration (AGENTS.md section 9; MW-D25). Append-only, as 0001.
--
-- 1. Schema compatibility for rollbacks. schema_version.version is the schema's level; the new
--    min_code_level is the lowest code level (src/schema-gate.ts CODE_SCHEMA_LEVEL) that still runs
--    against it. An expand migration raises version only, so the code of every earlier level keeps
--    running and a rollback to it is safe; a contract migration also raises min_code_level, so the
--    code it leaves behind answers 503 (schemaCurrent false) instead of running against tables it does
--    not know, and the deploy refuses to roll back to that code.
-- 2. The restore lock. The restore tool's reconciliation (tools/waitlist-restore.ts apply) writes
--    this row before its first change and deletes it after its last: while it exists the Worker
--    reports maintenance and refuses every mutating route and the cron, whatever the
--    MAINTENANCE_MODE secret says, so a reconciliation that failed half way keeps the Worker closed
--    until one succeeds. It is written after the Time Travel restore, so the restore cannot rewind it.
ALTER TABLE schema_version ADD COLUMN min_code_level INTEGER NOT NULL DEFAULT 1 CHECK (min_code_level > 0);

CREATE TABLE restore_lock (
  id          INTEGER PRIMARY KEY CHECK (id = 1),
  started_at  INTEGER NOT NULL
) STRICT;

UPDATE schema_version SET version = 2 WHERE id = 1;
