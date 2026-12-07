-- Organizations get members, roles and an audit log (step A.3, ADR-030, ADR-031).
--
-- Locks taken. ALTER TABLE organizations ADD COLUMN (nullable, no default) and ADD CONSTRAINT
-- FOREIGN KEY take ACCESS EXCLUSIVE on organizations for a catalog change; the foreign keys are
-- validated against the new all-NULL columns, a scan of a small table. SHARE ROW EXCLUSIVE on users
-- and projects for the new tables' foreign keys (the previous build writes neither organizations
-- nor projects, so ADR-027 rule 6 holds). ApiKeyAuthService reads api_keys and projects, not organizations, so
-- ingestion does not wait. The new tables are empty.
-- Populated-table safety: organizations holds one row per customer; the scan is short.
-- Rollback: forward-only and additive; an older build ignores the new columns, tables, function and
-- triggers. Existing organizations have no members; they keep working through API keys and get an
-- owner through docs/identity-operations.md.
SET LOCAL lock_timeout = '5s';

ALTER TABLE organizations
    ADD COLUMN created_by_user_id UUID,
    ADD COLUMN updated_at TIMESTAMPTZ,
    ADD COLUMN deactivated_at TIMESTAMPTZ,
    ADD COLUMN deactivated_by_user_id UUID;
ALTER TABLE organizations
    ADD CONSTRAINT fk_organizations_created_by
        FOREIGN KEY (created_by_user_id) REFERENCES users(id),
    ADD CONSTRAINT fk_organizations_deactivated_by
        FOREIGN KEY (deactivated_by_user_id) REFERENCES users(id),
    ADD CONSTRAINT ck_organizations_deactivation
        CHECK (deactivated_by_user_id IS NULL OR deactivated_at IS NOT NULL);

CREATE TABLE organization_memberships (
    organization_id UUID NOT NULL REFERENCES organizations(id),
    user_id UUID NOT NULL REFERENCES users(id),
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'admin', 'developer', 'viewer')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by_user_id UUID REFERENCES users(id),
    PRIMARY KEY (organization_id, user_id)
);
CREATE INDEX idx_memberships_user ON organization_memberships (user_id, organization_id);
CREATE INDEX idx_memberships_org_created
    ON organization_memberships (organization_id, created_at, user_id);

-- Last-owner invariant (decision D-A10): checked at commit, so an ownership transfer (promote B,
-- then demote A) can run in one transaction in either order. Only a change that can remove an owner
-- fires it, including moving an owner to another organization. A deactivated organization may lose its owners (A.7).
-- The trigger first locks the organization row. Without it, two transactions that each demote a
-- different owner of a two-owner organization could both pass their deferred checks under READ
-- COMMITTED (write skew). With it, the second committer waits for the first; its next query takes
-- a new snapshot after the wait, sees the first demotion and raises. The service path already holds
-- this lock (H.2), so the trigger's lock is a no-op there and the lock order (organizations before
-- memberships) is unchanged; it protects SQL run directly (operator procedures, H.7).
-- The message names the constraint as well: the JDBC driver is a runtime-only dependency, and the
-- message is what reaches the application's exception (ApiExceptionHandler maps it to 409).
CREATE FUNCTION hookrelay_require_organization_owner() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    affected_ids UUID[];
BEGIN
    affected_ids := ARRAY[OLD.organization_id];
    IF TG_OP = 'UPDATE' THEN
        affected_ids := array_append(affected_ids, NEW.organization_id);
    END IF;
    -- Lock all affected organization rows in ascending ID order, then check both.
    PERFORM 1 FROM organizations WHERE id = ANY(affected_ids) ORDER BY id FOR NO KEY UPDATE;
    IF EXISTS (SELECT 1 FROM organizations o
               WHERE o.id = ANY(affected_ids) AND o.deactivated_at IS NULL
                 AND NOT EXISTS (SELECT 1 FROM organization_memberships m
                                 WHERE m.organization_id = o.id AND m.role = 'owner')) THEN
        RAISE EXCEPTION 'affected organization would have no owner (ck_organization_has_owner)'
            USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_organization_has_owner';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER trg_organization_has_owner
    AFTER UPDATE OF role, organization_id OR DELETE ON organization_memberships
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.role = 'owner')
    EXECUTE FUNCTION hookrelay_require_organization_owner();

CREATE TABLE organization_audit_events (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    project_id UUID,
    actor_type VARCHAR(16) NOT NULL CHECK (actor_type IN ('USER', 'OPERATOR', 'SYSTEM')),
    actor_user_id UUID REFERENCES users(id),
    action VARCHAR(48) NOT NULL CHECK (action ~ '^[A-Z][A-Z_]{2,47}$'),
    target_type VARCHAR(24) NOT NULL CHECK (target_type ~ '^[A-Z][A-Z_]{2,23}$'),
    target_id UUID,
    details JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(details) = 'object' AND octet_length(details::text) <= 2048),
    request_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_audit_actor CHECK ((actor_type = 'USER') = (actor_user_id IS NOT NULL)),
    -- A project can only be named within its own organization (composite tenant key; MATCH SIMPLE
    -- skips the check when project_id is NULL).
    CONSTRAINT fk_org_audit_project FOREIGN KEY (organization_id, project_id)
        REFERENCES projects (organization_id, id)
);
CREATE INDEX idx_org_audit_org_created
    ON organization_audit_events (organization_id, created_at DESC, id DESC);
CREATE INDEX idx_org_audit_created ON organization_audit_events (created_at);

-- Append-only (ADR-031): only the retention purge, which sets hookrelay.audit_purge for its own
-- transaction, may delete; nothing may update.
CREATE FUNCTION hookrelay_forbid_audit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' AND current_setting('hookrelay.audit_purge', true) = 'on' THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'organization_audit_events is append-only' USING ERRCODE = 'insufficient_privilege';
END
$$;
CREATE TRIGGER trg_org_audit_append_only
    BEFORE UPDATE OR DELETE ON organization_audit_events
    FOR EACH ROW EXECUTE FUNCTION hookrelay_forbid_audit_mutation();
