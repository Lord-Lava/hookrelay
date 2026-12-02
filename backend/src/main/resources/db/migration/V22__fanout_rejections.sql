-- Durable records of rejected fan-out notifications (remediation step R5.5; audit M-18; ADR-013
-- amendment).
--
-- Before this table a notification the fan-out consumer rejected to the broker DLQ (malformed,
-- oversized, unknown identity, metadata mismatch, historical, unsupported schema version, a
-- persistence invariant failure) left only an unexposed counter, and the DLQ itself is bounded
-- (10,000 messages, oldest dropped first, 7-day TTL; ADR-021 addendum). FanoutConsumer now writes
-- one row here in its own committed transaction BEFORE it rejects the message; when the insert
-- fails the message is left unacknowledged and the consumer pauses, so no reject goes unrecorded.
--
-- Operator data only. No API reads it; a future tenant-facing view must filter by project_id.
-- project_id, outbox_id and event_id are what the notification named: NULL when its body could not
-- be read (MALFORMED, TOO_LARGE, UNSUPPORTED_SCHEMA_VERSION); for UNKNOWN_IDENTITY they are the
-- claimed, unverified values. There are deliberately no foreign keys: a claimed project or event
-- may not exist, and a record must outlive the event it names. Rows never hold a payload, a broker
-- body, SQL or an exception message: detail is an exception class name, and message_id and
-- consumer_instance are short tokens of a safe alphabet; the CHECKs below enforce the shapes.
-- The retention job's rule R7 deletes rows older than hookrelay.retention.fanout-rejection-age
-- (30 days by default) through idx_fanout_rejections_time.
--
-- Locks taken. CREATE TABLE and the two CREATE INDEX statements touch only the new, empty table;
-- no existing table is locked, so ingestion, the publisher, fan-out and delivery keep running.
--
-- Rollback. Additive. A previous build ignores the table.

CREATE TABLE fanout_rejections (
    id UUID PRIMARY KEY,
    project_id UUID,
    outbox_id UUID,
    event_id UUID,
    message_id VARCHAR(80),
    reason VARCHAR(40) NOT NULL,
    detail VARCHAR(200),
    body_bytes INTEGER NOT NULL,
    redelivered BOOLEAN NOT NULL,
    consumer_instance VARCHAR(80) NOT NULL,
    rejected_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_fanout_rejection_reason CHECK (reason IN (
        'MALFORMED', 'TOO_LARGE', 'UNKNOWN_IDENTITY', 'METADATA_MISMATCH', 'HISTORICAL_EVENT',
        'UNSUPPORTED_SCHEMA_VERSION', 'INVARIANT_FAILURE', 'CONTENTION_EXHAUSTED')),
    CONSTRAINT ck_fanout_rejection_detail CHECK (detail ~ '^[A-Za-z0-9_.$]{1,200}$'),
    CONSTRAINT ck_fanout_rejection_message_id CHECK (message_id ~ '^[A-Za-z0-9._:-]{1,80}$'),
    CONSTRAINT ck_fanout_rejection_instance CHECK (consumer_instance ~ '^[A-Za-z0-9._:-]{1,80}$'),
    CONSTRAINT ck_fanout_rejection_body_bytes CHECK (body_bytes >= 0)
);

-- Rule R7 of the retention job and time-ordered operator queries.
CREATE INDEX idx_fanout_rejections_time ON fanout_rejections (rejected_at);

-- The rejections of one event, always queried with its project.
CREATE INDEX idx_fanout_rejections_event ON fanout_rejections (project_id, event_id)
    WHERE project_id IS NOT NULL;
