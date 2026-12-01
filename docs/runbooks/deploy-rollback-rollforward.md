# Deploy, roll back and roll forward

This is the canonical `deploy-rollback-rollforward` runbook of the remediation plan (rulings X-13
and X-17). It uses the shared seven-section schema. Remediation step R6.3 adds the runbook index
(`docs/runbooks/README.md`) and step R8.6 completes the general deployment, image-rollback and
escalation procedure. This version already holds three binding rules that schema changes in this
release introduced:

- **Signing-secret format 2 (V13, ADR-010):** no build older than V13 may run alongside this build
  once format-2 writes can happen, and the cut-over is forward-only.
- **V14 on a populated `delivery_cycles`:** both manual index steps run before the migration. The
  concurrent `DROP INDEX` step is mandatory.
- **V15 on a populated `deliveries`:** the column, index and constraint steps of section C run
  before the migration; otherwise V15 holds `ACCESS EXCLUSIVE` on `endpoints` and `deliveries`
  for as long as it takes to scan `deliveries`.

All SQL below uses literal values and runs as written in `psql`, connected to the HookRelay
database with the schema owner's role. Statements marked `CONCURRENTLY` cannot run inside a
transaction block: run them in autocommit mode, one at a time.

## Trigger

- A planned deployment of a build that adds Flyway migrations, in particular the first deployment
  of a build that contains `V13__add_signing_secret_format.sql`,
  `V14__replay_audit_and_delivery_scoped_replay_keys.sql` or
  `V15__align_delivery_destination_limit_and_index_endpoint_edits.sql`.
- A failed or degraded deployment for which a rollback is being considered.
- Deliveries delayed with `SIGNING_UNAVAILABLE`, or repeated `LEASE_EXPIRED` releases without
  attempts, during or after a cut-over (see Diagnosis).

## Severity

- Planned deployment: no alert; follow Actions in order.
- Deliveries delayed during a cut-over: warning (same business day), because they are retried and
  not lost while their cycle deadline has not passed.
- An old build serving traffic against format-2 rows, or a migration holding
  `ACCESS EXCLUSIVE` on `delivery_cycles`, `endpoints` or `deliveries`: critical (act now).
  Deliveries stop or dead-letter, and endpoint API requests wait.

## Diagnosis

Applied migrations:

```sql
SELECT version, description, success, installed_on
FROM flyway_schema_history
ORDER BY installed_rank DESC
LIMIT 5;
```

Whether format-2 ciphertexts exist (any row with format 2 makes the cut-over forward-only):

```sql
SELECT signing_secret_format, count(*)
FROM endpoints
WHERE deleted_at IS NULL
GROUP BY signing_secret_format;
```

Queued deliveries by their last error code (`SIGNING_UNAVAILABLE` means an instance could not
decrypt the endpoint's secret; repeated `LEASE_EXPIRED` without attempts is how a pre-remediation
build fails on a format-2 row, section A):

```sql
SELECT last_error_code, count(*)
FROM deliveries
WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
GROUP BY last_error_code;
```

Size of `delivery_cycles` (decides whether the V14 procedure is needed; the estimate needs no scan):

```sql
SELECT reltuples::bigint AS estimated_rows
FROM pg_class
WHERE relname = 'delivery_cycles';
```

State of the two V14 indexes (`indisvalid` must be true for the new one; the old one must be
absent before V14 runs):

```sql
SELECT c.relname, i.indisvalid, i.indisready, pg_get_indexdef(i.indexrelid)
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname IN ('uq_delivery_cycle_replay', 'uq_delivery_cycle_replay_key');
```

Sessions waiting on the tables a migration of this release locks:

```sql
SELECT c.relname, l.pid, l.mode, l.granted, a.state, now() - a.query_start AS running_for
FROM pg_locks l
JOIN pg_class c ON c.oid = l.relation
JOIN pg_stat_activity a ON a.pid = l.pid
WHERE c.relname IN ('delivery_cycles', 'endpoints', 'deliveries')
ORDER BY c.relname, l.granted, running_for DESC;
```

Size of `deliveries` (decides whether the V15 procedure is needed):

```sql
SELECT reltuples::bigint AS estimated_rows, pg_size_pretty(pg_total_relation_size(oid))
FROM pg_class
WHERE relname = 'deliveries';
```

State of the three V15 objects (section C): the column, the index (`indisvalid` must be true) and
the destination CHECK (`convalidated` must be true):

```sql
SELECT format_type(a.atttypid, a.atttypmod) AS type, a.attnotnull,
       pg_get_expr(d.adbin, d.adrelid) AS column_default
FROM pg_attribute a
LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
WHERE a.attrelid = 'endpoints'::regclass AND a.attname = 'url_changed_at' AND NOT a.attisdropped;

SELECT i.indisvalid, pg_get_indexdef(i.indexrelid)
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
WHERE c.relname = 'idx_endpoints_url_changed_at';

SELECT convalidated, pg_get_constraintdef(oid)
FROM pg_constraint
WHERE conrelid = 'deliveries'::regclass AND conname = 'ck_delivery_destination';
```

## Actions

### A. Cut-over to a build with signing-secret format 2 (V13): no old/new overlap

Format 2 binds each AES-GCM ciphertext to its row through additional authenticated data (ADR-010).
A build older than V13 (remediation step R2.3) passes no additional authenticated data and does not
know the `signing_secret_format` column. Format-2 rows are written as soon as any instance of this
build serves an endpoint creation or a secret rotation, or runs the re-encryption job
(`SIGNING_REENCRYPT_ON_STARTUP=true`). From that moment an old instance running at the same time
causes the following:

- **Delayed deliveries.** An old instance's dispatcher that claims a delivery for a format-2
  endpoint fails to decrypt the secret before it starts an attempt, so no attempt is consumed.
  A build without the preflight release (remediation step R1.5), such as the pre-remediation
  `main` build, holds the claim until its lease expires and lease recovery reschedules the
  delivery (`LEASE_EXPIRED`); a build with it releases the claim with `SIGNING_UNAVAILABLE` and
  retries 60 seconds later. Deliveries to endpoints created or rotated during the overlap are
  delayed until an instance of this build claims them; after a full rollback they are never sent
  and dead-letter when their cycle deadline passes.
- **Undecryptable rows.** An old instance that serves `POST /v1/endpoints/{id}/rotate-secret` for a
  format-2 row writes a format-1 ciphertext but leaves `signing_secret_format = 2`. This build then
  cannot decrypt the row: its preflight releases the endpoint's deliveries with
  `SIGNING_UNAVAILABLE` every 60 seconds until the cycle deadline, and the re-encryption job counts
  the row as undecryptable. The customer has already received the new secret, and the only repair
  is another rotation through this build, which issues a different secret.

Endpoints that an old instance creates are written as format 1, which this build reads and the
re-encryption job migrates; they need no action.

The deployment rule is therefore: **once format-2 writes can happen, no instance of a build older
than V13 may run, neither its API nor its dispatcher.** Format-2 writes can happen as soon as an
instance of this build receives API traffic or runs the re-encryption job. Use a stop-start
cut-over:

1. Confirm the target build is the one being deployed and that V13 is in its migration set.
2. Stop every instance of the old build, API and dispatcher, and wait for each shutdown drain to
   finish. A rolling replacement that keeps old instances serving while new ones take traffic is
   not allowed for this release.
3. Apply the migrations: the first instance of this build applies them on startup, or run Flyway
   separately. If `delivery_cycles` is populated, do section B first.
4. Start the instances of this build with `SIGNING_REENCRYPT_ON_STARTUP=false` and route API
   traffic to them.
5. Verify (section Verification). Then follow the ADR-010 operator procedure to migrate format-1
   rows: start one instance with `SIGNING_REENCRYPT_ON_STARTUP=true`, read its report and set the
   flag back to `false`.

New instances may start before step 2 only while they receive no API traffic and the
re-encryption job is off: until then no format-2 row exists, and this build reads format 1.

If an overlap has already happened:

1. Stop every old instance at once.
2. Run the re-encryption job on one instance of this build and read the report. Rows listed as
   undecryptable include every format-2 row that an old instance rotated.
3. Rotate the secret of each listed endpoint through this build and tell the endpoint's owner that
   the secret changed again. Deliveries waiting with `SIGNING_UNAVAILABLE` are sent with the new
   secret on their next try.

### B. V14 on a populated `delivery_cycles`: both index steps are mandatory

V14 replaces V9's project-wide `uq_delivery_cycle_replay` with the per-delivery
`uq_delivery_cycle_replay_key`. The migration runs, in one transaction:

```sql
DROP INDEX IF EXISTS uq_delivery_cycle_replay;
CREATE UNIQUE INDEX IF NOT EXISTS uq_delivery_cycle_replay_key
    ON delivery_cycles (project_id, delivery_id, replay_key)
    WHERE replay_key IS NOT NULL;
```

PostgreSQL holds every lock until the transaction commits, so what V14 blocks depends on which
manual steps ran before it:

| Before V14 | Locks V14 holds on `delivery_cycles` until it commits | Effect |
|---|---|---|
| No manual step | `ACCESS EXCLUSIVE` (the `DROP INDEX`) and `SHARE` (the build) | Every read and write of `delivery_cycles` waits for the whole index build: fan-out inserting cycle 0, terminal transitions closing a cycle, replay. |
| Step 1 only (concurrent `DROP INDEX` skipped) | `ACCESS EXCLUSIVE` (the in-migration `DROP INDEX`) and `SHARE` | The build is a no-op, but the `DROP INDEX` still takes `ACCESS EXCLUSIVE`. It first queues behind every running transaction on `delivery_cycles`, every later read and write queues behind it, and it is held until V14 commits. |
| Steps 1 and 2 | `SHARE` (the no-op `CREATE INDEX IF NOT EXISTS` still locks the table) and `SHARE ROW EXCLUSIVE` (the new foreign keys) | Reads continue; writes wait only for the milliseconds the rest of V14 takes. |

A PostgreSQL 18.7 probe of the three paths (200,000 rows, a concurrent `SELECT` and `INSERT` with
`lock_timeout = '1s'`) confirmed the table: both statements timed out in the first two paths, and
only the `INSERT` timed out in the third. The header of V14 marks step 2 as optional and says the
index statements become no-ops; that is superseded by this runbook. Applied migrations are not
edited (their checksums are part of the migration history), so the correction lives here.

With the application running (the build before V14 neither writes `replay_key` nor relies on
`uq_delivery_cycle_replay`, so both steps are safe under live traffic):

1. Build the new index without blocking writes:

   ```sql
   CREATE UNIQUE INDEX CONCURRENTLY uq_delivery_cycle_replay_key
       ON delivery_cycles (project_id, delivery_id, replay_key)
       WHERE replay_key IS NOT NULL;
   ```

   Check it with the index query from Diagnosis: `indisvalid` must be true and the definition must
   match the columns and predicate above exactly. If the build failed or was cancelled, the index
   stays `INVALID` and V14's `IF NOT EXISTS` would keep it silently. Drop it and build it again:

   ```sql
   DROP INDEX CONCURRENTLY IF EXISTS uq_delivery_cycle_replay_key;
   ```

2. Drop the old index without `ACCESS EXCLUSIVE`. This step is mandatory: skipping it leaves the
   in-migration `DROP INDEX` taking `ACCESS EXCLUSIVE` on `delivery_cycles`.

   ```sql
   DROP INDEX CONCURRENTLY IF EXISTS uq_delivery_cycle_replay;
   ```

   Confirm with the index query from Diagnosis that `uq_delivery_cycle_replay` is gone.

3. Deploy the build that contains V14 (section A applies to the same release). Only now do both
   index statements in V14 find nothing to do.

V14 contains no `CONCURRENTLY` statement on purpose; the Flyway reason is recorded in V12.

### C. V15 on a populated `deliveries`: column, index and constraint before the migration

V15 adds `endpoints.url_changed_at` (the time the endpoint's URL last took its current value; only
a URL change moves it, ADR-019 decision 5a), builds `idx_endpoints_url_changed_at` for endpoint
reconciliation and widens `ck_delivery_destination` to 2,048 bytes (`NOT VALID`, then `VALIDATE
CONSTRAINT`). Each step first looks for its object in its final form and leaves it alone when it
is there:

- the column must be `TIMESTAMPTZ NOT NULL DEFAULT now()`;
- the index must be a valid btree index on `endpoints (url_changed_at) WHERE deleted_at IS NULL`;
- the constraint is compared by its full definition (`pg_get_constraintdef`, PostgreSQL 18's
  text). A constraint with exactly that definition but still `NOT VALID` is only validated. Any
  other definition, V10's or a hand-made one, is replaced.

A column or index of that name with another shape stops the migration with an error that names
this section, because rebuilding it inside the migration could block a populated table. Fix it as
step 1 or step 2 below describes, then deploy again; Flyway rolls the failed migration back.

PostgreSQL holds every lock until the transaction commits, and Flyway runs V15 in one
transaction, so what V15 blocks depends on which steps ran before it. Measured on PostgreSQL 18.7
with 1,000,000 queued deliveries (775 MB, warm cache) and 1,000 endpoints:

| Before V15 | Locks V15 holds until it commits | Effect | Measured |
|---|---|---|---|
| No manual step | `endpoints`: `ACCESS EXCLUSIVE` (the column), `SHARE` (the index build), `SHARE UPDATE EXCLUSIVE` (the comment); then `deliveries`: `ACCESS EXCLUSIVE` (the constraint swap) and `SHARE UPDATE EXCLUSIVE` (`VALIDATE CONSTRAINT`) | Every read and write of `endpoints` and `deliveries` waits for the whole migration: endpoint API requests, fan-out, claims, attempt start and finish, housekeeping. The `ACCESS EXCLUSIVE` requests first queue behind every running transaction on those tables, and every later statement queues behind them. | 78 ms in total, 72 ms of it the `VALIDATE` scan, which grows with `deliveries` |
| Steps 1 to 4 | None on `endpoints` or `deliveries` | Nothing waits. The constraint and index keep their identity (same OIDs). | 4 ms |
| Steps 1 to 3 (no `VALIDATE`) | `deliveries`: `SHARE UPDATE EXCLUSIVE` while V15 validates | Reads and writes continue; only DDL, `VACUUM` and `ANALYZE` on `deliveries` wait. | 70 ms, 66 ms of it the `VALIDATE` scan |

A probe of the first two paths, with a read and a write of each table running with
`lock_timeout = '1s'` while V15's transaction was held open, confirmed the table: all four
statements timed out in the first path and all four succeeded in the second. In the first path a
small database (V8 kept `deliveries` empty until Phase 3) takes milliseconds, which is why V15 may
run unaided there.

With the application running (the build before V15 ignores the new column and index, its endpoint
inserts get the column default and it reads rows by column name, and it already writes only
destinations of at most 2,000 bytes, so every step is safe under live traffic). Run each step in
its own transaction, as shown:

1. Add the column. It has a constant default, so this is a catalog change without a table
   rewrite (1.4 ms measured), but it needs a brief `ACCESS EXCLUSIVE` lock on `endpoints`; the
   lock timeout makes it give up instead of queueing endpoint traffic behind a long transaction.
   Run it again if it times out.

   ```sql
   SET lock_timeout = '2s';
   BEGIN;
   ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ NOT NULL DEFAULT now();
   COMMENT ON COLUMN endpoints.url_changed_at IS
       'When url last took its current value (insert or URL change); drives reconciliation';
   COMMIT;
   ```

2. Build the index without blocking writes:

   ```sql
   CREATE INDEX CONCURRENTLY idx_endpoints_url_changed_at
       ON endpoints (url_changed_at)
       WHERE deleted_at IS NULL;
   ```

   Check it with the V15 state query from Diagnosis: `indisvalid` must be true and the definition
   must match the column and predicate above. If the build failed or was cancelled, the index is
   `INVALID` and V15 stops with an error. Drop it and build it again:

   ```sql
   DROP INDEX CONCURRENTLY IF EXISTS idx_endpoints_url_changed_at;
   ```

3. Swap the constraint without checking existing rows (a catalog change under a brief `ACCESS
   EXCLUSIVE` lock on `deliveries`; run it again if the lock timeout hits):

   ```sql
   SET lock_timeout = '2s';
   BEGIN;
   ALTER TABLE deliveries
       DROP CONSTRAINT ck_delivery_destination,
       ADD CONSTRAINT ck_delivery_destination CHECK (destination_url LIKE 'https://%'
           AND octet_length(destination_url) BETWEEN 9 AND 2048) NOT VALID;
   COMMIT;
   ```

4. Validate it. This scans `deliveries` under `SHARE UPDATE EXCLUSIVE`, so reads and writes
   continue (69 ms measured for 1,000,000 rows). It cannot fail: every row satisfied the old
   2,000-byte bound.

   ```sql
   RESET lock_timeout;
   ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination;
   ```

5. Confirm with the V15 state query from Diagnosis that the column is `timestamp with time zone`,
   not null, default `now()`; the index is valid; and the constraint is validated and reads
   `CHECK (((destination_url ~~ 'https://%'::text) AND ((octet_length(destination_url) >= 9) AND
   (octet_length(destination_url) <= 2048))))`. Then deploy the build that contains V15.

V15 contains no `CONCURRENTLY` statement on purpose; the Flyway reason is recorded in V12.

**Rolling deployment and the URL-change time.** Existing endpoints get the time the column was
added, so for 24 hours after step 1 (or after V15, without the procedure) every endpoint is
inside the reconciliation lookback once. That also covers URL changes that instances of the
previous build make during a rolling deployment, because the previous build does not set
`url_changed_at`. If the previous build kept serving API traffic for more than a day after the
column was added (for example step 1 ran well before the deployment, or after a rollback and a
second roll forward), mark the endpoints it may have changed once the last old instance has
stopped. The statement touches only rows written in the last 24 hours, and its only effect is one
more reconciliation check of those endpoints:

```sql
UPDATE endpoints
SET url_changed_at = updated_at
WHERE deleted_at IS NULL
  AND updated_at > url_changed_at
  AND updated_at >= now() - interval '24 hours';
```

## Verification

- `flyway_schema_history` lists the versions of the deployed build with `success = true`
  (Diagnosis query).
- The index query returns only `uq_delivery_cycle_replay_key`, with `indisvalid = true`.
- The V15 state query returns the column, a valid `idx_endpoints_url_changed_at` and a validated
  2,048-byte `ck_delivery_destination` (section C, step 5).
- No queued delivery waits with `SIGNING_UNAVAILABLE`:

  ```sql
  SELECT count(*)
  FROM deliveries
  WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
    AND last_error_code = 'SIGNING_UNAVAILABLE';
  ```

- After the re-encryption job, the ADR-010 count of rows not yet in format 2 under the current key
  version is zero, apart from rows the report lists as undecryptable, which need a rotation.
- No instance of a build older than V13 is running. How to list running instances depends on the
  host; procedure completed by R8.6.

## Rollback

- **V13 is forward-only once a format-2 row exists.** Before that, the previous build runs against
  the new schema (the column is additive with a default). Check with the format query in
  Diagnosis: if any row has format 2, do not roll back. Roll forward with a fix, because the
  previous build cannot sign for those endpoints and its rotations make rows undecryptable for
  this build (section A). ADR-010 records the same rule.
- **V14 is forward-only.** An older build ignores the new tables and index. Never re-create
  `uq_delivery_cycle_replay` in place; a later forward migration would do that.
- **V15 is forward-only.** The previous build runs against it: it ignores `url_changed_at` and
  `idx_endpoints_url_changed_at`, `destination_url` is `TEXT`, and it re-applies its own
  2,000-byte guards (it skips retargeting and reconciliation to a longer URL and refuses such a
  replay with `409`). Do not drop the column or the index, and never narrow `ck_delivery_destination`
  again in place: rows of 2,001 to 2,048 bytes may exist by then. When rolling forward again after
  more than a day on the previous build, run the URL-change statement at the end of section C.
- Never edit `flyway_schema_history` or an applied migration file to undo a deployment.
- An image rollback (redeploying the previous digest) is allowed only when both rules above allow
  it. The image procedure is completed by R8.6.

## Escalation

Procedure completed by R8.6, which defines on-call routing. Until then: stop the cut-over, keep
every old instance stopped when any format-2 row exists, and involve the maintainer before any
rollback.
