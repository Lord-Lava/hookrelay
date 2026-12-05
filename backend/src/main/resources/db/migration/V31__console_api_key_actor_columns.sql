-- Console-managed API keys: creating and revoking user (step A.5 of docs/AUTH_PLAN.md, ADR-031
-- amendment). Second of the five one-table migrations of step A.5 (ADR-027 rule 6).
--
-- Locks taken. ADD COLUMN takes ACCESS EXCLUSIVE on api_keys for a catalog change; the NOT VALID
-- constraints need no scan (SHARE ROW EXCLUSIVE on users, as in V30). CREATE INDEX is a
-- transactional build under the same lock (api_keys holds tens of rows per project:
-- milliseconds). Every authenticated request reads api_keys and waits for at most lock_timeout
-- plus the build. A replay transaction of the previous build that has inserted its cycle holds ROW
-- SHARE on api_keys (the key-share check of fk_cycle_actor) until it commits; this migration then
-- waits for it while holding no other table, so the replay finishes first (measured on PostgreSQL
-- 18.7, SchemaUpgradeIntegrationTest). No other existing table is locked.
-- Populated-table safety: no rewrite; the index build reads the table once; if api_keys ever grows
-- large, the R8.6 populated-table procedure (CREATE INDEX CONCURRENTLY in a separate,
-- non-transactional migration) applies.
-- Rollback: forward-only and additive. The previous build ignores the columns; its revocation by
-- SQL (api-key-compromise.md) sets revoked_at only, which ck_api_keys_revoker allows.
SET LOCAL lock_timeout = '5s';

ALTER TABLE api_keys
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN revoked_by_user_id UUID;
ALTER TABLE api_keys
    ADD CONSTRAINT fk_api_keys_created_by FOREIGN KEY (created_by_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT fk_api_keys_revoked_by FOREIGN KEY (revoked_by_user_id) REFERENCES users(id) NOT VALID,
    ADD CONSTRAINT ck_api_keys_revoker CHECK (revoked_by_user_id IS NULL OR revoked_at IS NOT NULL) NOT VALID;
CREATE INDEX IF NOT EXISTS idx_api_keys_project_active
    ON api_keys (project_id, created_at DESC, id DESC) WHERE revoked_at IS NULL;
