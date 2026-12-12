# Deploy, roll back and roll forward

This is the canonical `deploy-rollback-rollforward` runbook of the remediation plan (rulings X-13
and X-17). It uses the shared seven-section schema. Remediation step R6.3 adds the runbook index
(`docs/runbooks/README.md`) and step R8.6 added the general
[deployment, rollback and roll-forward procedure](#rollback-and-roll-forward-procedure) to Actions. It also holds three binding rules that schema changes in this
release introduced:

- **Signing-secret format 2 (V13, ADR-010):** no build older than V13 may run alongside this build
  once format-2 writes can happen, and the cut-over is forward-only.
- **V14 on a populated `delivery_cycles`:** both manual index steps run before the migration. The
  concurrent `DROP INDEX` step is mandatory.
- **V15 and V16 on a populated database:** the constraint, column and index steps of section C
  run before the migrations. Otherwise V15 holds `ACCESS EXCLUSIVE` on `deliveries` for as long as
  it takes to scan `deliveries`, and V16 holds `ACCESS EXCLUSIVE` on `endpoints`.
- **V15 and V16 never run in one transaction.** Together they would deadlock with the previous
  build during a rolling deployment (section C).

All SQL below uses literal values and runs as written in `psql`, connected to the HookRelay
database with the schema owner's role. Statements marked `CONCURRENTLY` cannot run inside a
transaction block: run them in autocommit mode, one at a time.

## Trigger

- A planned deployment of a build that adds Flyway migrations, in particular the first deployment
  of a build that contains `V13__add_signing_secret_format.sql`,
  `V14__replay_audit_and_delivery_scoped_replay_keys.sql`,
  `V15__align_delivery_destination_limit.sql` or `V16__add_endpoint_url_change_time.sql`.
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

Size of `deliveries` (decides whether the procedure of section C is needed):

```sql
SELECT reltuples::bigint AS estimated_rows, pg_size_pretty(pg_total_relation_size(oid))
FROM pg_class
WHERE relname = 'deliveries';
```

State of the V15 and V16 objects (section C): the column and the index of V16 (`indisvalid` must
be true), and the destination CHECK of V15 (`convalidated` must be true):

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
  `SIGNING_UNAVAILABLE` every 60 seconds until the cycle deadline. If the old and new builds use
  different `SIGNING_KEY_VERSION` labels, the re-encryption job selects and counts the row as
  undecryptable; if both builds use the same `SIGNING_KEY_VERSION`, the damaged row still carries
  `signing_secret_format = 2` and the current `signing_secret_key_version`, so the job's pending
  query (`signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM <current>`)
  skips it and reports `undecryptable = 0`. Read-only verification (`SIGNING_VERIFY_ON_STARTUP=true`,
  calling `SigningSecretReencryptionService.verifyAll`) decrypts every active row regardless of
  format or key version and names every damaged endpoint directly without touching the database.
  The customer has already received the new secret, and the only repair is another rotation through
  this build, which issues a different secret.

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
2. On one instance of this build, run read-only secret verification with
   `SIGNING_VERIFY_ON_STARTUP=true` (you may set `SIGNING_REENCRYPT_ON_STARTUP=true` in the same
   startup to migrate remaining format-1 rows first; `SigningSecretVerificationRunner` is ordered
   after `SigningSecretReencryptionRunner`). Read the exact verification summary line in the startup
   log:
   - Healthy fleet: `Signing secret verification finished: scanned=<N>, undecryptable=0`
   - Damaged rows found: `Signing secret verification finished: scanned=<N>, undecryptable=<M>, first undecryptable endpoint ids=[...]; rotate these endpoints' secrets`
   Each failing row also emits a WARN line:
   `Signing secret verification failed for endpoint <id> (key version <version>, format <format>, <exception>)`
   (Use those per-row WARN lines if more than 100 endpoints fail and exceed the summary's first
   100 IDs.)
3. Fallbacks (use only if startup verification could not complete—for instance if it logged
   `Signing secret verification stopped (<exception>)`—or to cross-check deliveries already stuck):
   - List every nondeleted endpoint rotated during the overlap window (note this over-reports healthy
     rotations too, so do not rotate blindly if verification succeeded) and any endpoint failing
     preflight with `SIGNING_UNAVAILABLE`:

     ```sql
     SELECT DISTINCT e.id, e.project_id, e.signing_secret_format, e.signing_secret_key_version,
            a.created_at AS rotated_at
     FROM endpoint_audit_events a
     JOIN endpoints e ON e.project_id = a.project_id AND e.id = a.endpoint_id
     WHERE a.action = 'SECRET_ROTATED'
       AND a.created_at >= '2026-12-04T00:00:00Z'
       AND e.deleted_at IS NULL
     ORDER BY a.created_at;

     SELECT DISTINCT project_id, endpoint_id
     FROM deliveries
     WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
       AND last_error_code = 'SIGNING_UNAVAILABLE';
     ```

   - Alternatively, to make `reencryptPending` decrypt-check every nondeleted row (including
     current-key format-2 rows), follow the ADR-010 key-rotation procedure with a new
     `SIGNING_KEY_VERSION` (retaining the previous key under `hookrelay.signing.decryption-keys`).
4. Rotate the secret of **only** the undecryptable endpoints listed in step 2 (or confirmed via a
   fallback in step 3) through this build and tell each endpoint's owner that the secret changed
   again. Deliveries waiting with `SIGNING_UNAVAILABLE` are sent with the new secret on their next
   try.
5. Re-run one instance with `SIGNING_VERIFY_ON_STARTUP=true` until its log confirms
   `Signing secret verification finished: scanned=<N>, undecryptable=0`, then set
   `SIGNING_VERIFY_ON_STARTUP=false` and `SIGNING_REENCRYPT_ON_STARTUP=false`.

### B. V14 on a populated `delivery_cycles`: both index steps are mandatory

V14 replaces V9's project-wide `uq_delivery_cycle_replay` with the per-delivery
`uq_delivery_cycle_replay_key`. The migration runs, in one transaction:

```sql-ddl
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

   ```sql-ddl
   CREATE UNIQUE INDEX CONCURRENTLY uq_delivery_cycle_replay_key
       ON delivery_cycles (project_id, delivery_id, replay_key)
       WHERE replay_key IS NOT NULL;
   ```

   Check it with the index query from Diagnosis: `indisvalid` must be true and the definition must
   match the columns and predicate above exactly. If the build failed or was cancelled, the index
   stays `INVALID` and V14's `IF NOT EXISTS` would keep it silently. Drop it and build it again:

   ```sql-ddl
   DROP INDEX CONCURRENTLY IF EXISTS uq_delivery_cycle_replay_key;
   ```

2. Drop the old index without `ACCESS EXCLUSIVE`. This step is mandatory: skipping it leaves the
   in-migration `DROP INDEX` taking `ACCESS EXCLUSIVE` on `delivery_cycles`.

   ```sql-ddl
   DROP INDEX CONCURRENTLY IF EXISTS uq_delivery_cycle_replay;
   ```

   Confirm with the index query from Diagnosis that `uq_delivery_cycle_replay` is gone.

3. Deploy the build that contains V14 (section A applies to the same release). Only now do both
   index statements in V14 find nothing to do.

V14 contains no `CONCURRENTLY` statement on purpose; the Flyway reason is recorded in V12.

### C. V15 and V16 on a populated database: constraint, column and index before the migrations

Two migrations implement remediation step R4.2b, one table each:

- **V15** (`V15__align_delivery_destination_limit.sql`) widens `ck_delivery_destination` on
  `deliveries` to 2,048 bytes (`NOT VALID`, then `VALIDATE CONSTRAINT`). The constraint is
  compared by its full definition (`pg_get_constraintdef`, PostgreSQL 18's text). A constraint
  with exactly that definition is left alone, and one that is still `NOT VALID` is only
  validated. Any other definition, V10's or a hand-made one, is replaced.
- **V16** (`V16__add_endpoint_url_change_time.sql`) adds `endpoints.url_changed_at` (the time the
  endpoint's URL last took its current value; only a URL change moves it, ADR-019 decision 5a)
  and builds `idx_endpoints_url_changed_at` for endpoint reconciliation. Each object is left alone
  when it exists in its final form:
  - the column must be `TIMESTAMPTZ NOT NULL DEFAULT now()`;
  - the index must be a valid btree index on `endpoints (url_changed_at) WHERE deleted_at IS
    NULL`.

  A column or index of that name with another shape stops V16 with an error that names this
  section, because rebuilding it inside the migration could block the table. V15 has already
  committed by then. Fix the object as step 3 or step 4 below describes, then deploy again; Flyway
  rolls back only the failed V16.

**One transaction per migration (rolling-deployment rule).** Flyway runs V15 and then V16, each in
its own transaction (`spring.flyway.group` is false, pinned by `HarnessContextIntegrationTest`).
Neither migration locks the other's table, so neither holds a lock while it waits for a lock on
the other table.

The previous build, which keeps serving during a rolling deployment, takes the two tables in both
orders:

- a worker starting an attempt locks its delivery row and then reads `endpoints`;
- a replay share-locks an `endpoints` row and then locks the delivery row.

A transaction that held one table while it waited for `ACCESS EXCLUSIVE` on the other would
therefore deadlock with one of them, whichever table it locked first. PostgreSQL would abort one
side: either the previous build's transaction, or the migration, which fails the deployment. This
was reproduced on PostgreSQL 18.7 by `SchemaUpgradeIntegrationTest` for both orders and is the
reason for the split (PR #26 review 2, issue 1).

With one table per transaction, a previous-build transaction and a migration can wait for each
other in turn, but cannot deadlock. A probe on the 1,000,000-row database confirmed this: a
transaction held a delivery row `FOR UPDATE` while V15 and V16 ran, then read `endpoints`; both
sides committed and `pg_stat_database.deadlocks` stayed 0.

- Never run V15 and V16 in one transaction: no `spring.flyway.group=true`, no `psql -1` over both
  files, and no combining step 1 or 2 with step 3 in one transaction.
- Without the procedure, each migration's `ACCESS EXCLUSIVE` request first queues behind every
  running transaction on its table, and every later statement on that table queues behind it. On
  a database with traffic during the deployment, run steps 1 to 4 first, so that neither migration
  takes `ACCESS EXCLUSIVE`.

PostgreSQL holds every lock until the transaction commits, so what each migration blocks depends
on which steps ran before it. Measured on PostgreSQL 18.7 (`postgres:18.7-alpine`) with 1,000,000
queued deliveries (773 MB, warm cache) and 1,000 endpoints, each migration run in one transaction
as Flyway runs it:

| Migration, and the steps run before it | Locks it holds until it commits | Effect | Measured |
|---|---|---|---|
| V15, no manual step | `deliveries`: `ACCESS EXCLUSIVE` (the constraint swap) and `SHARE UPDATE EXCLUSIVE` (`VALIDATE CONSTRAINT`). Nothing on `endpoints`. | Every read and write of `deliveries` waits for the whole migration: fan-out, claims, attempt start and finish, housekeeping, delivery API reads. Endpoint reads and writes continue. | 80 ms in total, 77 ms of it the `VALIDATE` scan, which grows with `deliveries` |
| V15, steps 1 and 2 | None on either table | Nothing waits. The constraint keeps its identity (same OID). | 5 ms |
| V15, step 1 only (no `VALIDATE`) | `deliveries`: `SHARE UPDATE EXCLUSIVE` while V15 validates | Reads and writes continue; only DDL, `VACUUM` and `ANALYZE` on `deliveries` wait. | 89 ms, 86 ms of it the `VALIDATE` scan |
| V16, no manual step | `endpoints`: `ACCESS EXCLUSIVE` (the column), `SHARE` (the index build), `SHARE UPDATE EXCLUSIVE` (the comment). Nothing on `deliveries`. | Every read and write of `endpoints` waits for the whole migration: endpoint API requests, fan-out, claims, attempt start and replay (they read `endpoints`). Statements that touch only `deliveries` continue. | 7.5 ms in total, for 1,000 endpoints |
| V16, steps 3 and 4 | None on either table | Nothing waits. The column and the index keep their identity. | 5 ms |

A probe held each unaided migration's transaction open and ran a read and a write of each table
with `lock_timeout = '1s'`. It confirmed the table:

- while V15 was open, both `deliveries` statements timed out and both `endpoints` statements
  succeeded;
- while V16 was open, both `endpoints` statements timed out and both `deliveries` statements
  succeeded.

On a small database (V8 kept `deliveries` empty until Phase 3), either migration takes
milliseconds plus the wait for the longest running transaction on its table. That is why V15 and
V16 may run unaided there.

Run the steps with the application running. Every step is safe under live traffic:

- the build before V15 already writes only destinations of at most 2,000 bytes;
- the build before V16 ignores the new column and index, reads rows by column name, and its
  endpoint inserts get the column default.

Run each step in its own transaction, as shown. Steps 1 and 2 belong to V15, steps 3 and 4 to V16.
Each pair may run on its own, and their order does not matter, because every step commits before
the next one starts.

1. Swap the constraint without checking existing rows. This is a catalog change under a brief
   `ACCESS EXCLUSIVE` lock on `deliveries` (4 ms measured). The lock timeout makes it give up
   instead of queueing delivery traffic behind a long transaction; run it again if it times out.

   ```sql-ddl
   SET lock_timeout = '2s';
   BEGIN;
   ALTER TABLE deliveries
       DROP CONSTRAINT ck_delivery_destination,
       ADD CONSTRAINT ck_delivery_destination CHECK (destination_url LIKE 'https://%'
           AND octet_length(destination_url) BETWEEN 9 AND 2048) NOT VALID;
   COMMIT;
   ```

2. Validate it. This scans `deliveries` under `SHARE UPDATE EXCLUSIVE`, so reads and writes
   continue (71 ms measured for 1,000,000 rows). It cannot fail, because every row satisfied the
   old 2,000-byte bound. `RESET` ends step 1's session lock timeout, so a long-running
   transaction makes the validation wait instead of failing.

   ```sql-ddl
   RESET lock_timeout;
   ALTER TABLE deliveries VALIDATE CONSTRAINT ck_delivery_destination;
   ```

3. Add the column. It has a constant default, so this is a catalog change without a table rewrite
   (1.6 ms measured). It still needs a brief `ACCESS EXCLUSIVE` lock on `endpoints`, so it runs
   under the same lock timeout as step 1; run it again if it times out.

   ```sql-ddl
   SET lock_timeout = '2s';
   BEGIN;
   ALTER TABLE endpoints ADD COLUMN url_changed_at TIMESTAMPTZ NOT NULL DEFAULT now();
   COMMENT ON COLUMN endpoints.url_changed_at IS
       'When url last took its current value (insert or URL change); drives reconciliation';
   COMMIT;
   ```

4. Build the index without blocking writes (2 ms measured for 1,000 endpoints). `RESET` first:
   `SET lock_timeout` in step 3 applies to the whole session, and a lock timeout inside
   `CREATE INDEX CONCURRENTLY` leaves an `INVALID` index behind.

   ```sql-ddl
   RESET lock_timeout;
   CREATE INDEX CONCURRENTLY idx_endpoints_url_changed_at
       ON endpoints (url_changed_at)
       WHERE deleted_at IS NULL;
   ```

   Check the index with the V15/V16 state query from Diagnosis. `indisvalid` must be true, and the
   definition must match the column and predicate above. If the build failed or was cancelled, the
   index is `INVALID` and V16 stops with an error. Drop it and build it again:

   ```sql-ddl
   DROP INDEX CONCURRENTLY IF EXISTS idx_endpoints_url_changed_at;
   ```

5. Confirm with the V15/V16 state query from Diagnosis:
   - the constraint is validated and reads `CHECK (((destination_url ~~ 'https://%'::text) AND
     ((octet_length(destination_url) >= 9) AND (octet_length(destination_url) <= 2048))))`;
   - the column is `timestamp with time zone`, not null, default `now()`;
   - the index is valid.

   Then deploy the build that contains V15 and V16.

V15 and V16 contain no `CONCURRENTLY` statement on purpose; the Flyway reason is recorded in V12.

**Rolling deployment and the URL-change time.** Existing endpoints get the time the column was
added. For 24 hours after step 3 (or after V16, without the procedure), every endpoint is inside
the reconciliation lookback once. That also covers URL changes that instances of the previous
build make during a rolling deployment, because the previous build does not set `url_changed_at`.

The previous build may keep serving API traffic for more than a day after the column was added,
for example when step 3 ran well before the deployment, or after a rollback and a second roll
forward. In that case, once the last old instance has stopped, mark the endpoints it may have
changed. The statement touches only rows written in the last 24 hours, and its only effect is one
more reconciliation check of those endpoints:

```sql-ddl
UPDATE endpoints
SET url_changed_at = updated_at
WHERE deleted_at IS NULL
  AND updated_at > url_changed_at
  AND updated_at >= now() - interval '24 hours';
```

### Rollback and roll-forward procedure

Remediation step R8.6. A release is an image digest. `deploy/bin/deploy.sh` records each successful
deployment in `deploy/.last-good` and the release before it in `deploy/.last-good.previous`; a
failed deployment records nothing.

1. **Decide: roll forward or roll back.** Prefer **roll forward** (fix, release, deploy) for an
   application bug that does not hurt customers right now. **Roll back** when a release is
   hurting customers now and the previous release can run against the current schema.
2. **The schema rule (expand and contract, D-14).** Flyway migrations are forward-only. Every
   migration must stay compatible with the previous release's code (add nullable columns and new
   structures first, deploy, backfill, and enforce or remove old structures only in a later
   release). That is what makes a rollback of one release (N to N-1) always possible. A release
   whose migration contracts the schema (drops or narrows a column, constraint or index that the
   previous release uses) is labelled **`no-rollback`** in its release notes; its only recovery
   is roll-forward or the restore path of [restore-from-backup.md](restore-from-backup.md).
   Check the release notes and the migration list (`git diff <previous tag>..<tag> --
   backend/src/main/resources/db/migration`) before rolling back. V13 (once a format-2 row exists)
   is such a point of no return (the Rollback section).
3. **Deploy** a release: `sudo HOOKRELAY_IMAGE=<registry>/hookrelay@sha256:<digest> deploy/bin/deploy.sh`
   (or set the digest in `deploy/.env.prod`). The script checks everything before the first
   container changes, deploys, runs the smoke (edge answers 401 with HSTS, `/actuator/health`
   404) and records the release.
4. **Roll back**: `sudo deploy/bin/deploy.sh --rollback` redeploys `deploy/.last-good.previous`,
   with the same checks and smoke, and then records it as the current release (the release rolled
   back from becomes the previous one, so a second `--rollback` rolls forward to it again). It
   refuses to run when no previous release is recorded. A rollback never touches the database.
   It also keeps the checkout, so the deployment tooling, the monitoring (ADR-040) and the secret
   store stay as they are. A release that added secrets or settings cannot simply be undone by
   checking out an older release: that older `render-secrets.sh` refuses the new store names (the
   next unlock after a reboot fails), and its `deploy.sh` refuses the new settings of
   `deploy/.env.prod`. For the monitoring release (`grafana-admin-password`,
   `alertmanager-smtp-password`, `alertmanager-heartbeat-url`, the `HOOKRELAY_ALERT_*` lines; pause
   the host's Healthchecks.io check first), follow
   [deploy/README.md, "Rolling back across this release"](../../deploy/README.md#upgrades) before
   such a checkout.
5. **Verify** after either direction (use the Verification section): readiness 200, a smoke event
   answers 202, attempts are flowing, no new burst of dead letters.
6. A failed deployment: the script prints the redeploy command for the release that was running
   before it; `.last-good` still names that release.

## Verification

- `flyway_schema_history` lists the versions of the deployed build with `success = true`
  (Diagnosis query).
- The index query returns only `uq_delivery_cycle_replay_key`, with `indisvalid = true`.
- The V15/V16 state query returns a validated 2,048-byte `ck_delivery_destination`, the column
  and a valid `idx_endpoints_url_changed_at` (section C, step 5).
- No queued delivery waits with `SIGNING_UNAVAILABLE`:

  ```sql
  SELECT count(*)
  FROM deliveries
  WHERE status IN ('PENDING', 'RETRY_SCHEDULED')
    AND last_error_code = 'SIGNING_UNAVAILABLE';
  ```

- After the re-encryption job, the ADR-010 count of rows not yet in format 2 under the current key
  version is zero, apart from rows the report lists as undecryptable, which need a rotation. If an
  overlap occurred, also confirm `SIGNING_VERIFY_ON_STARTUP=true` logs
  `Signing secret verification finished: scanned=<N>, undecryptable=0`, then reset both flags to
  `false`.
- No instance of a build older than V13 is running. How to list running instances depends on the
  host; on the beta host (one backend instance) `docker compose -f deploy/compose.prod.yml ps backend`
  shows the single container and `docker compose -f deploy/compose.prod.yml images backend` its image.
- After a deployment or a rollback: the edge smoke of `deploy.sh` passed, readiness answers 200,
  attempts are flowing and dead letters are not bursting:

  ```sql
  SELECT count(*) FROM delivery_attempts WHERE started_at > now() - interval '5 minutes';
  SELECT last_error_code, count(*) FROM deliveries WHERE status = 'DEAD_LETTERED' AND terminal_at > now() - interval '15 minutes' GROUP BY last_error_code ORDER BY 2 DESC;
  ```

## Rollback

- **V13 is forward-only once a format-2 row exists.** Before that, the previous build runs against
  the new schema (the column is additive with a default). Check with the format query in
  Diagnosis: if any row has format 2, do not roll back. Roll forward with a fix, because the
  previous build cannot sign for those endpoints and its rotations make rows undecryptable for
  this build (section A). ADR-010 records the same rule.
- **V14 is forward-only.** An older build ignores the new tables and index. Never re-create
  `uq_delivery_cycle_replay` in place; a later forward migration would do that.
- **V15 is forward-only.** The previous build runs against it: `destination_url` is `TEXT`, and
  it re-applies its own 2,000-byte guards (it skips retargeting and reconciliation to a longer URL
  and refuses such a replay with `409`). Never narrow `ck_delivery_destination` again in place:
  rows of 2,001 to 2,048 bytes may exist by then.
- **V16 is forward-only.** The previous build runs against it: it ignores `url_changed_at` and
  `idx_endpoints_url_changed_at`. Do not drop the column or the index. When rolling forward again
  after more than a day on the previous build, run the URL-change statement at the end of section
  C.
- Never edit `flyway_schema_history` or an applied migration file to undo a deployment.
- An image rollback (redeploying the previous digest) is allowed only when both rules above allow
  it. The image procedure is completed by R8.6.
- Probes follow the image across Phase 6 (ADR-022, amendment of 2026-12-03): an upgrade to a
  Phase 6 build moves liveness and readiness from 8080 to the private port 9090 (where the
  Prometheus scrape also is), and a rollback to an earlier build moves them back to 8080 (that
  build has no 9090 listener and no Prometheus endpoint, so the scrape fails until the roll
  forward). Change each instance's probe configuration together with its image; a probe on the
  wrong port fails a healthy instance.

## Escalation

Procedure completed by R8.6, which defines on-call routing. Until then: stop the cut-over, keep
every old instance stopped when any format-2 row exists, and involve the maintainer before any
rollback.
