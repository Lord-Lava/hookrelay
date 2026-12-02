-- Plan of the outbox batch claim at scale (remediation step R5.4, benchmark B2). Run after
-- seed_outbox.sql against a disposable database; it changes nothing, because each EXPLAIN ANALYZE
-- executes inside a transaction that is rolled back.
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -f scripts/bench/sql/explain_claim.sql
--
-- The prepared statement is OutboxStore.claimBatch's statement with its JDBC placeholders
-- numbered: $1 batch size, $2 lease owner, $3 lease seconds. ExplainClaimScriptTest fails the
-- build when the two drift apart. Expect an Index Scan of idx_outbox_pending_due, no Sort node,
-- no Seq Scan of outbox_messages and no temp blocks, in both plan modes.

ANALYZE outbox_messages;

BEGIN;
PREPARE claim_batch AS
WITH candidate AS MATERIALIZED (
    SELECT id
    FROM outbox_messages
    WHERE status = 'PENDING' AND available_at <= now()
    ORDER BY available_at, created_at
    LIMIT $1
    FOR UPDATE SKIP LOCKED
)
UPDATE outbox_messages AS o
SET status = 'IN_FLIGHT',
    locked_by = $2,
    locked_until = now() + ($3 * interval '1 second'),
    publish_attempts = o.publish_attempts + 1
WHERE o.id = ANY (ARRAY(SELECT c.id FROM candidate c))
RETURNING o.id, o.payload::text AS payload_json, o.publish_attempts, o.available_at,
    o.created_at;
SET LOCAL plan_cache_mode = force_custom_plan;
EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE claim_batch(25, 'bench-explain', 30);
ROLLBACK;

BEGIN;
PREPARE claim_batch_generic AS
WITH candidate AS MATERIALIZED (
    SELECT id
    FROM outbox_messages
    WHERE status = 'PENDING' AND available_at <= now()
    ORDER BY available_at, created_at
    LIMIT $1
    FOR UPDATE SKIP LOCKED
)
UPDATE outbox_messages AS o
SET status = 'IN_FLIGHT',
    locked_by = $2,
    locked_until = now() + ($3 * interval '1 second'),
    publish_attempts = o.publish_attempts + 1
WHERE o.id = ANY (ARRAY(SELECT c.id FROM candidate c))
RETURNING o.id, o.payload::text AS payload_json, o.publish_attempts, o.available_at,
    o.created_at;
SET LOCAL plan_cache_mode = force_generic_plan;
EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE claim_batch_generic(25, 'bench-explain', 30);
ROLLBACK;
