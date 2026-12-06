-- Console rate limits (step A.8 of docs/AUTH_PLAN.md, ADR-030 and ADR-029 amendments). Fixed
-- windows, one row per user (console_request_limits) or per (action, subject)
-- (console_action_limits); the subjects are authenticated IDs, never attacker-chosen strings (the
-- V7 pattern). ConsoleRateLimiter and ConsoleActionLimiter run one upsert per charge that reads the
-- database clock once; retention rule R10 deletes rows whose window ended more than one day ago.
-- console_action_limits.subject_id has no foreign key: the subject is a user, an organization or a
-- project, depending on the action.
--
-- Locks taken. CREATE TABLE with a foreign key takes SHARE ROW EXCLUSIVE on users for the catalog
-- change only (no row is scanned); it can wait only for the previous build's single-statement user
-- upsert, never for a transaction that also writes another table this migration locks (ADR-027
-- rule 6). The previous build neither reads nor writes either table.
-- Populated-table safety: both tables are new and empty.
-- Rollback: additive; an older build ignores the tables.
SET LOCAL lock_timeout = '5s';

CREATE TABLE console_request_limits (
    user_id UUID PRIMARY KEY REFERENCES users(id),
    window_end TIMESTAMPTZ NOT NULL,
    requests INTEGER NOT NULL CHECK (requests > 0)
);

CREATE TABLE console_action_limits (
    action VARCHAR(32) NOT NULL CHECK (action ~ '^[a-z][a-z-]{2,31}$'),
    subject_id UUID NOT NULL,
    window_end TIMESTAMPTZ NOT NULL,
    count INTEGER NOT NULL CHECK (count > 0),
    PRIMARY KEY (action, subject_id)
);
