-- A URL-change time for endpoints and an index for endpoint reconciliation (remediation step
-- R4.2b; ADR-019 decision 5a; CodeRabbit PR #26 AR1 and the PR #26 reviews: review 1, issues 2, 4
-- and 9; review 2, issue 1). Deployment procedure, measured locks, rollback and roll forward:
-- docs/runbooks/deploy-rollback-rollforward.md, section C.
--
-- 1. endpoints.url_changed_at is when the endpoint's URL last took its current value. The column
--    default sets it on insert, and WebhookEndpointRepository sets it to now() when an update
--    changes the canonical URL; description, enabled, secret rotation, re-encryption and deletion
--    leave it alone. Existing rows get the time this migration runs (a constant default, so no row
--    is rewritten).
-- 2. idx_endpoints_url_changed_at serves DeliveryStore.RECONCILE_STALE_DESTINATIONS, which runs on
--    every lease-recovery tick and selects the nondeleted endpoints whose URL changed within the
--    lookback (url_changed_at >= statement_timestamp() - 24 hours AND deleted_at IS NULL). It
--    used to select by updated_at, which every secret rotation and re-encryption also sets, so a
--    fleet re-encryption put every endpoint inside the lookback for a day.
--
-- Each step first looks for its object in its final form and leaves it alone when it is there, so
-- the migration completes the populated-table procedure of the runbook (section C, steps 3 and 4)
-- without locking endpoints. The column must be timestamptz NOT NULL DEFAULT now() and the index a
-- valid btree index on endpoints (url_changed_at) WHERE deleted_at IS NULL; another column or index
-- of that name stops the migration with an error, because rebuilding it here could block the
-- table.
--
-- One table per migration. This migration locks endpoints and nothing else; V15 changed
-- deliveries in its own, already committed transaction. Why the two must not share a transaction,
-- and why endpoints comes last: V15's header (PR #26 review 2, issue 1).
--
-- Locks taken (PostgreSQL 18.7, measured; runbook section C), held until this migration commits.
-- Unaided: ACCESS EXCLUSIVE on endpoints (the column is a catalog change; the index build, which
-- reads the small endpoints table, and the comment add SHARE and SHARE UPDATE EXCLUSIVE), so every
-- endpoint read and write waits, fan-out and claims included; nothing on deliveries. After runbook
-- steps 3 and 4: none.
--
-- Why this is acceptable now. endpoints is small (a project has at most 1,000 nondeleted
-- endpoints), so the migration takes milliseconds; on a populated database the runbook procedure
-- (section C) still removes even that lock. No CONCURRENTLY statement is used here, for the Flyway
-- reason recorded in V12.
--
-- Rollback. Forward-only. The previous build runs against this schema: it ignores the column and
-- the index, and its endpoint inserts get the default. Its URL changes do not set url_changed_at;
-- for 24 hours after this migration every endpoint is inside the lookback anyway (the default
-- above), which covers a rolling deployment. A longer overlap needs the catch-up statement of the
-- runbook (section C).

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = 'endpoints'::regclass AND attname = 'url_changed_at' AND NOT attisdropped
    ) THEN
        ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ NOT NULL DEFAULT now();
        COMMENT ON COLUMN endpoints.url_changed_at IS
            'When url last took its current value (insert or URL change); drives reconciliation';
    ELSIF NOT EXISTS (
        SELECT 1 FROM pg_attribute a
        JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = 'endpoints'::regclass AND a.attname = 'url_changed_at'
          AND NOT a.attisdropped AND a.attnotnull AND a.atttypid = 'timestamptz'::regtype
          AND pg_get_expr(d.adbin, d.adrelid) = 'now()'
    ) THEN
        RAISE EXCEPTION 'endpoints.url_changed_at exists but is not TIMESTAMPTZ NOT NULL DEFAULT now(); '
            'fix it as described in docs/runbooks/deploy-rollback-rollforward.md, section C';
    END IF;
END $$;

DO $$
DECLARE
    existing oid := to_regclass('idx_endpoints_url_changed_at');
BEGIN
    IF existing IS NULL THEN
        CREATE INDEX idx_endpoints_url_changed_at
            ON endpoints (url_changed_at)
            WHERE deleted_at IS NULL;
    ELSIF NOT EXISTS (
        SELECT 1 FROM pg_index i
        JOIN pg_class c ON c.oid = i.indexrelid
        JOIN pg_am am ON am.oid = c.relam
        JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
        WHERE i.indexrelid = existing AND i.indrelid = 'endpoints'::regclass
          AND i.indisvalid AND NOT i.indisunique AND am.amname = 'btree'
          AND i.indnatts = 1 AND a.attname = 'url_changed_at' AND i.indexprs IS NULL
          AND pg_get_expr(i.indpred, i.indrelid) = '(deleted_at IS NULL)'
    ) THEN
        RAISE EXCEPTION 'idx_endpoints_url_changed_at exists but is invalid or not the V16 index; '
            'drop it with DROP INDEX CONCURRENTLY and build it again as described in '
            'docs/runbooks/deploy-rollback-rollforward.md, section C';
    END IF;
END $$;
