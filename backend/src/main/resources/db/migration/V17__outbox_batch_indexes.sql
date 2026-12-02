-- Index-ordered outbox batch claim and lease recovery (remediation step R5.1a; audit H-12;
-- decision D-10; ADR-021).
--
-- The publisher claims a batch of PENDING rows ordered by (available_at, created_at) and,
-- separately, recovers IN_FLIGHT rows whose lease expired, ordered by locked_until. Each statement
-- reads one partial index in index order, so neither sorts the due backlog. The previous claim
-- (one row, two OR-ed status branches, ORDER BY created_at) could not use idx_outbox_claimable in
-- index order and sorted the whole due set for every claimed row.
--
-- idx_outbox_claimable is deliberately kept in this release: a rollback to the previous build
-- keeps the index its claim statement used. Remediation step R5.1b drops it once every instance
-- runs this release.
--
-- Locks taken. Each CREATE INDEX is an ordinary transactional build. It holds a SHARE lock on
-- outbox_messages until this migration commits: reads continue, but every INSERT, UPDATE and
-- DELETE on outbox_messages waits, so event ingestion (which inserts the outbox row in the request
-- transaction) and the publisher stall for the duration of the build.
--
-- Bounded lock wait (CodeRabbit PR #32 X5). SET LOCAL lock_timeout = '5s' is the first
-- statement, so this migration waits at most 5 s for each lock it requests. Without it, a migration
-- that waits behind a long-running writer queues every later writer of that table behind its
-- pending SHARE request until the long writer ends.
-- With it, the waiting statement fails with SQLSTATE 55P03 (lock_not_available), Flyway reports the
-- migration as failed and startup stops. PostgreSQL DDL is transactional, so the migration rolls
-- back completely: no index is left behind, not even an INVALID one, every lock it took is released
-- at once, and flyway_schema_history records no row for it. Retry the deployment once the long
-- transaction has ended (pg_stat_activity with pg_blocking_pids shows it); IF NOT EXISTS keeps the
-- retry safe, also after the out-of-band procedure below. 5 s is the value of V20: far above the
-- milliseconds an ingestion, publisher, fan-out or claim transaction holds these tables, and a
-- bound on how long writers queued behind the migration can stall.
--
-- Why a plain build is acceptable now. There is no production deployment; Compose and CI
-- databases are disposable and their outbox tables are small, so the SHARE lock is held for
-- milliseconds.
--
-- Populated outbox_messages table (procedure for the R8.6 runbook, ruling X-13). Build each index
-- below out of band with CREATE INDEX CONCURRENTLY, using exactly the names, columns and
-- predicates below, while the application runs; check pg_index.indisvalid for both (a failed
-- concurrent build leaves an INVALID index that IF NOT EXISTS would keep silently: drop it and
-- build it again); then run this migration, where IF NOT EXISTS skips each build. It still takes
-- the SHARE lock on outbox_messages before it finds the index (measured on PostgreSQL 18.7,
-- remediation step R5.R), so it waits briefly for the writes in flight and holds the lock until it
-- commits, which takes milliseconds. Only outbox_messages is locked, so the migration cannot
-- deadlock with the previous build's transactions (the rule of PR #26 review 2, issue 1).
-- This migration contains no CONCURRENTLY statement: Flyway 12.4.0 (community) refuses to mix a
-- non-transactional statement with transactional ones unless the "mixed" setting is enabled, and
-- per-script executeInTransaction=false is read only from a V<n>__<name>.sql.conf file (see V12).

SET LOCAL lock_timeout = '5s';

-- Batch claim: due PENDING rows in due order.
CREATE INDEX IF NOT EXISTS idx_outbox_pending_due
    ON outbox_messages (available_at, created_at)
    WHERE status = 'PENDING';

-- Lease recovery: IN_FLIGHT rows in lease-expiry order.
CREATE INDEX IF NOT EXISTS idx_outbox_inflight_expiry
    ON outbox_messages (locked_until)
    WHERE status = 'IN_FLIGHT';
