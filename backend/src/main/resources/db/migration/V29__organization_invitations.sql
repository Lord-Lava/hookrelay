-- Organization invitations (step A.4 of docs/AUTH_PLAN.md, ADR-030 amendment). Only the SHA-256 of
-- the token is stored; the token itself is shown once, in the creating response.
--
-- Locks taken. CREATE TABLE with foreign keys takes SHARE ROW EXCLUSIVE on organizations and users
-- for the catalog change only (no row is scanned); the indexes are built on the new, empty table.
-- The previous build neither reads nor writes organization_invitations.
-- Populated-table safety: the table is new and empty.
-- Rollback: additive; an older build ignores the table.
SET LOCAL lock_timeout = '5s';

CREATE TABLE organization_invitations (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id),
    email_normalized VARCHAR(320) NOT NULL
        CHECK (email_normalized = lower(email_normalized) AND email_normalized LIKE '_%@_%'),
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'admin', 'developer', 'viewer')),
    token_hash CHAR(64) NOT NULL CHECK (token_hash ~ '^[a-f0-9]{64}$'),
    created_by_user_id UUID NOT NULL REFERENCES users(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    accepted_by_user_id UUID REFERENCES users(id),
    revoked_at TIMESTAMPTZ,
    revoked_by_user_id UUID REFERENCES users(id),
    CONSTRAINT uq_invitation_token UNIQUE (token_hash),
    CONSTRAINT ck_invitation_expiry CHECK (expires_at > created_at),
    CONSTRAINT ck_invitation_single_outcome CHECK (accepted_at IS NULL OR revoked_at IS NULL),
    CONSTRAINT ck_invitation_accepted_pair CHECK ((accepted_at IS NULL) = (accepted_by_user_id IS NULL)),
    CONSTRAINT ck_invitation_revoked_pair CHECK ((revoked_at IS NULL) = (revoked_by_user_id IS NULL))
);
-- At most one open invitation per organization and email (expired ones are revoked on re-invite).
CREATE UNIQUE INDEX uq_invitation_open_email
    ON organization_invitations (organization_id, email_normalized)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;
CREATE INDEX idx_invitations_org_created
    ON organization_invitations (organization_id, created_at DESC, id DESC);
CREATE INDEX idx_invitations_closed ON organization_invitations (coalesce(accepted_at, revoked_at, expires_at));
CREATE INDEX idx_invitations_open_address ON organization_invitations (email_normalized, organization_id)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;
