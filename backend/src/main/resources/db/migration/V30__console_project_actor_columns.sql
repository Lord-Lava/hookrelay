-- Console-managed projects: creating user (step A.5 of docs/AUTH_PLAN.md, ADR-031 amendment).
-- First of five migrations that each lock one existing table (ADR-027 rule 6): V30 projects, V31
-- api_keys, V32 delivery_cycles, V33 delivery_replay_audit_events, V34 validates.
--
-- Locks taken. ADD COLUMN (nullable, no default) takes ACCESS EXCLUSIVE on projects for a catalog
-- change only; ADD CONSTRAINT ... NOT VALID adds the foreign key without a scan (SHARE ROW
-- EXCLUSIVE on users: the previous build writes users only in the console's single-statement user
-- upsert, which locks no other table, so waiting for it forms no cycle). projects is read by every
-- authenticated request (ApiKeyAuthService joins it): the statement waits at most lock_timeout and
-- the migration fails instead of queueing requests behind it; re-run it at a quieter moment
-- (deploy-rollback-rollforward.md). No other existing table is locked.
-- Populated-table safety: no rewrite, no scan; validation follows in V34.
-- Rollback: forward-only and additive; the previous build ignores the columns.
SET LOCAL lock_timeout = '5s';

ALTER TABLE projects
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN updated_at TIMESTAMPTZ;
ALTER TABLE projects
    ADD CONSTRAINT fk_projects_created_by FOREIGN KEY (created_by_user_id) REFERENCES users(id) NOT VALID;
