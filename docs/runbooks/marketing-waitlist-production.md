# Marketing waitlist: production set-up and the maintainer's tools

This runbook covers the waitlist's production database from the maintainer's machine (step MW.6 of the
marketing website plan; ADR-042 decision 12 and its amendment on the tools): the first set-up, and each
tool on real data. It uses the shared seven-section schema. Real mail and every Worker secret are in
[marketing-waitlist-secrets.md](marketing-waitlist-secrets.md), deploys in
[marketing-deploy-rollback.md](marketing-deploy-rollback.md), and the preview's database in
[marketing-waitlist-restore.md](marketing-waitlist-restore.md).

**NOT DONE: no part of this runbook has been used.** Production has no account resource, database, key,
domain or Worker. The commands were tested against a local database only. Until the site's domain, the
final texts, accepted by the maintainer, and its own Turnstile widget are on `main`, the configuration
below cannot be rendered and every tool answers `production stays closed`.

What protects production's data in every tool:

- `--environment production --remote` must be on the command line. Without them the production
  configuration is refused, and with them every other configuration is.
- The configuration holds exactly the database `waitlist`, with the id of
  `MARKETING_PRODUCTION_D1_DATABASE_ID`, and passes every rule of the deployed configuration. The preview's
  id must be set too, and must differ. Before any SQL the tool asks Cloudflare (`d1 info`) and stops unless
  that id really is the database `waitlist`.
- The key file holds only `prod-` keys and is readable by its owner only. The tools compare it with every
  stored entry, except in a restore, which needs no address.
- Everything that changes or exports data is a **dry run** until you add `--execute`. Then the tool shows
  the dry run again and asks you to type a phrase with its count, for example `erase 1 on production`. It
  reads the phrase from the terminal, so a plain pipe or a CI job cannot answer. A program that opens a
  pseudo-terminal can: never let one type it.
- Erasure, revocation and mailing are refused while a restore may be running (the restore lock in the
  database, a database that does not say, or a Worker that reports maintenance or does not answer), because
  the restore would undo them. Only for an erasure or a revocation, and only when the Worker is closed or gone
  for **another** reason, `--worker-closed-without-restore` skips the Worker's answer. It has its own phrase.
- Files are written with mode 0600, never over another file, and outside every git work tree.

The tools print counts, never an address, a token or a key. **Never paste a value from the key files or an
export into a chat, an issue or the repository.**

## Trigger

- The production waitlist is set up for the first time (MW.6).
- A person asks by e-mail for the deletion of their data, or for new links because a mail was forwarded.
- You need the list of confirmed people, or want to send them an update.
- Production's data was lost or damaged and must come back from Time Travel.

## Severity

- `critical`: an export, a key file or an address left the maintainer's machine; a production key ring is
  lost (no address can be read any more), or a restore brought an erased person back.
- `warning`: a tool refuses production although it is live, or a request about personal data waits.
- `info`: the set-up, a status, a planned export or mailing.

## Diagnosis

The shell every command below starts from. The ids come from private files and are never typed:

```shell
umask 077
cd "$(git rev-parse --show-toplevel)/marketing-site"
export NPM_CONFIG_USERCONFIG=/dev/null WRANGLER_SEND_METRICS=false WRANGLER_WRITE_LOGS=false
private=~/hookrelay-private
read -r MARKETING_PREVIEW_D1_DATABASE_ID < "$private/marketing-preview-d1-id"
read -r MARKETING_PRODUCTION_D1_DATABASE_ID < "$private/marketing-production-d1-id"
export MARKETING_PREVIEW_D1_DATABASE_ID MARKETING_PRODUCTION_D1_DATABASE_ID
rm -f "$private/wrangler.production-tools.json" "$private/wrangler.production-migrations.json"
for purpose in tools migrations; do
  node scripts/wrangler-config.ts --environment production --purpose "$purpose" --database-id "$MARKETING_PRODUCTION_D1_DATABASE_ID" \
    --preview-database-id "$MARKETING_PREVIEW_D1_DATABASE_ID" --out "$private/wrangler.production-$purpose.json" || { echo "STOP: no $purpose configuration"; break; }
done
production=(--config "$private/wrangler.production-tools.json" --environment production --remote)
keys="$private/marketing-production-keys/keys.json"
wrangler=deploy/node_modules/.bin/wrangler
```

Go no further after a `STOP`. Use a checkout of the commit that production runs. `WRANGLER_WRITE_LOGS=false`
matters: otherwise Wrangler writes each answer of the database, encrypted addresses included, to a log file
that others on the machine can read, and keeps it for 30 days. The tools set it themselves. Older runs may
have left such files: `~/Library/Preferences/.wrangler/logs/` on macOS,
`~/.config/.wrangler/logs/` on Linux. Delete them (`rm -f`, the files only).

Before any raw `wrangler d1` command, confirm the database (the tools do the same before their first SQL),
and then read the counts:

```shell
"$wrangler" d1 info waitlist --json --config "$private/wrangler.production-tools.json" \
  | jq -e --arg id "$MARKETING_PRODUCTION_D1_DATABASE_ID" '.uuid == $id and .name == "waitlist"' > /dev/null && echo production-database-confirmed
node tools/waitlist-status.ts --keys "$keys" "${production[@]}"
```

| Message | Meaning |
|---|---|
| `production stays closed: ...` | the configuration breaks a rule of the deployed one; the text names it |
| `this use is limited to only the preview database` | `--environment production` is missing |
| `Cloudflare does not show this id as ...` | the id belongs to another database; nothing was read. Check both id files |
| `N of M entries cannot be read` | all of them: the wrong key file, or one without an older key version. Some of them: damaged entries, or entries written with other keys under the same name. Use the right file. **One such entry blocks every export and mailing** until the daily retention run deletes it at the end of its period (up to 12 months for a confirmed person), or the maintainer decides otherwise. Erasures and revocations go on for the people who can be found |
| `entries_unreadable` in a status, `entriesUnreadable` in a dry run | the same, as a count |
| `a restore is not finished` | the restore lock: finish the restore ([marketing-waitlist-restore.md](marketing-waitlist-restore.md), "A failed reconciliation") |
| `in maintenance mode`, `did not answer its health check` | a restore may be running: wait until the Worker is open. If you are sure that none is, for example in an outage or after the waitlist was shut down, add `--worker-closed-without-restore` to an erasure or a revocation and type `no restore is running: erase 1 on production`. The restore lock exists only from `apply` on: between the export and `apply` nothing stops you, so never use the flag then. If `production-restore.json` exists, assume that a restore is running. A mailing has to wait |
| `the database does not say whether a restore is running` | the schema is older or newer than this checkout, or the question failed. Use the checkout that production runs and try again |
| `production needs a person at a terminal` | the command runs without a terminal |
| `not confirmed` | the typed phrase was not the one shown; nothing was changed |

## Actions

### First set-up: NOT DONE

Do the steps in this order. Steps 1 and 2 need the domain and the account.

1. [ ] **Before anything else**, on `main`: the site's domain, the final texts, accepted by the maintainer,
   and the production widget's sitekey (steps 1 to 6 of "Set up real mail" in
   [marketing-waitlist-secrets.md](marketing-waitlist-secrets.md)). The preview passes its own check.
2. [ ] **Database**, in the marketing account, with the decided location (MW-Q19). If Wrangler offers to
   change a configuration file, answer no:

   ```shell
   umask 077
   cd "$(git rev-parse --show-toplevel)/marketing-site"
   export NPM_CONFIG_USERCONFIG=/dev/null WRANGLER_SEND_METRICS=false WRANGLER_WRITE_LOGS=false
   deploy/node_modules/.bin/wrangler d1 create waitlist --location apac --update-config=false
   ```

   Put the id into `~/hookrelay-private/marketing-production-d1-id` (0600) and into the variable
   `MARKETING_PRODUCTION_D1_DATABASE_ID` of the `marketing-prod` environment.
3. [ ] **Shell and configurations**: the first block of "Diagnosis", then `production-database-confirmed`.
4. [ ] **Migrations** (`worker/migrations/` only; the capture sink never exists here), then the version,
   which must be the one that the preview shows:

   ```shell
   "$wrangler" d1 migrations apply waitlist --remote --config "$private/wrangler.production-migrations.json"
   "$wrangler" d1 execute waitlist --remote --config "$private/wrangler.production-migrations.json" --command "SELECT version, min_code_level FROM schema_version"
   ```

5. [ ] **D1's behaviour** ("Verify D1" below): four times `PASS`.
6. [ ] **Keys.** The tool writes three `prod-1` rings and the rate-limit key, and prints names only:

   ```shell
   node tools/waitlist-keygen.ts --environment production --out "$private/marketing-production-keys"
   ```

   Generate them **once**. Keep an encrypted copy of `keys.json` ("Keep an encrypted copy" in the secrets
   runbook, with a production file name), then decrypt it and compare it with the original. Set `BACKUP` to
   the encrypted file and `IDENTITY` to the age identity:

   ```shell
   age --decrypt --identity "$IDENTITY" "$BACKUP" | cmp - "$private/marketing-production-keys/keys.json" && echo key-backup-verified
   ```

   **Stop here unless it prints `key-backup-verified`.** The next step gives the keys to the Worker, and
   without a working copy no stored address can later be read, erased on request or written to.
7. [ ] **Secrets** of the Worker `marketing`. The generated ones:

   ```shell
   for name in EMAIL_HASH_KEYS EMAIL_ENC_KEYS MANAGE_LINK_KEYS RATE_BUCKET_KEY; do
     "$wrangler" secret put "$name" --name marketing < "$private/marketing-production-keys/$name"
   done
   ```

   By hand, each from its own 0600 file: `TURNSTILE_SECRET`, `RESEND_API_KEY`, `PROVIDER_EVENTS_KEY`,
   `MAIL_SENDER_NAME`, `MAIL_POSTAL_ADDRESS` and `MAIL_REPLY_TO` (secrets runbook, "Set up real mail").
   The tools never need these six, so do not add them to `keys.json`.
8. [ ] **The first deployment** ([marketing-deploy-rollback.md](marketing-deploy-rollback.md)), and then
   `waitlist-status.ts` answers `{"suppressed_all":0}`.
   **From here on the site is public.** Nothing announces it and search engines are told to stay out, but
   whoever finds the address can join, and no switch lets only you in. So do steps 8 and 9 in one sitting.
   Treat every entry that is not yours as a real person's. If step 9 fails, close sign-ups at once with
   `printf on | "$wrangler" secret put MAINTENANCE_MODE --name marketing`. While it is closed that way, a
   person's erasure or revocation needs `--worker-closed-without-restore`.
9. [ ] **Rehearse with your own addresses**, at once: sign up twice, then run a status, an export, a
   revocation and an erasure as below. Delete the export. The restore drill and the
   round trip stay on the preview; both tools refuse production.
10. [ ] **Remove the plaintext keys**: `rm -rf "$private/marketing-production-keys"`. Decrypt the copy into
    a new 0700 directory when a tool needs it (`umask 077` keeps the file at 0600), and remove it afterwards.

### Status

`node tools/waitlist-status.ts --keys "$keys" "${production[@]}"` prints counts by state. It changes nothing
and asks nothing.

### Erase a person's data on request: NOT DONE

1. Answer only a request that comes from the address itself, or send a question to that address first.
2. Put the address into the shell without the history: `read -r ADDRESS`. Then the dry run:

   ```shell
   printf '%s\n' "$ADDRESS" | node tools/waitlist-erase.ts --keys "$keys" "${production[@]}"
   ```

   `"entriesToErase":1` means that the entry was found. `"entriesUnreadable"` should be 0.
3. The same command with `--execute`, and type `erase 1 on production`. It is done only when the command
   ends without an error. After `run the tool again`, for example because the person joined again meanwhile,
   do so. Then `unset ADDRESS`.
   What to tell the person:

   | The tool ends with | Tell the person |
   |---|---|
   | `{"erased":1}` and no error | the data is deleted |
   | `{"erased":0}` and no error | there is no data under this address: it was never there, or it was already deleted |
   | `1 entry of this address was erased, but a second one cannot be ruled out` | the entry that was found is deleted; some records cannot be read, a second one cannot be excluded, and every record ends by its retention period at the latest, but only while the Worker runs; after a shutdown, delete the database instead |
   | `no entry of this address was found, but it may be one of ...` | nothing yet. Look for the right key file first. If there is none: no readable record has this address, some records cannot be read, and they end by their retention period at the latest, but only while the Worker runs; after a shutdown, delete the database instead |

4. Delete every earlier export that may hold the address. The register beside them lists them.
5. Resend keeps its own copy of sent mail for 30 days, and its suppression list. Tell the person. What stays
   here is a hash without an address: 8 days for the erasure, 12 months after a bounce or a complaint.

### Revoke a person's links on request: NOT DONE

As the erasure, with `tools/waitlist-revoke.ts` and `revoke 1 on production`. Every unsubscribe and manage
link sent earlier stops working. The entry stays, and the next mail carries new links.

### Export the confirmed people: NOT DONE

The file holds **decrypted addresses**. Write it to the private directory, never to a synchronised folder:

```shell
node tools/waitlist-export.ts --keys "$keys" "${production[@]}" --out "$private/waitlist-export.csv"
```

Then with `--execute`. Delete the file as soon as it is used, as the tool reminds you:
`rm "$private/waitlist-export.csv"`. The register `waitlist-exports.register.jsonl` stays; it holds the
date, the count and the file's hash. A line without its file means that the export failed or that the
file was already deleted.

### Send an update: NOT DONE

```shell
node tools/waitlist-send.ts --keys "$keys" "${production[@]}" --template TEMPLATE_VERSION
```

The dry run shows `mailsToQueue`, the `capacity` of the send budget and `alreadyQueued`, the mails of this
template on record. A run mails only the people without one, so repeat the command when a run stopped half
way, or for people who joined since. With `--execute` the mails are queued, and the Worker sends them within
its budget. Queued mail cannot be recalled by a tool.

**One template version is one mailing.** The record of who has it is deleted 30 days after each mail. So the
tool refuses a template whose first mail is 15 days old, and warns when no mail of it is on record. After the
warning go on only if this version was never sent. For the next mailing register a new version. After a
restore, read "Restore from Time Travel" first.

- **Failed, cancelled and given-up mails count as mailed.** The tool cannot know whether such a mail arrived.
  Those people get nothing more from this version; to reach them, register a new one.
- **Somebody who left and joined again** is a new recipient: the record of the first mail went with the old
  entry or the new sign-up, so that person can get the same update again.

### Verify D1

```shell
node tools/waitlist-d1-verify.ts "${production[@]}"
```

Then with `--execute` and `verify on production`. It creates, uses and drops the table `verify_probe` and
touches no other. After a `FAIL`, use no other tool on production.

### Apply a later migration: NOT DONE

On the preview first, and never while a deploy runs. Then step 4 of the set-up.

### Restore from Time Travel: NOT DONE

Everything after the restore point is lost except withdrawals, so decide it only for lost or damaged data.
**Between the export (step 2) and the end of step 4 run no other tool.** What happens there is not in the
export, so the restore undoes it: an erased person would come back. The tools refuse it while the Worker
reports maintenance. If something changed all the same, export again **before** step 3.

The steps, and what to do when one fails, are those of
[marketing-waitlist-restore.md](marketing-waitlist-restore.md), "Restore from Time Travel" and "A failed
reconciliation", with these commands. Set `ORIGIN` to the site's origin and `POINT` to the restore point (RFC 3339).

1. `printf on | "$wrangler" secret put MAINTENANCE_MODE --name marketing`, and wait until the health shows
   `"maintenance":true`.
2. Export the ledger; the dry run first, then with `--execute`:

   ```shell
   node tools/waitlist-restore.ts export --keys "$keys" "${production[@]}" --origin "$ORIGIN" --out "$private/production-restore.json"
   ```

3. Confirm the database again ("Diagnosis"), restore, and note the bookmark that Wrangler prints:

   ```shell
   "$wrangler" d1 time-travel restore waitlist --config "$private/wrangler.production-tools.json" --timestamp "$POINT"
   ```

4. Reconcile within the hour of the export; the dry run first, then with `--execute`:

   ```shell
   node tools/waitlist-restore.ts apply --keys "$keys" "${production[@]}" --origin "$ORIGIN" \
     --export "$private/production-restore.json" --point "$POINT"
   ```

5. `"$wrangler" secret delete MAINTENANCE_MODE --name marketing`, then the post-deploy check. Delete
   `production-restore.json`.

A mailing queued after the restore point leaves no record in the restored database. Do not send that
template again: people would get it twice.

### Rotate a production key ring: NOT BUILT

A rotation adds `prod-2` beside `prod-1` in every ring file and in `keys.json`, and moves the `*_KEY_ID`
var in a reviewed change. No tool merges rings yet: `--version 2` writes new rings **without** the old
version. Never put such a ring on the Worker alone, because the stored addresses need the old one.

## Verification

- After an erasure the dry run for the same address answers `{"erased":0}`.
- After an export, `ls -l` shows the file with mode `-rw-------`; after its use the file is gone.
- After a restore the health is `{"status":"ok","schemaCurrent":true,"maintenance":false}`.
- `git status` in the checkout shows no new file.

## Rollback

- An erasure and a revocation cannot be undone. The person can join again.
- A restore is undone with its bookmark, in maintenance mode and followed by the reconciliation again.
- A migration is never rolled back; a forward migration fixes it.

## Escalation

The maintainer decides every use on production. A lost export or key file is a privacy incident:
[incident-response.md](incident-response.md) and [secret-compromise.md](secret-compromise.md).
