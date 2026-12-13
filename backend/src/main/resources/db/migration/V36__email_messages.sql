-- Transactional email outbox (docs/EMAIL_PLAN.md Section 6.1, decision D-E07; ADR-041). One row per
-- recipient and message. The business action inserts the row in its own transaction; the dispatch
-- loop claims due rows with FOR UPDATE SKIP LOCKED and a lease, sends outside any transaction and
-- records the outcome fenced on the lease owner and the attempt.
--
-- The rendered envelope (from, reply-to, recipient, subject, text, HTML, tags) is stored only as
-- AES-256-GCM ciphertext bound to the row's ID (AAD domain hookrelay.notification.email-content,
-- EmailContentCipher) and wiped in the statement that makes the row terminal, together with the
-- invitation token's hash. The table never holds a plaintext token or link. Every time column is
-- written from the application's clock (D-E30), not now(); expires_at is written by the insert only
-- and never updated (requirement R4).
--
-- Locks taken. CREATE TABLE with foreign keys takes SHARE ROW EXCLUSIVE on organizations and users
-- for the catalog change only (no row is scanned): it blocks organization creation, deactivation and
-- user provisioning for the duration of this short migration only, and waits only for the previous
-- build's single-statement writes of those tables (ADR-027 rule 6). The previous build neither reads
-- nor writes email_messages.
-- Populated-table safety: the table is new and empty; its indexes are built on an empty table.
-- Rollback: additive; an older build ignores the table.
SET LOCAL lock_timeout = '5s';

CREATE TABLE email_messages (
    id UUID PRIMARY KEY,
    kind VARCHAR(48) NOT NULL CHECK (kind ~ '^[A-Z][A-Z0-9_]{2,47}$'),
    template_version SMALLINT NOT NULL CHECK (template_version > 0),
    -- NULL only for the user-level kind ACCOUNT_DELETION_REQUESTED.
    organization_id UUID REFERENCES organizations(id),
    -- NULL for the invitation kinds, whose recipient is an address and not yet a user.
    recipient_user_id UUID REFERENCES users(id),
    -- Lower case. NULL only on terminal rows: after the erasure of a deleted user's address
    -- (docs/EMAIL_PLAN.md Section 14.2), and on rows cancelled at enqueue while email is disabled.
    recipient_address VARCHAR(320)
        CHECK (recipient_address IS NULL
               OR (recipient_address = lower(recipient_address) AND recipient_address LIKE '_%@_%')),
    subject_type VARCHAR(24) NOT NULL CHECK (subject_type ~ '^[A-Z][A-Z_]{2,23}$'),
    -- No foreign key: deleting a closed invitation, an API key or an endpoint never waits for mail.
    subject_id UUID NOT NULL,
    -- Invitation kinds: the token's SHA-256 (the value organization_invitations.token_hash holds),
    -- compared at send time so a replaced token is never mailed. NULL for every other kind.
    subject_fingerprint CHAR(64) CHECK (subject_fingerprint ~ '^[a-f0-9]{64}$'),
    -- <KIND>:<invitationId> for invitation kinds; <KIND>:<eventId>:<recipient> otherwise (D-E29).
    dedupe_key VARCHAR(160) NOT NULL,
    -- The kind's rank under a constrained budget, 1 first (D-E46).
    priority SMALLINT NOT NULL CHECK (priority BETWEEN 1 AND 9),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED', 'SENT', 'FAILED', 'CANCELLED')),
    content_ciphertext BYTEA CHECK (octet_length(content_ciphertext) <= 65536),
    content_nonce BYTEA CHECK (octet_length(content_nonce) = 12),
    content_key_version VARCHAR(32) CHECK (content_key_version ~ '^[A-Za-z0-9_-]{1,32}$'),
    -- attempts: provider requests made (observability only). retry_step: counted failures, the
    -- backoff exponent (D-E09) and what the safety stop retry.max-attempts bounds (D-E66).
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    retry_step INTEGER NOT NULL DEFAULT 0 CHECK (retry_step >= 0),
    available_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    locked_by VARCHAR(80),
    locked_until TIMESTAMPTZ,
    last_error_code VARCHAR(48) CHECK (last_error_code ~ '^[A-Z][A-Z0-9_]{2,47}$'),
    provider VARCHAR(16) CHECK (provider IN ('resend', 'capture')),
    provider_message_id VARCHAR(128),
    request_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    terminal_at TIMESTAMPTZ,
    -- Set by the erasure of docs/EMAIL_PLAN.md Section 14.2 on a row it found SENDING (its worker
    -- owns it): the terminal transition then clears the address, and a row that goes back to
    -- waiting is never claimed again but cancelled RECIPIENT_DELETED by the next tick.
    erasure_pending BOOLEAN NOT NULL DEFAULT false,
    -- Whether any of the row's provider requests may have been accepted without an answer saying
    -- so: set by lease recovery of a SENDING row and by a response timeout, a total-deadline abort,
    -- a connection lost after it was set up or an unexpected failure after the request. Set-only:
    -- no later answer clears it, because none says anything about that earlier request. A FAILED or
    -- CANCELLED row with it counts against the sending budget (docs/EMAIL_PLAN.md Section 7.5).
    outcome_unknown BOOLEAN NOT NULL DEFAULT false,
    CONSTRAINT uq_email_messages_dedupe UNIQUE (dedupe_key),
    -- Only waiting rows must be due before they expire; a terminal or sending row may be past it.
    CONSTRAINT ck_email_expiry CHECK (
        state NOT IN ('PENDING', 'RETRY_SCHEDULED') OR expires_at > available_at),
    -- Waiting and sending rows hold their content; terminal rows never do.
    CONSTRAINT ck_email_content CHECK (
        (state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED'))
            = (content_ciphertext IS NOT NULL AND content_nonce IS NOT NULL
               AND content_key_version IS NOT NULL)),
    CONSTRAINT ck_email_address CHECK (
        recipient_address IS NOT NULL OR state IN ('SENT', 'FAILED', 'CANCELLED')),
    CONSTRAINT ck_email_lease CHECK (
        (state = 'SENDING') = (locked_by IS NOT NULL AND locked_until IS NOT NULL)),
    CONSTRAINT ck_email_terminal CHECK (
        (state IN ('SENT', 'FAILED', 'CANCELLED')) = (terminal_at IS NOT NULL)),
    CONSTRAINT ck_email_sent CHECK ((state = 'SENT') = (sent_at IS NOT NULL)),
    CONSTRAINT ck_email_erasure CHECK (
        NOT erasure_pending OR state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED')),
    -- Invitation rows hold the token's hash while they wait or send; it is cleared at the terminal
    -- transition (requirement R8). Other kinds never hold one.
    CONSTRAINT ck_email_fingerprint CHECK (
        (subject_type <> 'INVITATION' AND subject_fingerprint IS NULL)
        OR (subject_type = 'INVITATION'
            AND (subject_fingerprint IS NOT NULL OR state IN ('SENT', 'FAILED', 'CANCELLED'))))
);

-- The claim: due waiting rows by priority, then due order (partial, so terminal rows cost nothing).
CREATE INDEX idx_email_messages_due ON email_messages (priority, available_at, created_at)
    WHERE state IN ('PENDING', 'RETRY_SCHEDULED');
-- The sending budget: SENT rows by send time (docs/EMAIL_PLAN.md Section 7.5), and FAILED or
-- CANCELLED rows one of whose requests may have been accepted (outcome_unknown) by terminal time;
-- the predicate is EmailMessageRepository.BUDGET_COUNTED_UNSENT's.
CREATE INDEX idx_email_messages_sent ON email_messages (sent_at) WHERE state = 'SENT';
CREATE INDEX idx_email_messages_outcome_unknown ON email_messages (terminal_at)
    WHERE state IN ('FAILED', 'CANCELLED') AND outcome_unknown;
-- Lease recovery, and the SENDING rows the budget counts as reserved.
CREATE INDEX idx_email_messages_sending ON email_messages (locked_until) WHERE state = 'SENDING';
-- The waiting rows with an unknown outcome the budget reserves as well, and the claim's first part,
-- which takes them in the claim order; the predicate is
-- EmailMessageRepository.BUDGET_RESERVED_WAITING's.
CREATE INDEX idx_email_messages_waiting_outcome_unknown
    ON email_messages (priority, available_at, created_at)
    WHERE state IN ('PENDING', 'RETRY_SCHEDULED') AND outcome_unknown;
-- Expiry of overdue rows.
CREATE INDEX idx_email_messages_open_expiry ON email_messages (expires_at)
    WHERE state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED');
-- Status per invitation (organization-scoped) and transactional cancellation by subject.
CREATE INDEX idx_email_messages_subject
    ON email_messages (organization_id, subject_type, subject_id, created_at DESC);
-- The caps of docs/EMAIL_PLAN.md Section 15: security mails per organization, invitation mails
-- per address.
CREATE INDEX idx_email_messages_org_created ON email_messages (organization_id, created_at);
CREATE INDEX idx_email_messages_invitation_address ON email_messages (recipient_address)
    WHERE subject_type = 'INVITATION' AND recipient_address IS NOT NULL;
-- Retention rule R11 and erasure.
CREATE INDEX idx_email_messages_terminal ON email_messages (terminal_at)
    WHERE terminal_at IS NOT NULL;
CREATE INDEX idx_email_messages_recipient_user ON email_messages (recipient_user_id)
    WHERE recipient_user_id IS NOT NULL;
-- Rows whose erasure waits for their worker (a handful at most).
CREATE INDEX idx_email_messages_erasure_pending ON email_messages (id) WHERE erasure_pending;
