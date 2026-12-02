-- Manual replay of dead-lettered deliveries (remediation step R4.3; audit M-22, M-23, L-13;
-- ADR-020).
--
-- 1. Replay idempotency keys are scoped to one delivery. V9's uq_delivery_cycle_replay made a key
--    unique per project, so a client that used one Idempotency-Key per delivery got a unique
--    violation on its second delivery; uq_delivery_cycle_replay_key makes (project_id,
--    delivery_id, replay_key) unique instead.
-- 2. delivery_replay_audit_events: one append-only row per replay, written in the replay's own
--    transaction under the delivery row lock. Every reference is composite and tenant-scoped, as in
--    V10: the delivery, the cycle the replay opened and the acting API key belong to the row's
--    project; uq_replay_audit_cycle allows one row per opened cycle. The fingerprint is the
--    request fingerprint stored with the cycle (delivery_cycles.replay_fingerprint), not a hash
--    of the key. Rows hold no secret, header, payload or reason.
-- 3. project_replay_limits: the replay quota's fixed window, one row per project (the V7 shape).
--
-- Locks taken. DROP INDEX holds ACCESS EXCLUSIVE on delivery_cycles for a catalog change. CREATE
-- UNIQUE INDEX is an ordinary transactional build: it holds a SHARE lock on delivery_cycles until
-- this migration commits; reads continue, but every write to delivery_cycles waits (fan-out
-- inserting cycle 0, terminal transitions closing a cycle). Creating the two tables takes SHARE ROW
-- EXCLUSIVE on the tables their foreign keys reference (deliveries, delivery_cycles, api_keys,
-- projects) for the catalog change only; the new tables are empty.
--
-- Why the build cannot fail and a plain build is acceptable now. Before this migration no code
-- wrote replay_key (there was no replay operation) and V9's CHECK forbids a key on cycle 0, so no
-- row has a key and the new unique index holds by construction. V8 refuses delivery history and
-- there is no production deployment, so the SHARE lock lasts milliseconds.
--
-- Populated delivery_cycles (procedure for the R8.6 runbook, ruling X-13). A transactional build
-- on a large delivery_cycles blocks fan-out and every terminal transition for the whole build.
-- Instead, with the application running:
--   1. CREATE UNIQUE INDEX CONCURRENTLY uq_delivery_cycle_replay_key with exactly the columns and
--      predicate below, and check pg_index.indisvalid (drop and rebuild an INVALID index: IF NOT
--      EXISTS would keep it silently);
--   2. optionally DROP INDEX CONCURRENTLY uq_delivery_cycle_replay;
--   3. run this migration: IF EXISTS / IF NOT EXISTS make both index statements no-ops.
-- No CONCURRENTLY statement is used here, for the Flyway reason recorded in V12.
--
-- Rollback. Forward-only. An older build ignores the new tables and index; it has no replay
-- operation, so it neither writes keys nor relies on the dropped index. Never recreate the
-- project-wide index in place; a later forward migration would do it.

DROP INDEX IF EXISTS uq_delivery_cycle_replay;
CREATE UNIQUE INDEX IF NOT EXISTS uq_delivery_cycle_replay_key
    ON delivery_cycles (project_id, delivery_id, replay_key)
    WHERE replay_key IS NOT NULL;

CREATE TABLE delivery_replay_audit_events (
    id UUID PRIMARY KEY,
    project_id UUID NOT NULL,
    delivery_id UUID NOT NULL,
    previous_cycle_number INTEGER NOT NULL CHECK (previous_cycle_number >= 0),
    new_cycle_number INTEGER NOT NULL CHECK (new_cycle_number = previous_cycle_number + 1),
    actor_api_key_id UUID NOT NULL,
    replay_fingerprint CHAR(64) NOT NULL CHECK (replay_fingerprint ~ '^[a-f0-9]{64}$'),
    action VARCHAR(32) NOT NULL CHECK (action = 'REPLAYED'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_replay_audit_cycle UNIQUE (project_id, delivery_id, new_cycle_number),
    CONSTRAINT fk_replay_audit_delivery FOREIGN KEY (project_id, delivery_id)
        REFERENCES deliveries(project_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_replay_audit_cycle FOREIGN KEY (project_id, delivery_id, new_cycle_number)
        REFERENCES delivery_cycles(project_id, delivery_id, cycle_number) ON DELETE CASCADE,
    CONSTRAINT fk_replay_audit_actor FOREIGN KEY (project_id, actor_api_key_id)
        REFERENCES api_keys(project_id, id)
);
CREATE INDEX idx_replay_audit_project_created
    ON delivery_replay_audit_events (project_id, created_at DESC);
CREATE INDEX idx_replay_audit_delivery_created
    ON delivery_replay_audit_events (project_id, delivery_id, created_at DESC);

CREATE TABLE project_replay_limits (
    project_id UUID PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE,
    window_end TIMESTAMPTZ NOT NULL,
    requests INTEGER NOT NULL CHECK (requests > 0)
);
