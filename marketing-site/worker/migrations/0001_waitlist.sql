-- The waitlist's schema (MARKETING_WEBSITE_PLAN 11.3, ADR-042 decisions 5 to 10). Append-only: a
-- change is a new migration, never an edit of this file (AGENTS.md section 9). Instants are UTC Unix
-- epoch milliseconds (SQLite has no timestamptz). No raw email address, IP address, user agent,
-- token or free text is stored in clear: the address is AES-256-GCM ciphertext beside a keyed HMAC,
-- tokens are SHA-256 hashes, counter subjects are keyed HMACs, and an outbox row's encrypted
-- parameters hold the raw confirmation token only while the row can still be sent.
PRAGMA foreign_keys = ON; -- D1 enforces foreign keys already; kept for the node:sqlite test adapter.

-- The code refuses mutating requests while the schema is below its minimum (MW-D25).
CREATE TABLE schema_version (
  id       INTEGER PRIMARY KEY CHECK (id = 1),
  version  INTEGER NOT NULL CHECK (version > 0)
) STRICT;
INSERT INTO schema_version (id, version) VALUES (1, 1);

CREATE TABLE waitlist_entry (
  id                         TEXT    PRIMARY KEY CHECK (length(id) = 36),
  email_hash                 BLOB    NOT NULL UNIQUE CHECK (length(email_hash) = 32),
  email_hash_version         INTEGER NOT NULL CHECK (email_hash_version > 0),
  email_ciphertext           BLOB    NOT NULL CHECK (length(email_ciphertext) BETWEEN 29 AND 282),
  email_key_version          INTEGER NOT NULL CHECK (email_key_version > 0),
  status                     TEXT    NOT NULL CHECK (status IN ('pending', 'confirmed', 'unsubscribed')),
  locale                     TEXT    NOT NULL DEFAULT 'en' CHECK (locale IN ('en')),
  design_partner_contact     INTEGER NOT NULL DEFAULT 0 CHECK (design_partner_contact IN (0, 1)),
  suppressed                 INTEGER NOT NULL DEFAULT 0 CHECK (suppressed IN (0, 1)),
  manage_epoch               INTEGER NOT NULL DEFAULT 1 CHECK (manage_epoch > 0),
  created_at                 INTEGER NOT NULL CHECK (created_at > 0),
  updated_at                 INTEGER NOT NULL CHECK (updated_at >= created_at),
  confirmed_at               INTEGER,
  unsubscribed_at            INTEGER,
  last_confirmation_sent_at  INTEGER,
  last_request               BLOB    CHECK (last_request IS NULL OR length(last_request) = 16),
  purge_after                INTEGER NOT NULL,
  CHECK (status <> 'confirmed'    OR confirmed_at IS NOT NULL),
  CHECK (status <> 'unsubscribed' OR unsubscribed_at IS NOT NULL),
  CHECK (status <> 'pending'      OR unsubscribed_at IS NULL OR unsubscribed_at < updated_at)
) STRICT;
CREATE INDEX waitlist_entry_purge ON waitlist_entry (purge_after);

-- Consent evidence (ADR-042, MW-Q16). Append-only; deleted only with its entry (erasure, retention)
-- or by the submission that starts a re-join (decision 7).
CREATE TABLE consent_event (
  id                   INTEGER PRIMARY KEY,
  entry_id             TEXT    NOT NULL REFERENCES waitlist_entry (id) ON DELETE CASCADE,
  kind                 TEXT    NOT NULL CHECK (kind IN ('submitted', 'confirmation_sent', 'confirmed',
                                                        'follow_up_saved', 'unsubscribed')),
  notice_version       TEXT    NOT NULL CHECK (length(notice_version) BETWEEN 1 AND 32),
  notice_sha256        BLOB    NOT NULL CHECK (length(notice_sha256) = 32),
  form_version         TEXT    NOT NULL CHECK (length(form_version) BETWEEN 1 AND 32),
  purposes             TEXT    NOT NULL CHECK (purposes IN ('waitlist', 'waitlist+design_partner')),
  channel              TEXT    NOT NULL CHECK (channel IN ('web_form', 'email_link', 'one_click_header', 'system')),
  template_version     TEXT    CHECK (template_version IS NULL OR length(template_version) BETWEEN 1 AND 32),
  provider_message_id  TEXT    CHECK (provider_message_id IS NULL OR length(provider_message_id) <= 128),
  occurred_at          INTEGER NOT NULL CHECK (occurred_at > 0),
  CHECK (kind <> 'confirmation_sent' OR (channel = 'system' AND template_version IS NOT NULL))
) STRICT;
CREATE INDEX consent_event_entry ON consent_event (entry_id, occurred_at);
CREATE TRIGGER consent_event_append_only BEFORE UPDATE ON consent_event
BEGIN SELECT RAISE(ABORT, 'consent_event is append-only'); END;

-- Confirmation tokens: 32 random bytes, base64url in the link fragment; only SHA-256 stored.
-- used_by is the request that used the token, so the rest of that request's batch is guarded on it.
CREATE TABLE confirmation_token (
  token_hash     BLOB    PRIMARY KEY CHECK (length(token_hash) = 32),
  entry_id       TEXT    NOT NULL REFERENCES waitlist_entry (id) ON DELETE CASCADE,
  created_at     INTEGER NOT NULL,
  expires_at     INTEGER NOT NULL CHECK (expires_at > created_at),
  used_at        INTEGER,
  used_by        BLOB    CHECK (used_by IS NULL OR length(used_by) = 16),
  superseded_at  INTEGER,
  CHECK (used_at IS NULL OR superseded_at IS NULL),
  CHECK ((used_at IS NULL) = (used_by IS NULL))
) STRICT;
CREATE UNIQUE INDEX confirmation_token_one_live ON confirmation_token (entry_id)
  WHERE used_at IS NULL AND superseded_at IS NULL;
CREATE INDEX confirmation_token_expiry ON confirmation_token (expires_at);

-- Follow-up token: lets the confirmation page submit the optional questions once, for one hour.
CREATE TABLE follow_up_token (
  token_hash  BLOB    PRIMARY KEY CHECK (length(token_hash) = 32),
  entry_id    TEXT    NOT NULL REFERENCES waitlist_entry (id) ON DELETE CASCADE,
  expires_at  INTEGER NOT NULL,
  used_at     INTEGER,
  used_by     BLOB    CHECK (used_by IS NULL OR length(used_by) = 16),
  CHECK ((used_at IS NULL) = (used_by IS NULL))
) STRICT;
CREATE INDEX follow_up_token_expiry ON follow_up_token (expires_at);

-- Enumerated qualification answers only; no free text (11.0).
CREATE TABLE follow_up_answer (
  entry_id         TEXT    PRIMARY KEY REFERENCES waitlist_entry (id) ON DELETE CASCADE,
  form_version     TEXT    NOT NULL CHECK (length(form_version) BETWEEN 1 AND 32),
  use_case         TEXT    CHECK (use_case IS NULL OR use_case IN
                     ('add_outgoing_webhooks', 'replace_in_house', 'notify_partners', 'exploring')),
  monthly_volume   TEXT    CHECK (monthly_volume IS NULL OR monthly_volume IN
                     ('not_live', 'lt_100k', '100k_1m', '1m_10m', 'gt_10m')),
  receiver_region  TEXT    CHECK (receiver_region IS NULL OR receiver_region IN
                     ('india', 'asia_other', 'europe', 'north_america', 'mixed', 'unknown')),
  answered_at      INTEGER NOT NULL
) STRICT;

-- Transactional outbox for every waitlist mail. params_ciphertext (AAD 'email_outbox.params|' || id)
-- holds the raw confirmation token of a confirm mail while the row can still be sent; it is wiped at
-- the terminal state. lease_token fences every outcome write.
CREATE TABLE email_outbox (
  id                   TEXT    PRIMARY KEY CHECK (length(id) = 36),
  entry_id             TEXT    NOT NULL REFERENCES waitlist_entry (id) ON DELETE CASCADE,
  kind                 TEXT    NOT NULL CHECK (kind IN ('confirm', 'beta_update')),
  template_version     TEXT    NOT NULL CHECK (length(template_version) BETWEEN 1 AND 32),
  status               TEXT    NOT NULL CHECK (status IN ('pending', 'sending', 'sent', 'failed', 'cancelled')),
  attempts             INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 40),
  next_attempt_at      INTEGER NOT NULL,
  lease_until          INTEGER,
  lease_token          BLOB    CHECK (lease_token IS NULL OR length(lease_token) = 16),
  give_up_at           INTEGER NOT NULL,
  params_ciphertext    BLOB,
  params_key_version   INTEGER,
  provider_message_id  TEXT    CHECK (provider_message_id IS NULL OR length(provider_message_id) <= 128),
  last_error_code      TEXT    CHECK (last_error_code IS NULL OR last_error_code IN
                           ('provider_unavailable', 'rate_limited', 'budget_exhausted', 'rejected_permanent',
                            'timeout', 'entry_gone', 'suppressed', 'withdrawn', 'restore_cancelled', 'internal_error')),
  created_at           INTEGER NOT NULL,
  completed_at         INTEGER,
  CHECK ((status IN ('sent', 'failed', 'cancelled')) = (completed_at IS NOT NULL)),
  CHECK (status IN ('pending', 'sending') OR params_ciphertext IS NULL),
  CHECK ((params_ciphertext IS NULL) = (params_key_version IS NULL)),
  CHECK ((status = 'sending') = (lease_until IS NOT NULL AND lease_token IS NOT NULL))
) STRICT;
CREATE INDEX email_outbox_due ON email_outbox (next_attempt_at) WHERE status IN ('pending', 'sending');
CREATE INDEX email_outbox_entry ON email_outbox (entry_id);

-- Idempotency of POST /api/v1/waitlist. key_hash and fingerprint are keyed HMACs (the fingerprint
-- of the canonical request without the challenge token), so the record stores no address.
CREATE TABLE idempotency_record (
  key_hash     BLOB    PRIMARY KEY CHECK (length(key_hash) = 32),
  fingerprint  BLOB    NOT NULL CHECK (length(fingerprint) = 32),
  request_id   BLOB    NOT NULL CHECK (length(request_id) = 16),
  created_at   INTEGER NOT NULL,
  expires_at   INTEGER NOT NULL
) STRICT;
CREATE INDEX idempotency_record_expiry ON idempotency_record (expires_at);

-- Strict counters (the rate-limit binding is approximate per location). Subjects are keyed HMACs,
-- never raw values. global_send_hour buckets are summed over a rolling 24 hours and global_send_day
-- buckets over a rolling 31 days, counted at send time.
CREATE TABLE rate_counter (
  scope         TEXT    NOT NULL CHECK (scope IN ('email_send_day', 'ip_submit_hour', 'prefix_submit_day',
                                                  'global_submit_hour', 'ip_manage_hour',
                                                  'global_send_hour', 'global_send_day')),
  bucket        BLOB    NOT NULL CHECK (length(bucket) = 32),
  window_start  INTEGER NOT NULL,
  count         INTEGER NOT NULL CHECK (count >= 0),
  last_request  BLOB    CHECK (last_request IS NULL OR length(last_request) = 16),
  expires_at    INTEGER NOT NULL,
  PRIMARY KEY (scope, bucket, window_start)
) STRICT, WITHOUT ROWID;
CREATE INDEX rate_counter_expiry ON rate_counter (expires_at);

-- The mandatory hash-only withdrawal ledger (ADR-042 decision 10): the address hash, its version,
-- the kind and the row's time only. An 'erased' or 'unsubscribed' row applies to entries created
-- before recorded_at; a 'suppressed' row to every entry of its address.
CREATE TABLE withdrawal_ledger (
  email_hash          BLOB    NOT NULL CHECK (length(email_hash) = 32),
  email_hash_version  INTEGER NOT NULL CHECK (email_hash_version > 0),
  kind                TEXT    NOT NULL CHECK (kind IN ('erased', 'unsubscribed', 'suppressed')),
  recorded_at         INTEGER NOT NULL,
  expires_at          INTEGER NOT NULL CHECK (expires_at > recorded_at),
  PRIMARY KEY (email_hash, email_hash_version, kind)
) STRICT, WITHOUT ROWID;
CREATE INDEX withdrawal_ledger_expiry ON withdrawal_ledger (expires_at);

-- First-party funnel: daily aggregates only, no identifiers, no per-entry source (MW-Q07).
CREATE TABLE funnel_daily (
  day     TEXT    NOT NULL CHECK (day GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'),
  step    TEXT    NOT NULL CHECK (step IN ('submitted', 'confirmation_sent', 'confirmed', 'follow_up_saved',
                                           'unsubscribed', 'erased', 'rejected_challenge', 'rejected_rate',
                                           'rejected_invalid')),
  count   INTEGER NOT NULL CHECK (count >= 0),
  PRIMARY KEY (day, step)
) STRICT, WITHOUT ROWID;
