-- Fleet-wide claim indexes, endpoint control-row backfill and deprecation of
-- project_dispatch_controls (remediation step R3.2; audit M-11, M-12, M-30, H-09; ADR-017).
--
-- Locks taken. Each CREATE INDEX is an ordinary transactional build. It holds a SHARE lock on
-- deliveries until this migration commits: reads continue, but every INSERT, UPDATE and DELETE
-- on deliveries waits (fan-out, claims, attempt start and finish, recovery). The backfill INSERT
-- takes ROW EXCLUSIVE on endpoint_dispatch_controls, row locks only on the rows it inserts
-- (ON CONFLICT DO NOTHING locks no existing row), and the foreign-key check takes FOR KEY SHARE
-- on the referenced endpoints rows (ROW SHARE on the table). COMMENT ON TABLE takes SHARE UPDATE
-- EXCLUSIVE on project_dispatch_controls, which nothing reads or writes any more.
--
-- Why a plain build is acceptable now. V8 refuses to run on a database with delivery history, so
-- the delivery tables were empty when Phase 3 started; there is no production deployment, and
-- Compose and CI databases are disposable. The SHARE lock is held for milliseconds and blocks
-- nothing in practice. The backfill is bounded by the endpoint count (endpoint creation caps a
-- project at 1,000 nondeleted endpoints).
--
-- Populated deliveries table (not used today; procedure for the R8.6 runbook, ruling X-13). A
-- transactional build on a large deliveries table blocks every delivery write for the whole
-- build: the dispatcher and the fan-out consumer stall (fan-out transactions hit their 2 s lock
-- timeout and the consumer pauses), while the outbox publisher, which does not write
-- deliveries, keeps publishing. Instead:
--   1. with the application running, build each index below out of band with
--      CREATE INDEX CONCURRENTLY, using exactly the names, columns and predicates below;
--   2. check that every one is valid (pg_index.indisvalid). A failed concurrent build leaves an
--      INVALID index that IF NOT EXISTS would keep silently: drop it and build it again;
--   3. run this migration. IF NOT EXISTS makes each CREATE INDEX a no-op.
-- This migration deliberately contains no CONCURRENTLY statement. Flyway 12.4.0 (community) was
-- inspected: its PostgreSQL parser classifies CREATE INDEX CONCURRENTLY as non-transactional and
-- Flyway refuses to mix such a statement with transactional ones in one migration unless the
-- "mixed" setting is enabled; per-script executeInTransaction=false is read only from a
-- V<n>__<name>.sql.conf file. No inline Flyway directive is relied on.
--
-- L-14 (deferred, unchanged here). V6, V10 and V11 also run blocking DDL (constraints and unique
-- indexes, for example UNIQUE (project_id, id) on events, endpoints and api_keys) on tables that
-- may already hold rows; the V8 empty-table guard covers only the delivery tables. Migrations
-- are forward-only, so those statements stay as they are; an operator upgrading a populated
-- database from before V6 must plan for their locks.

-- Statement 1 of the claim: fleet-wide range on due time, ordered by due time.
CREATE INDEX IF NOT EXISTS idx_deliveries_due_global
    ON deliveries (next_attempt_at, created_at, id)
    WHERE status IN ('PENDING', 'RETRY_SCHEDULED');

-- Statement 1 of the claim: head delivery per endpoint (DISTINCT ON endpoint_id, ordered by due
-- time). The EXPLAIN gate in DeliveryClaimPlanIntegrationTest records which of the two due
-- indexes the planner uses; remediation step R5.2 drops the unused one (ruling X-12).
CREATE INDEX IF NOT EXISTS idx_deliveries_endpoint_due
    ON deliveries (endpoint_id, next_attempt_at, created_at, id)
    WHERE status IN ('PENDING', 'RETRY_SCHEDULED');

-- Lease recovery (fleet-wide, ordered by lease expiry).
CREATE INDEX IF NOT EXISTS idx_deliveries_lease_expiry
    ON deliveries (lease_expires_at)
    WHERE status = 'IN_PROGRESS';

-- Horizon expiry (fleet-wide, ordered by cycle deadline).
CREATE INDEX IF NOT EXISTS idx_deliveries_cycle_deadline
    ON deliveries (cycle_deadline)
    WHERE status IN ('PENDING', 'RETRY_SCHEDULED');

-- The claim's "no attempt in flight for this endpoint" check.
CREATE INDEX IF NOT EXISTS idx_deliveries_endpoint_inflight
    ON deliveries (endpoint_id)
    WHERE status = 'IN_PROGRESS';

-- The claim locks endpoint_dispatch_controls rows with FOR UPDATE SKIP LOCKED, so a row must
-- exist for every endpoint that can have deliveries. Fan-out inserts it for new recipients and
-- DeliveryStore.ensureControlRows() heals gaps; this backfills existing endpoints. Insertion in
-- endpoint_id order matches the canonical control-row lock order.
INSERT INTO endpoint_dispatch_controls (project_id, endpoint_id)
SELECT project_id, id FROM endpoints ORDER BY id
ON CONFLICT DO NOTHING;

COMMENT ON TABLE project_dispatch_controls IS
    'Deprecated since remediation step R3.2: no reader or writer. Dropped by step R5.2 after one release.';
