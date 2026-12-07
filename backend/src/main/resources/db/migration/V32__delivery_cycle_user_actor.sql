-- Replay cycles may be started by a user (step A.5 of docs/AUTH_PLAN.md, ADR-031 amendment). Third
-- of the five one-table migrations of step A.5 (ADR-027 rule 6).
--
-- Locks taken. ADD COLUMN and DROP/ADD CONSTRAINT take ACCESS EXCLUSIVE on delivery_cycles for
-- catalog changes; the new CHECK and foreign key are NOT VALID (no scan); SHARE ROW EXCLUSIVE on
-- users (as in V30). delivery_cycles is written by fan-out, claims and replay: the statement waits
-- at most lock_timeout; writers queue behind the migration only for the catalog change. api_keys
-- and projects are not locked, so the replay transaction's order (delivery_cycles, then the
-- api_keys key-share check) cannot be reversed by this migration.
-- Populated-table safety: no rewrite, no scan; validation follows in V34.
-- Rollback: forward-only. A previous build never writes actor_user_id, so it satisfies the new
-- CHECK (exactly one actor) as it satisfied the old one.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delivery_cycles ADD COLUMN actor_user_id UUID;
ALTER TABLE delivery_cycles
    ADD CONSTRAINT fk_cycle_actor_user FOREIGN KEY (actor_user_id) REFERENCES users(id) NOT VALID;
-- Replace V9's unnamed replay-fields CHECK (it requires an API-key actor) with a named one that
-- requires exactly one actor. The lookup fails the migration unless exactly one CHECK matches
-- (SELECT ... INTO STRICT: no row is NO_DATA_FOUND, two rows TOO_MANY_ROWS).
DO $$
DECLARE
    old_check TEXT;
BEGIN
    SELECT conname INTO STRICT old_check
    FROM pg_constraint
    WHERE conrelid = 'delivery_cycles'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%actor_api_key_id IS NOT NULL%';
    EXECUTE format('ALTER TABLE delivery_cycles DROP CONSTRAINT %I', old_check);
END
$$;
ALTER TABLE delivery_cycles ADD CONSTRAINT ck_cycle_replay_fields CHECK (
    (cycle_number = 0 AND replay_key IS NULL AND replay_fingerprint IS NULL
        AND actor_api_key_id IS NULL AND actor_user_id IS NULL AND reason IS NULL)
    OR (cycle_number > 0 AND replay_key IS NOT NULL AND replay_key ~ '^[A-Za-z0-9._:-]{1,128}$'
        AND replay_fingerprint IS NOT NULL AND replay_fingerprint ~ '^[a-f0-9]{64}$'
        AND num_nonnulls(actor_api_key_id, actor_user_id) = 1
        AND reason IS NOT NULL AND length(reason) > 0)) NOT VALID;
