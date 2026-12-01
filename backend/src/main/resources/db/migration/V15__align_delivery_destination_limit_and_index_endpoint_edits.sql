-- Delivery destinations up to the endpoint URL limit, and a URL-change time with an index for
-- endpoint reconciliation (remediation step R4.2b; ADR-019, ADR-020; CodeRabbit PR #26 M2, M4,
-- AR1 and the PR #26 review, issues 2, 4 and 9). Deployment procedure, measured locks, rollback
-- and roll forward: docs/runbooks/deploy-rollback-rollforward.md, section C.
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
-- 3. ck_delivery_destination (V10) admitted 2,000 UTF-8 bytes while an endpoint URL may have 2,048
--    in canonical form (remediation step R2.4, EndpointUrls.MAX_URL_BYTES). A URL of 2,001 to
--    2,048 bytes could not be stored in deliveries.destination_url: fan-out to an event type with
--    such a subscriber failed for every subscriber of that event (the notification was
--    dead-lettered), and URL changes, reconciliation and replay skipped or refused such a URL. The
--    CHECK now admits 9 to 2,048 bytes, so the two limits are equal (pinned by
--    EndpointLifecycleIntegrationTest). The https:// prefix rule is unchanged. Widening a CHECK
--    cannot fail for an existing row.
--
-- Each step first looks for its object in its final form and leaves it alone when it is there, so
-- the migration completes the populated-table procedure of the runbook (section C) without locking
-- a table whose object already exists. The column must be timestamptz NOT NULL DEFAULT now() and
-- the index a valid btree index on endpoints (url_changed_at) WHERE deleted_at IS NULL; another
-- column or index of that name stops the migration with an error, because rebuilding it here could
-- block a populated table. The constraint is recognised by its full definition
-- (pg_get_constraintdef, exact text of PostgreSQL 18); when it is only NOT VALID, it is validated.
-- Any other definition, such as V10's or a hand-made variant missing a predicate, is replaced
-- (NOT VALID, then VALIDATE CONSTRAINT).
--
-- Locks taken (PostgreSQL 18.7, measured; runbook section C), all held until this migration
-- commits because Flyway runs it in one transaction, in the canonical order (endpoints before
-- deliveries, ADR-017). From V14: ACCESS EXCLUSIVE on endpoints (the column is a catalog change,
-- the index build reads the small endpoints table), so every endpoint read and write waits,
-- fan-out and claims included; then ACCESS EXCLUSIVE on deliveries for the constraint swap, kept
-- while VALIDATE CONSTRAINT scans deliveries. After the out-of-band procedure: none on either
-- table.
--
-- Why this is acceptable now. V8 refuses to run on a database with delivery history and there is
-- no production deployment, so deliveries was empty when Phase 3 started and the whole migration
-- takes milliseconds; endpoints is small (a project has at most 1,000 nondeleted endpoints). On a
-- populated database follow the runbook procedure (section C) first.
-- No CONCURRENTLY statement is used here, for the Flyway reason recorded in V12.
--
-- Rollback. Forward-only. The previous build runs against this schema: it ignores the column and
-- the index (its endpoint inserts get the default), destination_url is TEXT, and it re-applies its
-- own 2,000-byte guards (it skips retargeting and reconciliation to such a URL and refuses such a
-- replay with 409). Its URL changes do not set url_changed_at; for 24 hours after this migration
-- every endpoint is inside the lookback anyway (the default above), which covers a rolling
-- deployment. Do not narrow the CHECK again in place: rows of 2,001 to 2,048 bytes may exist by
-- then.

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
        RAISE EXCEPTION 'idx_endpoints_url_changed_at exists but is invalid or not the V15 index; '
            'drop it with DROP INDEX CONCURRENTLY and build it again as described in '
            'docs/runbooks/deploy-rollback-rollforward.md, section C';
    END IF;
END $$;

DO $$
DECLARE
    target CONSTANT TEXT := 'CHECK (((destination_url ~~ ''https://%''::text) AND '
        '((octet_length(destination_url) >= 9) AND (octet_length(destination_url) <= 2048))))';
    current_definition TEXT;
BEGIN
    SELECT pg_get_constraintdef(oid) INTO current_definition
    FROM pg_constraint
    WHERE conrelid = 'deliveries'::regclass AND conname = 'ck_delivery_destination';
    IF current_definition = target || ' NOT VALID' THEN
        ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination;
    ELSIF current_definition IS DISTINCT FROM target THEN
        ALTER TABLE deliveries
            DROP CONSTRAINT IF EXISTS ck_delivery_destination,
            ADD CONSTRAINT ck_delivery_destination CHECK (destination_url LIKE 'https://%'
                AND octet_length(destination_url) BETWEEN 9 AND 2048) NOT VALID;
        ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination;
    END IF;
END $$;
