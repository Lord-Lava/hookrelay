# Marketing waitlist: D1 migrations, verification and restore

This runbook covers the waitlist Worker's D1 database from the maintainer's machine (step MW.5 of the
marketing website plan, Sections 11.9 and 11.10; MW-D25; ADR-042 decision 10): applying the
migrations, verifying the two D1 behaviours the maintainer's tools depend on, and the restore
procedure around D1 Time Travel, with its rehearsal on the preview (MW.5 acceptance criterion 3,
PRIV-9). It uses the shared seven-section schema. Deploys are in
[marketing-deploy-rollback.md](marketing-deploy-rollback.md), the key rings in
[marketing-waitlist-secrets.md](marketing-waitlist-secrets.md).

Every remote command here targets the dedicated preview database `waitlist-preview` only: without
`--environment production` the tools refuse a remote configuration that names another database, another
environment or an id other than `MARKETING_PREVIEW_D1_DATABASE_ID` of the maintainer's shell. Production,
which does not exist yet, has its own commands in
[marketing-waitlist-production.md](marketing-waitlist-production.md). CI never touches D1: its token has no
D1 permission, and a database is never rolled back automatically.

The tools print counts and PASS or FAIL only, never an address, a token or a key, and write files
outside the git work tree only. **Never paste a value from the key files, the export or the private
directory into a chat, an issue or the repository.**

## Trigger

- A migration merged and must reach the preview database before the next deploy.
- The first remote use of the tools (the VERIFY items of decision 333).
- Data was lost or damaged and must come back from Time Travel.
- The restore rehearsal (MW.5 criterion 3), by someone other than this runbook's author.
- `waitlist-restore.ts apply` failed.

## Severity

- `critical`: a restore brought back an unsubscribed or erased entry and the Worker served it (PRIV-9
  broken): keep maintenance mode on and re-run the reconciliation.
- `warning`: a reconciliation failed (the Worker stays closed: maintenance mode and the restore lock).
- `info`: a migration, the verification, or the rehearsal.

## Diagnosis

The shell every command below starts from (values read from private files, never typed or echoed):

```shell
cd marketing-site
export NPM_CONFIG_USERCONFIG=/dev/null WRANGLER_SEND_METRICS=false WRANGLER_WRITE_LOGS=false
read -r MARKETING_PREVIEW_D1_DATABASE_ID < ~/hookrelay-private/marketing-preview-d1-id
read -r PREVIEW_ORIGIN < ~/hookrelay-private/marketing-preview-origin
export MARKETING_PREVIEW_D1_DATABASE_ID
private=~/hookrelay-private
# Production's id, as soon as it exists: it is compared, never used here.
if [ -r "$private/marketing-production-d1-id" ]; then
  read -r MARKETING_PRODUCTION_D1_DATABASE_ID < "$private/marketing-production-d1-id"
  export MARKETING_PRODUCTION_D1_DATABASE_ID
fi
rm -f "$private/wrangler.preview-tools.json" "$private/wrangler.preview-migrations.json" "$private/wrangler.preview-migrations-preview.json"
for purpose in tools migrations migrations-preview; do
  node scripts/wrangler-config.ts --environment preview --purpose "$purpose" --site-origin "$PREVIEW_ORIGIN" \
    --database-id "$MARKETING_PREVIEW_D1_DATABASE_ID" --production-database-id="$MARKETING_PRODUCTION_D1_DATABASE_ID" \
    --out "$private/wrangler.preview-$purpose.json" || { echo "STOP: no $purpose configuration"; break; }
done
keys="$private/marketing-preview-keys/keys.json"
wrangler=deploy/node_modules/.bin/wrangler
```

Go no further after a `STOP`. `WRANGLER_WRITE_LOGS=false` keeps Wrangler from writing each answer of the
database to a log file that others on the machine can read and that it keeps for 30 days; the tools set it
themselves. Older runs may have left such files: `~/Library/Preferences/.wrangler/logs/` on macOS,
`~/.config/.wrangler/logs/` on Linux. Delete them (`rm -f`, the files only).

If `wrangler whoami` lists more than the marketing account, also `read -r CLOUDFLARE_ACCOUNT_ID <
"$private/marketing-account-id"; export CLOUDFLARE_ACCOUNT_ID`. Before any raw `wrangler d1` command
below (the tools do the same before their first SQL), confirm the rendered configuration's database is the preview
database:

```shell
"$wrangler" d1 info waitlist-preview --json --config "$private/wrangler.preview-tools.json" \
  | jq -e --arg id "$MARKETING_PREVIEW_D1_DATABASE_ID" '.uuid == $id and .name == "waitlist-preview"' > /dev/null && echo preview-database-confirmed
```

What the preview reports, and its counts:

```shell
curl --silent --proto '=https' --max-redirs 0 --user-agent 'marketing-deploy/1 (health probe)' "$PREVIEW_ORIGIN/api/v1/health"; echo
node tools/waitlist-status.ts --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote
"$wrangler" d1 execute waitlist-preview --remote --config "$private/wrangler.preview-migrations.json" --command "SELECT version, min_code_level FROM schema_version"
"$wrangler" d1 migrations list waitlist-preview --remote --config "$private/wrangler.preview-migrations.json"
```

## Actions

### Verify D1 before any other remote use of the tools

The tools send each batch as one multi-statement command and read change counts with `SELECT
changes()`. Both are VERIFY items on remote D1 (decision 333); no other remote tool use until both
pass:

```shell
node tools/waitlist-d1-verify.ts --config "$private/wrangler.preview-tools.json" --remote
```

It works on a scratch table it creates and drops, and prints four PASS or FAIL lines. Any FAIL: stop,
record it in the PR, and use no tool remotely.

### Apply the migrations (preview)

`worker/migrations/` first, then the preview-only `worker/migrations-preview/` (the capture sink),
each recorded in its own migrations table; never while a deploy runs:

```shell
"$wrangler" d1 migrations apply waitlist-preview --remote --config "$private/wrangler.preview-migrations.json"
"$wrangler" d1 migrations apply waitlist-preview --remote --config "$private/wrangler.preview-migrations-preview.json"
"$wrangler" d1 execute waitlist-preview --remote --config "$private/wrangler.preview-migrations.json" --command "SELECT version, min_code_level FROM schema_version"
```

The last answer is `version` 2 and `min_code_level` 1 after MW.5's migrations. A second `apply` reports
nothing to apply.

### Restore from Time Travel (plan 11.9)

**Between the export (step 2) and the end of step 4 run no other tool.** An erasure, a revocation or a
mailing there is not in the export, so the restore undoes it. `waitlist-erase.ts`, `waitlist-revoke.ts` and
`waitlist-send.ts` refuse while the Worker reports maintenance or the restore lock exists. If something
changed all the same, export again **before** step 3.

1. **Maintenance mode** (the value is not secret): `printf on | "$wrangler" secret put MAINTENANCE_MODE
   --name marketing-preview`. Wait until the health answer shows `"maintenance":true`. The change took a
   few seconds to reach every Cloudflare location in the rehearsal, so ask several times.
2. **Export the withdrawal ledger** (hash-only), with the ids of the entries whose design-partner choice or
   answers stand, and choose the restore point (within Time Travel's
   window, 7 days on Workers Free; after the latest migration; after `EMAIL_HASH_KEY_SINCE`):

   ```shell
   node tools/waitlist-restore.ts export --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote \
     --origin "$PREVIEW_ORIGIN" --out "$private/restore-export.json"
   ```

3. **Restore** the database in place, and note the bookmark Wrangler prints (it undoes the restore):

   ```shell
   "$wrangler" d1 time-travel restore waitlist-preview --config "$private/wrangler.preview-tools.json" --timestamp "<restore point, RFC 3339>"
   ```

4. **Reconcile** within the hour of the export: re-applies every withdrawal, cancels outbox rows from
   before the point, runs the retention cleanup:

   ```shell
   node tools/waitlist-restore.ts apply --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote \
     --origin "$PREVIEW_ORIGIN" --export "$private/restore-export.json" --point "<restore point>"
   ```

   `choicesWithdrawn` and `answersDeleted` in its counts are choices and answers that the restore had brought
   back. It refuses an export of an earlier version of the tool: export again with this checkout.

   It refuses a schema the restore rewound below this code's (a point before a migration): apply the
   migrations again first. Its last line says whether the Worker is still in maintenance; if it says
   the Worker is open (`MAINTENANCE_MODE` was cleared after an earlier failed `apply`), run the
   post-deploy check at once or set maintenance mode again.
5. **Re-open:** `"$wrangler" secret delete MAINTENANCE_MODE --name marketing-preview` (or put `off`),
   then the post-deploy check ([marketing-deploy-rollback.md](marketing-deploy-rollback.md),
   "Verification"). Record the time, the point and the counts, never an address.
6. Delete the export: `rm "$private/restore-export.json"`.

A restore also ends a mailing that was still going out: updates queued before the point are cancelled, and
`tools/waitlist-send.ts` counts those people as mailed. Updates queued **after** the point leave no record.
Do not send that template again: people would get it twice.

### A failed reconciliation

`apply` writes a restore lock into the database before its first change and deletes it after its
last. While the lock exists the Worker reports maintenance and refuses every mutating route and the
cron, whatever `MAINTENANCE_MODE` says. On any failure the tool prints `maintenance mode stays ON` and
never re-opens anything:

- leave `MAINTENANCE_MODE` on; fix the cause (the message says what failed, never a value);
- run the same `apply` again with the same export (it is safe to repeat), within the hour of the
  export, or export again (maintenance mode is still on, so nothing changed since);
- re-open only after an `apply` that completes and a passing post-deploy check.

### The rehearsal on the preview (MW.5 criterion 3)

By someone other than this runbook's author, with test data only (`example.com`), away from the
preview's daily purge (03:17 UTC), which empties the database:

```shell
state="$private/restore-drill-state.json"
node tools/waitlist-restore-drill.ts seed --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote \
  --origin "$PREVIEW_ORIGIN" --state "$state" --challenge-token XXXX.DUMMY.TOKEN.XXXX
node tools/waitlist-restore-drill.ts withdraw --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote \
  --origin "$PREVIEW_ORIGIN" --state "$state"
```

Wait at least two minutes between `seed` and `withdraw`: in the rehearsal of 2026-12-27, restore points
behaved as if they were about a minute apart, and a restore between two commands 2 seconds apart went
back to before `seed`. `seed` prints the earliest and `withdraw` the latest restore point; choose one
between them, close to the latest. Then run
"Restore from Time Travel" steps 1 to 3, and before step 4:

```shell
node tools/waitlist-restore-drill.ts verify --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote --state "$state" --expect restored
```

After step 4 (and before step 5):

```shell
node tools/waitlist-restore-drill.ts verify --keys "$keys" --config "$private/wrangler.preview-tools.json" --remote --state "$state" --expect reconciled
```

`restored` shows that Time Travel brought both withdrawn test entries back; `reconciled` that the
unsubscribe and the erasure hold again with no mail left to send (PRIV-9). Delete the state file at
the end.

## Verification

- Health `{"status":"ok","schemaCurrent":true,"maintenance":false}` after re-opening, and the
  post-deploy check passes.
- `waitlist-restore-drill.ts verify --expect reconciled` passes (the rehearsal), or the counts printed
  by `apply` match the export (a real restore).
- `SELECT count(*) FROM restore_lock` answers 0.

## Rollback

A Time Travel restore is undone with the bookmark it printed (`wrangler d1 time-travel restore
waitlist-preview --bookmark <bookmark>`), under maintenance mode, followed by the reconciliation
again. A migration is never rolled back: a forward migration fixes it (AGENTS.md section 9).

## Escalation

The maintainer decides every restore. An entry that came back from a restore and was served before
the reconciliation is a privacy incident ([incident-response.md](incident-response.md)). A failed
verification of D1 behaviour (atomicity or `changes()`) blocks the remote tools: record it and decide
the tools' transport separately (decision 333's option: a maintenance route on the Worker).
