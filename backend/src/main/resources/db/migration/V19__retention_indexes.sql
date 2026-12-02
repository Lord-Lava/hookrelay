-- Indexes for the retention job (remediation step R5.2; audit M-14, M-26; decision D-10;
-- ADR-021 addendum "Retention, idempotency window and broker bounds").
--
-- The job (com.hookrelay.retention) deletes in bounded, oldest-first batches. Each rule reads one
-- of the first four indexes in index order and stops at its LIMIT:
--   rule R1 PUBLISHED outbox rows by published_at  -> idx_outbox_published_purge
--   rule R2 events past retention by created_at    -> idx_events_created_at (the V1 indexes lead
--                                                     with project_id and cannot serve a global
--                                                     age scan)
--   rule R3 soft-deleted subscriptions             -> idx_subscriptions_deleted
--   rule R4 soft-deleted endpoints                 -> idx_endpoints_deleted
-- The partial predicates keep the indexes small: PUBLISHED rows only, deleted rows only.
--
-- The last two indexes serve the foreign keys that an endpoint purge (rule R4) must check. Deleting
-- an endpoints row fires the referential checks of deliveries (two foreign keys on endpoint_id,
-- V1 and V10) and the cascade of endpoint_subscriptions (V1); neither table had an index leading
-- with endpoint_id that covers every row (the existing ones are partial), so every check was a
-- sequential scan. Measured on scratch PostgreSQL 18.7 with 400,000 deliveries and 55,000
-- subscriptions: deleting 50 unreferenced endpoints took 1,189 ms without these indexes, nearly
-- all of it in the foreign-key triggers (deliveries 802 ms and 332 ms, subscriptions 50 ms), and
-- 5.5 ms with both. The cost grows with the deliveries table, so a 500-row purge batch would soon
-- hit its 10 s statement timeout.
--
-- idx_deliveries_endpoint carries status as its second key column. A lookup by endpoint_id alone
-- (the foreign-key checks, rule R4's probe) reads it by its first column. A lookup of an endpoint's
-- non-terminal deliveries that the planner sends to this index still reads only those rows through
-- its index condition, never the endpoint's whole delivery history. With endpoint_id as its only
-- column, the planner moved endpoint reconciliation (DeliveryStore.RECONCILE_STALE_DESTINATIONS,
-- remediation step R4.2b) from idx_deliveries_endpoint_active to this index, which then read every
-- delivery of each changed endpoint and filtered out the terminal ones (75 of 100 per endpoint in
-- DeliveryHousekeepingPlanIntegrationTest, custom and generic plans); with status as the second
-- column the planner keeps idx_deliveries_endpoint_active. The foreign-key checks cost the same
-- with both shapes (remediation step R5.R, scratch PostgreSQL 18.7, 440,000 deliveries: deleting
-- 50 unreferenced endpoints took 1.47 s without the index and 6.3 to 6.7 ms with either shape).
--
-- Locks taken. Each CREATE INDEX is an ordinary transactional build. It holds a SHARE lock on its
-- table (events, outbox_messages, endpoints, endpoint_subscriptions, deliveries) until this
-- migration commits: reads continue, but every INSERT, UPDATE and DELETE on those tables waits, so
-- event ingestion, the outbox publisher, fan-out, claims and endpoint writes stall for the
-- duration of the builds.
--
-- Lock order (rolling deployment; the rule of PR #26 review 2, issue 1, applied in remediation
-- step R5.R). This one transaction keeps the SHARE lock of every table it has passed while it
-- waits for the next one, and the previous build keeps writing during a rolling deployment. A
-- previous-build transaction that writes two of these tables in the opposite order would therefore
-- deadlock with it. The statements below take the tables in the order the previous build writes
-- them: ingestion inserts the event, then its outbox row (EventIngestionService.accept), so events
-- comes before outbox_messages; a URL change or a deletion updates the endpoint, then its
-- deliveries (EndpointService), so endpoints comes before deliveries. No previous-build
-- transaction writes these tables in another order; reads, row locks (FOR UPDATE, FOR SHARE) and
-- foreign-key checks take locks that SHARE does not conflict with. With outbox_messages first, an
-- ingestion transaction that had inserted its event deadlocked with this migration every time
-- (scratch PostgreSQL 18.7, 3 of 3 runs, PostgreSQL aborted either side; SchemaUpgradeIntegrationTest
-- reproduces it); in this order both commit. Do not reorder the statements.
--
-- Bounded lock wait (CodeRabbit PR #32 X5). SET LOCAL lock_timeout = '5s' is the first
-- statement, so this migration waits at most 5 s for each lock it requests. Without it, a migration
-- that waits behind a long-running writer queues every later writer of that table behind its
-- pending SHARE request until the long writer ends, and meanwhile keeps the SHARE locks of the
-- tables it has already passed (a wait on deliveries would also stall event ingestion and outbox
-- writes).
-- With it, the waiting statement fails with SQLSTATE 55P03 (lock_not_available), Flyway reports the
-- migration as failed and startup stops. PostgreSQL DDL is transactional, so the migration rolls
-- back completely: no index is left behind, not even an INVALID one, every lock it took is released
-- at once, and flyway_schema_history records no row for it. Retry the deployment once the long
-- transaction has ended (pg_stat_activity with pg_blocking_pids shows it); IF NOT EXISTS keeps the
-- retry safe, also after the out-of-band procedure below. 5 s is the value of V20: far above the
-- milliseconds an ingestion, publisher, fan-out or claim transaction holds these tables, and a
-- bound on how long writers queued behind the migration can stall.
--
-- Why a plain build is acceptable now. There is no production deployment; Compose and CI databases
-- are disposable and small, so the SHARE locks are held for milliseconds. A developer database
-- whose events table already holds many rows also builds idx_events_created_at under that lock
-- (audit L-14 lists the same exposure for earlier migrations).
--
-- Populated tables (procedure for the R8.6 runbook, ruling X-13). Build each index below out of
-- band with CREATE INDEX CONCURRENTLY, using exactly the names, columns and predicates below,
-- while the application runs; check pg_index.indisvalid for every one (a failed concurrent build
-- leaves an INVALID index that IF NOT EXISTS would keep silently: drop it and build it again);
-- then run this migration, where IF NOT EXISTS skips each build. It does not skip the lock: CREATE
-- INDEX IF NOT EXISTS still takes the table's SHARE lock before it finds the index (measured on
-- PostgreSQL 18.7, remediation step R5.R), so the migration still waits briefly for the writes in
-- flight on each table and holds the five locks until it commits, in the order above. This
-- migration contains no CONCURRENTLY statement: Flyway 12.4.0 (community) refuses to mix a
-- non-transactional statement with transactional ones unless the "mixed" setting is enabled (see
-- V12).
--
-- Rollback. Additive. A previous build ignores the indexes; every write maintains them.

SET LOCAL lock_timeout = '5s';

-- Rule R2: events past the retention period, oldest first, across every project. Before
-- outbox_messages: see "Lock order" above.
CREATE INDEX IF NOT EXISTS idx_events_created_at
    ON events (created_at);

-- Rule R1: PUBLISHED outbox rows, oldest publication first.
CREATE INDEX IF NOT EXISTS idx_outbox_published_purge
    ON outbox_messages (published_at)
    WHERE status = 'PUBLISHED';

-- Rule R4: soft-deleted endpoints, oldest deletion first.
CREATE INDEX IF NOT EXISTS idx_endpoints_deleted
    ON endpoints (deleted_at)
    WHERE deleted_at IS NOT NULL;

-- Rule R3: soft-deleted subscriptions, oldest deletion first.
CREATE INDEX IF NOT EXISTS idx_subscriptions_deleted
    ON endpoint_subscriptions (deleted_at)
    WHERE deleted_at IS NOT NULL;

-- Rule R4: the referential checks of deliveries.endpoint_id when an endpoint row is deleted, and
-- the rule's own "no delivery references this endpoint" predicate. status second: see above.
CREATE INDEX IF NOT EXISTS idx_deliveries_endpoint
    ON deliveries (endpoint_id, status);

-- Rule R4: the endpoint's subscriptions, deleted explicitly before the endpoint, and the cascade
-- check of endpoint_subscriptions.endpoint_id.
CREATE INDEX IF NOT EXISTS idx_subscriptions_endpoint
    ON endpoint_subscriptions (endpoint_id);
