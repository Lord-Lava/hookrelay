-- Composite tenant key on projects (step A.3, ADR-031): lets organization_audit_events reference a
-- project only within its own organization (the V10 uq_*_project_id pattern).
--
-- Locks taken. ADD CONSTRAINT ... UNIQUE builds a unique index and takes ACCESS EXCLUSIVE on
-- projects for the build; ApiKeyAuthService joins api_keys and projects on every authenticated
-- request and waits for at most the build time. projects holds a few rows per customer, so the
-- build takes milliseconds; lock_timeout bounds the wait for the lock itself.
-- Populated-table safety: (organization_id, id) is unique because id is the primary key.
-- Rollback: additive; an older build ignores the constraint.
SET LOCAL lock_timeout = '5s';

ALTER TABLE projects ADD CONSTRAINT uq_projects_organization_id UNIQUE (organization_id, id);
