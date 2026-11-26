-- Signing-secret ciphertext format (remediation step R2.3; audit M-20; ADR-010).
--
-- Format 1 is the legacy AES-256-GCM ciphertext without additional authenticated data. Format 2
-- binds the ciphertext to its row: the GCM additional authenticated data is the 66-byte string
-- "hookrelay.endpoint.signing-secret" || 0x02 || project_id || endpoint_id (UUIDs as 16 big-endian
-- bytes each), so a ciphertext copied onto another endpoint row no longer decrypts. Every existing
-- row reads as format 1; the application writes format 2 from now on, and
-- SigningSecretReencryptionService migrates format-1 rows (and rows under retired keys) in place.
--
-- Locks taken. ADD COLUMN with a constant default is a catalog-only change on PostgreSQL 11 and
-- later (no table rewrite), under a brief ACCESS EXCLUSIVE lock on endpoints. ADD CONSTRAINT ...
-- CHECK holds ACCESS EXCLUSIVE on endpoints for one sequential scan that validates existing rows;
-- endpoints is small (endpoint creation caps a project at 1,000 nondeleted endpoints), so the scan
-- takes milliseconds. COMMENT ON COLUMN takes SHARE UPDATE EXCLUSIVE. No delivery table is touched,
-- so the V8 empty-delivery-history guard does not apply.
--
-- Rollback. The column is additive with a default, so the previous application build still runs
-- against this schema as long as no format-2 row exists. Once format-2 rows exist the previous
-- build cannot decrypt them (it passes no additional authenticated data): roll forward instead.
ALTER TABLE endpoints ADD COLUMN signing_secret_format SMALLINT NOT NULL DEFAULT 1;

ALTER TABLE endpoints ADD CONSTRAINT ck_endpoint_signing_secret_format
    CHECK (signing_secret_format IN (1, 2));

COMMENT ON COLUMN endpoints.signing_secret_format IS
    '1 = AES-256-GCM, no AAD (legacy); 2 = AES-256-GCM with AAD bound to (project_id, endpoint_id)';
