-- Replay audit rows may name a user (step A.5 of docs/AUTH_PLAN.md, ADR-031 amendment). Fourth of
-- the five one-table migrations of step A.5 (ADR-027 rule 6).
--
-- Locks taken. ADD COLUMN, ALTER COLUMN ... DROP NOT NULL and ADD CONSTRAINT take ACCESS
-- EXCLUSIVE on delivery_replay_audit_events for catalog changes (DROP NOT NULL needs no scan); the
-- new constraints are NOT VALID; SHARE ROW EXCLUSIVE on users (as in V30). A running replay
-- transaction that already holds delivery_cycles waits for this table; this migration does not
-- wait for delivery_cycles, so there is no cycle of waits.
-- Populated-table safety: no rewrite, no scan; validation follows in V34.
-- Rollback: forward-only; the previous build always writes actor_api_key_id.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delivery_replay_audit_events
    ADD COLUMN actor_user_id UUID,
    ALTER COLUMN actor_api_key_id DROP NOT NULL;
ALTER TABLE delivery_replay_audit_events
    ADD CONSTRAINT fk_replay_audit_actor_user FOREIGN KEY (actor_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT ck_replay_audit_one_actor
        CHECK (num_nonnulls(actor_api_key_id, actor_user_id) = 1) NOT VALID;
