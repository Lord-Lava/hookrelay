-- Delivery destinations up to the endpoint URL limit (remediation step R4.2b; ADR-019, ADR-020;
-- CodeRabbit PR #26 M2, M4, AR1 and the PR #26 reviews: review 1, issue 4; review 2, issue 1).
-- Deployment procedure, measured locks, rollback and roll forward:
-- docs/runbooks/deploy-rollback-rollforward.md, section C.
--
-- ck_delivery_destination (V10) admitted 2,000 UTF-8 bytes while an endpoint URL may have 2,048 in
-- canonical form (remediation step R2.4, EndpointUrls.MAX_URL_BYTES). A URL of 2,001 to 2,048
-- bytes could not be stored in deliveries.destination_url: fan-out to an event type with such a
-- subscriber failed for every subscriber of that event (the notification was dead-lettered), and
-- URL changes, reconciliation and replay skipped or refused such a URL. The CHECK now admits 9 to
-- 2,048 bytes, so the two limits are equal (pinned by EndpointLifecycleIntegrationTest). The
-- https:// prefix rule is unchanged. Widening a CHECK cannot fail for an existing row.
--
-- The constraint is recognised by its full definition (pg_get_constraintdef, exact text of
-- PostgreSQL 18), so the migration completes the populated-table procedure of the runbook (section
-- C, steps 1 and 2) without locking deliveries: in that final form it is left alone, and when it is
-- only NOT VALID it is validated. Any other definition, such as V10's or a hand-made variant
-- missing a predicate, is replaced (NOT VALID, then VALIDATE CONSTRAINT).
--
-- One table per migration. This migration locks deliveries and nothing else; V16 changes
-- endpoints in its own transaction (Flyway runs each migration in its own transaction:
-- spring.flyway.group is false, pinned by HarnessContextIntegrationTest). The previous build,
-- which keeps running during a rolling deployment, takes the two tables in both orders: a worker
-- starting an attempt locks its delivery row and then reads endpoints, and a replay share-locks
-- an endpoints row and then the delivery row. A transaction that held a lock on one table while
-- it waited for ACCESS EXCLUSIVE on the other would therefore deadlock with one of them (PR #26
-- review 2, issue 1; reproduced on PostgreSQL 18.7 for both orders by
-- SchemaUpgradeIntegrationTest). Holding one table only, this migration can wait for the previous
-- build's transactions but never deadlocks with them. deliveries comes first so that V16, whose
-- column default stamps every existing endpoint with its own transaction time, runs last: the
-- 24-hour reconciliation window that covers the previous build's URL changes then starts as close
-- as possible to the new build taking over.
--
-- Locks taken (PostgreSQL 18.7, measured; runbook section C), held until this migration commits.
-- Unaided: ACCESS EXCLUSIVE on deliveries for the constraint swap, kept while VALIDATE CONSTRAINT
-- scans deliveries, so every read and write of deliveries waits (fan-out, claims, attempt start and
-- finish, housekeeping); nothing on endpoints. After runbook steps 1 and 2: none. After step 1
-- only: SHARE UPDATE EXCLUSIVE on deliveries while it validates (reads and writes continue).
--
-- Why this is acceptable now. V8 refuses to run on a database with delivery history and there is
-- no production deployment, so deliveries was empty when Phase 3 started and the migration takes
-- milliseconds. On a populated database follow the runbook procedure (section C) first.
-- No CONCURRENTLY statement is used here, for the Flyway reason recorded in V12.
--
-- Rollback. Forward-only. The previous build runs against this schema: destination_url is TEXT and
-- it re-applies its own 2,000-byte guards (it skips retargeting and reconciliation to such a URL
-- and refuses such a replay with 409). Do not narrow the CHECK again in place: rows of 2,001 to
-- 2,048 bytes may exist by then.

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
