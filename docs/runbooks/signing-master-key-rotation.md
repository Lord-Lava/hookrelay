# Signing master-key rotation

Procedure runbook for replacing the master key that encrypts every endpoint signing secret at rest
(remediation step R8.4; mechanism ADR-010 with remediation steps R2.3 and R2.3b; store, files and
binding [docs/secrets.md](../secrets.md); decision ADR-025). The endpoint secrets themselves do not
change: receivers keep verifying with the secret they have. Rotating one endpoint's webhook secret
is [signing-secret-rotation.md](signing-secret-rotation.md).

The commands are for the beta host (as root, release checkout in `/opt/hookrelay`), with `v1` as
the current version label and `v2` as the new one; use the real labels. The local stack uses the
same SQL through `docker compose exec -T postgres psql -U hookrelay -d hookrelay`, and environment
variables instead of files ([docs/secrets.md](../secrets.md#environment-matrix)).

## Trigger

- Planned: before the first paying customer, then yearly (paid production); also to retire
  format-1 ciphertexts, because a planted format-1 ciphertext stops decrypting only once its key
  leaves the key ring (ADR-010, residual risk).
- An operator with access to the store or the host leaves.
- The master key may be exposed, or a host or backup was compromised: start with
  [secret-compromise.md](secret-compromise.md) (cases 1 and 2), which uses this procedure.
- L-19 hygiene: a key was used where the reverted key-logging builds ran
  ([secret-compromise.md](secret-compromise.md), case 9).
- Symptom during or after a rotation: `SIGNING_UNAVAILABLE` preflight failures, endpoint creation
  or rotation answering 503, or a startup log line `Signing secret verification finished: ...
  undecryptable=` with a count above zero.

## Severity

- A planned rotation is a change, not an incident: no page. Each backend recreation interrupts the
  API for a few seconds (3 to 7 s in the drill; the edge answers 502 or 503 meanwhile, and clients
  retry); deliveries continue throughout, because rows under the old key stay readable through the
  key ring until step 6.
- Critical while a key that still encrypts active rows is missing from the key ring: deliveries to
  those endpoints fail their preflight (`SIGNING_UNAVAILABLE`, no attempt consumed), are retried
  and finally dead-lettered at the cycle horizon; creation and rotation keep working. Undo it at
  once (Rollback).

## Diagnosis

Key versions in use (the soft-deleted rows are listed separately: the job does not touch them):

```sql
SELECT signing_secret_key_version, count(*) FROM endpoints WHERE signing_secret_nonce IS NOT NULL GROUP BY 1;
SELECT CASE WHEN deleted_at IS NULL THEN 'active' ELSE 'soft-deleted' END AS state, signing_secret_key_version, signing_secret_format, count(*) FROM endpoints WHERE signing_secret_nonce IS NOT NULL GROUP BY 1, 2, 3 ORDER BY 1, 2, 3;
SELECT count(*) FROM endpoints WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL AND (signing_secret_format <> 2 OR signing_secret_key_version IS DISTINCT FROM 'v2');
```

The third query is ADR-010's zero-remaining check for the new version `v2`: it counts the active
rows the job still has to migrate (format 1, another version, or no version). Run SQL on the beta
host with
`docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T postgres psql -U postgres -d hookrelay`.

The configured version, the one-shot switches, the rendered key ring (version labels only) and
what the running backend mounted:

```shell
grep -E '^SIGNING_(KEY_VERSION|REENCRYPT_ON_STARTUP|VERIFY_ON_STARTUP)=' /opt/hookrelay/deploy/.env.prod
ls /run/hookrelay/secrets/hookrelay.signing.decryption-keys
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T backend ls /run/secrets/hookrelay.signing.decryption-keys
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml logs --no-log-prefix backend | grep -E 'Signing secret (re-encryption|verification)'
```

Signing failures of the worker:

```promql
sum by (reason) (increase(hookrelay_delivery_preflight_failures_total[15m]))
```

## Actions

Preconditions: every instance runs a build of remediation step R2.3 or later (every beta release
does); a verified backup taken within the last 24 hours (step R8.5), because step 3 rewrites
ciphertexts; the maintainer's machine has `sops` and the maintainer identity, the host has `sops`,
and the operator's workstation holds the host identity for the unlock path of step R8.4b
([docs/secrets.md](../secrets.md#the-secret-store-sops-with-age-private-beta)).
No maintenance window is needed. Keep the operations project's canary endpoint (an endpoint of the
operator's own project, subscribed to a test event type, on the staging receiver of
`deploy/staging-receiver/`) from before the rotation: it proves step 4.

1. **Generate the new key in the store** (maintainer's machine). In `sops edit
   hookrelay.prod.enc.yaml`, rename the entry `hookrelay.signing.encryption-key` to
   `hookrelay.signing.decryption-keys.v1` without changing its value, and add a new
   `hookrelay.signing.encryption-key` whose value is the output of `openssl rand -base64 32`,
   generated inside the editor. Commit the encrypted file to the operations repository and copy it
   to the host: `install -m 0600 hookrelay.prod.enc.yaml /etc/hookrelay/hookrelay.prod.enc.yaml`.
2. **Render, relabel and redeploy** (from the workstation that holds the host identity; `hr-beta`
   is the host's SSH alias), on the running, unlocked host:

   ```bash
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey
   ssh hr-beta "sudo sed -i 's/^SIGNING_KEY_VERSION=v1\$/SIGNING_KEY_VERSION=v2/' /opt/hookrelay/deploy/.env.prod"
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh'
   ```

   Run the three commands back to back, in this order. Never relabel before the render: a
   deployment between the two (another operator's unlock, say) would start the backend with
   `SIGNING_KEY_VERSION=v2` while the mounted key is still the old one, and `deploy.sh` would not
   refuse it (`v2` is not a retired version yet): endpoint secrets written then would be encrypted
   with the old key under the label `v2`, and after the render, where `v2` is the new key and the
   old one is `decryption-keys/v1`, they could not be decrypted. With the render first,
   `render-secrets.sh` updates the mounted files in place, while the running backend keeps
   `SIGNING_KEY_VERSION=v1` in its environment until `deploy.sh` recreates it. If the backend
   restarts in that window (a crash, a Docker daemon restart, a reboot), it finds the new key
   labelled `v1` next to the retired `v1` and refuses to start with `Invalid or duplicate signing
   key version`; Docker's restart policy then keeps restarting it. This is fail-safe: nothing was
   written with the wrong label. Resolve it by finishing this step (the `sed` line if it has not run
   yet, then `deploy.sh`), not by the Rollback section. After a reboot in that window the host is
   locked: unlock it (`unlock.sh`, which renders the same store), then the `sed` line and `deploy.sh`.

   The script prints `rendered hookrelay.signing.decryption-keys/v1 (retired signing key v1)`;
   `deploy.sh` refuses a label that is also a retired version and recreates the backend, because
   its environment changed. Verify: readiness, then the first Diagnosis query still shows the `v1`
   rows; rotate the canary's secret (`POST /v1/endpoints/{id}/rotate-secret` with the operations
   project's key) or create a new canary, and the query shows a `v2` row: new writes use the new key.
3. **Re-encrypt with the R2.3 job.** Set `SIGNING_REENCRYPT_ON_STARTUP=true` and
   `SIGNING_VERIFY_ON_STARTUP=true` in `deploy/.env.prod` and run `deploy/bin/deploy.sh`. On startup
   the job migrates every active row that is not format 2 under `v2`, in batches of 100, one short
   transaction per batch, skipping rows that another writer holds; then the verification decrypts
   every active row. Read both reports (Diagnosis, last shell line):
   `Signing secret re-encryption finished: scanned=<n>, reencrypted=<n>, undecryptable=0` and
   `Signing secret verification finished: scanned=<m>, undecryptable=0`.
   - `Signing secret re-encryption stopped ...` means a failed write (usually the database): fix
     the cause and run `deploy/bin/deploy.sh --recreate-backend` with the switch still `true`;
     committed batches stay re-encrypted and the job resumes.
   - `undecryptable` above zero lists endpoint ids whose secret could not be read even with the key
     ring; they were unusable before the rotation as well. Their projects rotate them
     (`POST /v1/endpoints/{id}/rotate-secret`).
   - The zero-remaining query (Diagnosis, third line) must return 0; rows skipped because they were
     locked need one more run.
   - **Soft-deleted rows are not re-encrypted** (decision). The job and the verification select
     `deleted_at IS NULL` only; a deleted endpoint is never signed for again and cannot be restored
     through the API. Its ciphertext keeps the old version until remediation step R5.2's retention
     purges the row, and becomes unreadable once that key leaves the key ring in step 6, which is
     the intended outcome. Copies in backups are covered by the escrow of step 5.

   Then set both switches back to `false` and run `deploy/bin/deploy.sh` again.
4. **Verify one real delivery.** Send an event of the canary's type with the operations project's
   key; on the staging receiver, verify the signature of the received request with the canary's
   secret as [docs/receiving-webhooks.md](../receiving-webhooks.md) sections 4 to 6 describe
   (`verify_webhook_signature` in `scripts/verify-compose.py` is a reference implementation). The
   canary was re-encrypted in step 3, and its secret is the one it had before the rotation.
5. **Escrow the old key; do not destroy it.** Backups taken before step 3 contain `v1`
   ciphertexts, and restoring one needs `v1` again (ADR-010). In `sops edit
   hookrelay.escrow.enc.yaml` add `hookrelay.signing.decryption-keys.v1` with the old key's value
   and a comment with today's date and the date the last backup containing `v1` rows expires
   (today plus 45 days: the 35-day maximum backup lifetime of
   [backup-restore.md](../operations/backup-restore.md#retention-and-encryption-rules) plus a 10-day margin). Set a calendar reminder
   for that date (step 7).
6. **Remove the old key from the host.** First check that no queued email is still encrypted
   under it: the master key also encrypts the stored content of waiting email messages
   ([EMAIL_PLAN.md](../EMAIL_PLAN.md) Section 9.4), and a message whose key version is gone fails
   `CONTENT_UNAVAILABLE`:

   ```sql
   SELECT content_key_version, count(*) FROM email_messages WHERE content_key_version = 'v1' AND state IN ('PENDING', 'SENDING', 'RETRY_SCHEDULED') GROUP BY content_key_version;
   ```

   No row means none: this happens on its own within the invitation lifetime (7 days) plus the
   23-hour mail deadline after step 2, while email is enabled. With `HOOKRELAY_EMAIL_ENABLED=false`
   the dispatch loop does not run, so waiting rows keep their content and key version until email is
   enabled again ([email-delivery.md](email-delivery.md#rollback)). In an emergency rotation you may remove the key earlier; the
   remaining messages fail and the affected invitations are re-sent by re-inviting. Then, in
   `sops edit hookrelay.prod.enc.yaml`, delete
   `hookrelay.signing.decryption-keys.v1`, commit, copy to the host, then from the workstation:

   ```bash
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey
   ssh hr-beta "sudo sed -i 's/^SIGNING_VERIFY_ON_STARTUP=false\$/SIGNING_VERIFY_ON_STARTUP=true/' /opt/hookrelay/deploy/.env.prod"
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh'
   ```

   The same order as step 2: render, then the switch, then the deployment that applies both.

   The key ring is now empty; the verification report must say `undecryptable=0`, the first
   Diagnosis query shows `v1` only for soft-deleted rows, and a canary delivery verifies as in
   step 4. Set `SIGNING_VERIFY_ON_STARTUP=false` and run `deploy/bin/deploy.sh` again. From here
   on, a format-1 or `v1` ciphertext planted in the database no longer decrypts.
7. **Destroy the old key** after the reminder date, once no backup containing `v1` rows remains
   (`scripts/backup/pgbackrest.sh info`: a host that was locked or off delays expiry beyond 35 days,
   [backup-restore.md](../operations/backup-restore.md#retention-and-encryption-rules); or every
   such backup was restored and re-encrypted in a drill): delete the entry from the
   escrow store and commit. Earlier revisions of both stores stay in the operations repository's
   history, readable by every identity that was a recipient then; if this rotation answers a
   compromise, also re-key the stores with new recipients
   ([secret-compromise.md](secret-compromise.md), case 5).

## Verification

- The zero-remaining query returns 0, the first Diagnosis query shows the new version only for
  active rows, and the last verification report says `undecryptable=0`.
- A canary delivery verifies with the canary's unchanged secret.
- `hookrelay_delivery_preflight_failures_total{reason="SIGNING_UNAVAILABLE"}` does not increase.
- After step 6, `/run/secrets/hookrelay.signing.decryption-keys` in the backend is empty.

Drill record (2026-12-04, remediation step R8.4): the whole procedure, with the R2.3 job, ran once
on the local Compose stack (`docker-compose.yml`, keys as environment variables, the retired key as
`HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1`) and once on the beta topology (`deploy/compose.prod.yml` with
`deploy/compose.smoke.yml`, files rendered by `render-secrets.sh`, the retired key in the key-ring
directory, the `prod` profile), with three active endpoints and one soft-deleted endpoint created
under `v1`. Both runs gave the same results:

| Point | First Diagnosis query | Reports and checks |
|---|---|---|
| Before | `v1` 4 (3 active, 1 soft-deleted) | canary delivered, signature verified |
| After step 2 | `v1` 3, `v2` 2 (a new canary and one rotated endpoint) | the `v1` canary still delivered and verified through the key ring |
| Rollback drill (old key removed too early, then re-added) | unchanged | verification `scanned=4, undecryptable=2`; the `v1` canary's delivery `RETRY_SCHEDULED` with `SIGNING_UNAVAILABLE` and 0 attempts; after re-adding the key `undecryptable=0` and that same delivery was signed and delivered |
| After step 3 | `v1` 1 (the soft-deleted row), `v2` 4 | re-encryption `scanned=2, reencrypted=2, undecryptable=0`; verification `scanned=4, undecryptable=0`; zero-remaining query 0 |
| Step 4 | unchanged | both canaries delivered; signatures verified with the secrets returned at creation |
| After step 6 | unchanged | key ring empty; verification `scanned=4, undecryptable=0`; both canaries delivered and verified; no key, password or secret in any container log |

Each backend recreation took 3 to 7 s until the API answered again.

## Rollback

- **A key that encrypts rows is missing** (step 6 done too early, a key ring entry lost, a wrong
  version label): re-add the key under its version as `hookrelay.signing.decryption-keys.<version>`
  (from the escrow store after step 5), render, and run `deploy/bin/deploy.sh --recreate-backend`.
  No data changes; rescheduled deliveries are signed when they are next due, because a preflight
  failure consumes no attempt. Deliveries already dead-lettered with `SIGNING_UNAVAILABLE` are
  replayed by their projects ([signing-secret-rotation.md](signing-secret-rotation.md), Actions
  step 3). This path was tried in the drill.
- **Before step 3, to abandon the rotation:** first stop the backend so no new secret write and no
  `unless-stopped` restart can load the restored `v1` key while `SIGNING_KEY_VERSION` is still
  `v2`:
  `docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop backend`.
  Then run the first Diagnosis query again while the backend is stopped.
  - If no `v2` row exists: restore the previous store revision, set `SIGNING_KEY_VERSION=v1`, render
    and run `deploy/bin/deploy.sh` (which starts the backend with `v1`).
  - If any `v2` row exists: in the store, save the current `hookrelay.signing.encryption-key`
    under `hookrelay.signing.decryption-keys.v2`. Restore `hookrelay.signing.encryption-key` from
    the current value of `hookrelay.signing.decryption-keys.v1`, then remove that `v1` decryption
    entry. Set `SIGNING_KEY_VERSION=v1`, render and run `deploy/bin/deploy.sh`. Keep the `v2`
    decryption entry until the job has migrated the rows encrypted with that key.
- The re-encryption job is not undone and needs no undo: its rows stay readable with the new key,
  and the plaintext secrets did not change.

## Escalation

Escalate to the HookRelay maintainer when the verification reports undecryptable rows that were
readable before the rotation, when the job stops again after the database is healthy
([database-outage.md](database-outage.md)), or when the rotation answers a suspected compromise
([secret-compromise.md](secret-compromise.md), [incident-response.md](incident-response.md)). The
paging route is defined by R8.6.
