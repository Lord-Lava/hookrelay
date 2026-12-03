-- Indexes for the delivery read API (remediation step R7.1, ADR-023; decision D-12, ruling X-18;
-- audit M-29).
--
-- GET /v1/deliveries and GET /v1/events/{eventId}/deliveries read keyset pages ordered by
-- created_at DESC, id DESC and continue after a position with (created_at, id) < (?, ?);
-- DeliveryQueryRepository binds project_id first in every statement. Before this migration no
-- index matched those orders: idx_deliveries_history (V11) leads with status, so only a
-- status-filtered page was served in index order, and every other page sorted all of the
-- project's (or the endpoint's) matching deliveries, up to 30 days of history, for each request
-- (DeliveryQueryRepositoryIntegrationTest recorded Sort nodes on V24).
--   idx_deliveries_project_created   an unfiltered page (and createdAfter/createdBefore ranges)
--   idx_deliveries_endpoint_history  a page filtered by endpointId
--   idx_deliveries_event             an eventId page (GET /v1/events/{eventId}/deliveries)
-- Each matches its page's ORDER BY column for column and direction for direction, after its
-- equality columns, so a page reads only limit + 1 entries and the cursor's row comparison is an
-- index condition. idx_deliveries_event carries created_at and id although an event has at most
-- 1,000 deliveries (the fan-out cap): with only (project_id, event_id), as the plan first proposed,
-- PostgreSQL 18.7 planned a custom-plan event page as a walk of idx_deliveries_project_created that
-- filters on event_id, so it reads and discards every newer delivery of the project (7,500 rows in
-- DeliveryQueryRepositoryIntegrationTest, whose event is older than three quarters of the
-- project's 10,000 other deliveries; the cost grows with the event's age), and the generic plan
-- sorted the event's rows. The two extra columns make the event's own index the cheapest ordered path; its
-- (project_id, event_id) prefix still serves every lookup by event. Write cost: three more entries
-- per delivery insert, and per update that is not HOT (status changes already make most updates
-- non-HOT, because idx_deliveries_history indexes status).
--
-- Other readers. The retention job's per-event probe (RetentionStore, rule R2's young-replay-audit
-- re-check) and its "no delivery references this endpoint" probe (rule R4) bind project_id and
-- event_id or endpoint_id; PostgreSQL 18.7 now answers them from idx_deliveries_event and
-- idx_deliveries_endpoint_history with index-only scans instead of V1's (event_id, endpoint_id)
-- and V19's idx_deliveries_endpoint. The plan shape is unchanged (one probe per row, nothing read
-- whole; RetentionPlanIntegrationTest); V19's index still serves V1's single-column endpoint_id
-- foreign-key check, which does not bind project_id.
--
-- Locks taken. CREATE INDEX is an ordinary transactional build. The first statement takes a SHARE
-- lock on deliveries and holds it until this migration commits: reads continue, but every INSERT,
-- UPDATE and DELETE on deliveries waits, so fan-out, claims, attempt start and finish,
-- housekeeping and replay stall for the duration of the three builds. Only deliveries is locked,
-- so the migration cannot deadlock with the previous build's transactions (the rule of PR #26
-- review 2, issue 1; a previous-build transaction that already wrote deliveries makes the build
-- wait until it commits, at most 5 s, see below).
--
-- Bounded lock wait (as V17, V19, V23 and V24; CodeRabbit PR #32 X5). SET LOCAL lock_timeout =
-- '5s' is the first statement, so this migration waits at most 5 s for the SHARE lock. Without it,
-- a migration that waits behind a long-running writer of deliveries queues every later writer of
-- deliveries behind its pending SHARE request until the long writer ends. With it, the statement
-- fails with SQLSTATE 55P03 (lock_not_available), Flyway reports the migration as failed and
-- startup stops. The migration rolls back completely: no index is left behind, not even an INVALID
-- one, the lock request is withdrawn at once, and flyway_schema_history records no row for it.
-- Retry the deployment once the long transaction has ended (pg_stat_activity with
-- pg_blocking_pids shows it); IF NOT EXISTS keeps the retry safe, also after the out-of-band
-- procedure below.
--
-- Why a plain build is acceptable now. There is no production deployment; Compose and CI databases
-- are disposable and their deliveries tables are small, so the SHARE lock is held for
-- milliseconds. CREATE INDEX CONCURRENTLY is not used in this file for the reason recorded in V23:
-- it waits for every older transaction of the database, including the one Flyway keeps open for
-- its advisory lock (spring.flyway.postgresql.transactional-lock, true by default), and so waits
-- for itself.
--
-- Populated deliveries table (procedure for the R8.6 runbook, ruling X-13). Build the indexes out
-- of band with CREATE INDEX CONCURRENTLY, using exactly the names and columns below, while the
-- application runs:
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_deliveries_endpoint_history
--       ON deliveries (project_id, endpoint_id, created_at DESC, id DESC);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_deliveries_event
--       ON deliveries (project_id, event_id, created_at DESC, id DESC);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_deliveries_project_created
--       ON deliveries (project_id, created_at DESC, id DESC);
-- then check pg_index.indisvalid for each (a failed concurrent build leaves an INVALID index that
-- IF NOT EXISTS would keep silently: drop it with DROP INDEX CONCURRENTLY and build it again), then
-- run this migration, where IF NOT EXISTS skips the builds. It still takes the SHARE lock on
-- deliveries before it finds the first index, so it waits briefly for the writes in flight and
-- holds the lock until it commits, which takes milliseconds.
--
-- Rollback. The previous build never reads these indexes; it only maintains them on writes, so a
-- rollback needs no schema change. Forward-only otherwise: should an index ever have to go, add a
-- new migration with DROP INDEX CONCURRENTLY IF EXISTS for it; never edit this file.

SET LOCAL lock_timeout = '5s';

CREATE INDEX IF NOT EXISTS idx_deliveries_endpoint_history
    ON deliveries (project_id, endpoint_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_deliveries_event
    ON deliveries (project_id, event_id, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_deliveries_project_created
    ON deliveries (project_id, created_at DESC, id DESC);
