-- Applied to the preview's and a local development database only, never to production: the sink
-- of the capture mail transport (MW-D23). The body is AES-256-GCM ciphertext under the CAPTURE_KEYS
-- ring with AAD 'captured_mail.body|' || id, purged daily, never logged, and read only by the
-- maintainer's tools/waitlist-preview-roundtrip.ts. On production, /api/v1/health answers 503 when
-- this table exists (src/handlers/health.ts), which the post-deploy check (MW.5) relies on.
CREATE TABLE captured_mail (
  id               TEXT    PRIMARY KEY CHECK (length(id) = 36),
  outbox_id        TEXT    NOT NULL CHECK (length(outbox_id) = 36),
  kind             TEXT    NOT NULL CHECK (kind IN ('confirm', 'beta_update')),
  body_ciphertext  BLOB    NOT NULL,
  body_key_version INTEGER NOT NULL CHECK (body_key_version > 0),
  captured_at      INTEGER NOT NULL
) STRICT;
CREATE INDEX captured_mail_captured ON captured_mail (captured_at);
