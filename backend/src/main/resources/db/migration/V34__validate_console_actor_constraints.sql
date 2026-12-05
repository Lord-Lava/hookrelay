-- Validates the NOT VALID constraints of V30 to V33 (step A.5 of docs/AUTH_PLAN.md, ADR-031
-- amendment).
--
-- Locks taken. VALIDATE CONSTRAINT takes SHARE UPDATE EXCLUSIVE on the altered table (reads and
-- writes continue; it conflicts only with schema changes, VACUUM FULL and other validations) and
-- ROW SHARE on users for the foreign keys, and scans the table once. Because SHARE UPDATE
-- EXCLUSIVE does not conflict with the running build's reads and writes, holding it on several
-- tables in one transaction cannot deadlock with them (ADR-027 rule 6 concerns conflicting locks).
-- Populated-table safety: one sequential scan per table; delivery_cycles is the largest (bounded
-- by the 30-day retention).
-- Rollback: nothing to undo.
SET LOCAL lock_timeout = '5s';
ALTER TABLE projects VALIDATE CONSTRAINT fk_projects_created_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT fk_api_keys_created_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT fk_api_keys_revoked_by;
ALTER TABLE api_keys VALIDATE CONSTRAINT ck_api_keys_revoker;
ALTER TABLE delivery_cycles VALIDATE CONSTRAINT fk_cycle_actor_user;
ALTER TABLE delivery_cycles VALIDATE CONSTRAINT ck_cycle_replay_fields;
ALTER TABLE delivery_replay_audit_events VALIDATE CONSTRAINT fk_replay_audit_actor_user;
ALTER TABLE delivery_replay_audit_events VALIDATE CONSTRAINT ck_replay_audit_one_actor;
