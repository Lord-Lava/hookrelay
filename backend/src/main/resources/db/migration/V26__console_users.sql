-- Dashboard users (step A.2 of docs/AUTH_PLAN.md, ADR-029). One row per Keycloak subject of realm
-- hookrelay, created on the subject's first console request (UserProvisioningService). Authorization
-- data (memberships) follows in A.3.
--
-- Claims are written monotonically by the access token's issue time: email_claims_iat is the iat of
-- the token whose email, verification flag and name the row holds. An older token never restores an
-- earlier email or a verified flag; a newer one advances the watermark even when its claims match;
-- conflicting claims with an equal iat (Keycloak issues iat in whole seconds) are resolved against
-- live Keycloak, or fail closed (email_verified false, email_claims_conflicted true).
--
-- Locks taken. CREATE TABLE and CREATE INDEX touch only the new, empty table; no existing table is
-- locked. Populated-table safety: not applicable. Rollback: additive; an older build ignores it.
SET LOCAL lock_timeout = '5s';

CREATE TABLE users (
    id UUID PRIMARY KEY,
    identity_provider VARCHAR(16) NOT NULL DEFAULT 'keycloak'
        CHECK (identity_provider = 'keycloak'),
    subject VARCHAR(255) NOT NULL CHECK (length(subject) BETWEEN 1 AND 255),
    email VARCHAR(320),
    email_normalized VARCHAR(320)
        CHECK (email_normalized IS NULL OR email_normalized = lower(email_normalized)),
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    email_claims_iat TIMESTAMPTZ,
    email_claims_conflicted BOOLEAN NOT NULL DEFAULT FALSE,
    deletion_email_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    display_name VARCHAR(120),
    status VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'DELETION_PENDING', 'DELETED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at TIMESTAMPTZ,
    deletion_requested_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT uq_users_subject UNIQUE (identity_provider, subject),
    CONSTRAINT ck_users_email_pair CHECK ((email IS NULL) = (email_normalized IS NULL)),
    CONSTRAINT ck_users_deletion CHECK (
        (status = 'ACTIVE' AND deletion_requested_at IS NULL AND deleted_at IS NULL AND NOT deletion_email_confirmed)
        OR (status = 'DELETION_PENDING' AND deletion_requested_at IS NOT NULL AND deleted_at IS NULL)
        OR (status = 'DELETED' AND deletion_requested_at IS NOT NULL AND deleted_at IS NOT NULL
            AND email IS NULL AND email_claims_iat IS NULL AND NOT email_verified
            AND NOT email_claims_conflicted AND NOT deletion_email_confirmed AND display_name IS NULL))
);
CREATE INDEX idx_users_email_active ON users (email_normalized) WHERE status = 'ACTIVE';
