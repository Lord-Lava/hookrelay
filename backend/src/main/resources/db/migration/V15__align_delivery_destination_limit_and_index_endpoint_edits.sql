-- Delivery destinations up to the endpoint URL limit, and an index for endpoint reconciliation
-- (remediation step R4.2b; ADR-019, ADR-020; CodeRabbit PR #26 M2, M4, AR1).
--
-- 1. ck_delivery_destination (V10) admitted 2,000 UTF-8 bytes while an endpoint URL may have 2,048
--    in canonical form (remediation step R2.4, EndpointUrls.MAX_URL_BYTES). A URL of 2,001 to
--    2,048 bytes could not be stored in deliveries.destination_url: fan-out to an event type with
--    such a subscriber failed for every subscriber of that event (the notification was
--    dead-lettered), and URL changes, reconciliation and replay skipped or refused such a URL. The
--    CHECK now admits 9 to 2,048 bytes, so the two limits are equal (pinned by
--    EndpointLifecycleIntegrationTest). The https:// prefix rule is unchanged.
-- 2. idx_endpoints_updated_at serves DeliveryStore.RECONCILE_STALE_DESTINATIONS, which runs on
--    every lease-recovery tick and selects the nondeleted endpoints edited within the lookback
--    (updated_at >= statement_timestamp() - 24 hours AND deleted_at IS NULL); without it every tick
--    read the whole endpoints table.
--
-- Locks taken, in the canonical order (endpoints before deliveries, ADR-017). CREATE INDEX is an
-- ordinary transactional build: it holds a SHARE lock on endpoints until this migration commits,
-- so endpoint writes (create, update, delete, secret rotation and re-encryption) wait while reads,
-- fan-out and claims continue. The ALTER TABLE takes ACCESS EXCLUSIVE on deliveries; NOT VALID makes
-- the new CHECK a catalog change, but VALIDATE CONSTRAINT then scans deliveries while that lock is
-- still held, because Flyway runs the migration in one transaction. Widening a CHECK cannot fail
-- for an existing row: every row that satisfied the 2,000-byte bound satisfies the 2,048-byte one.
--
-- Why this is acceptable now. V8 refuses to run on a database with delivery history and there is
-- no production deployment, so deliveries was empty when Phase 3 started and the scan takes
-- milliseconds; endpoints is small (a project has at most 1,000 nondeleted endpoints).
--
-- Populated tables (procedure for the R8.6 runbook, ruling X-13). With the application running:
--   1. CREATE INDEX CONCURRENTLY idx_endpoints_updated_at with exactly the column and predicate
--      below, and check pg_index.indisvalid (drop and rebuild an INVALID index: IF NOT EXISTS
--      would keep it silently);
--   2. in its own short transaction with a lock_timeout, run exactly the ALTER TABLE ... DROP
--      CONSTRAINT ..., ADD CONSTRAINT ... NOT VALID statement below (a catalog change under a brief
--      ACCESS EXCLUSIVE lock);
--   3. ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination; in its own transaction:
--      it scans deliveries under SHARE UPDATE EXCLUSIVE, so reads and writes continue;
--   4. run this migration: IF NOT EXISTS makes the index statement a no-op, and the DO block finds
--      the validated 2,048-byte CHECK and changes nothing.
-- No CONCURRENTLY statement is used here, for the Flyway reason recorded in V12.
--
-- Rollback. Forward-only. The previous build runs against this schema: destination_url is TEXT and
-- the previous build re-applies its own 2,000-byte guards (it skips retargeting and reconciliation
-- to such a URL and refuses such a replay with 409), and it ignores the index. Do not narrow the
-- CHECK again in place: rows of 2,001 to 2,048 bytes may exist by then.

CREATE INDEX IF NOT EXISTS idx_endpoints_updated_at
    ON endpoints (updated_at)
    WHERE deleted_at IS NULL;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'deliveries'::regclass
          AND conname = 'ck_delivery_destination'
          AND convalidated
          AND pg_get_constraintdef(oid) LIKE '%octet_length(destination_url) <= 2048%'
    ) THEN
        ALTER TABLE deliveries
            DROP CONSTRAINT ck_delivery_destination,
            ADD CONSTRAINT ck_delivery_destination CHECK (destination_url LIKE 'https://%'
                AND octet_length(destination_url) BETWEEN 9 AND 2048) NOT VALID;
        ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination;
    END IF;
END $$;
