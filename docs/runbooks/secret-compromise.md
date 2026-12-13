# Secret compromise

Procedure runbook for a leaked or possibly leaked secret of the beta deployment (remediation step
R8.4; inventory, store and injection in [docs/secrets.md](../secrets.md); decision ADR-025). Each
case below says what the holder of the secret can do, what to rotate in which order, and how to
check it. A suspected exposure is handled as an exposure.

Commands run as root on the beta host, release checkout in `/opt/hookrelay`. `compose` below stands
for `env -i PATH="$PATH" HOME=/root docker compose --env-file /opt/hookrelay/deploy/.env.prod -f
/opt/hookrelay/deploy/compose.prod.yml` (the scrubbed environment of `deploy.sh`). Store edits
happen on the maintainer's machine with `sops edit` and reach the host as described in
[docs/secrets.md](../secrets.md#the-secret-store-sops-with-age-private-beta); every value is
generated inside the editor and never printed. "Render" means the unlock path of step R8.4b
(ADR-025), from the workstation that holds the host identity, which renders into the tmpfs
directory `/run/hookrelay/secrets` and changes no container:

```bash
ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey
```

## Trigger

- A secret value appeared in a repository, log, ticket, chat, screenshot, crash dump or backup
  that left its controls, or a device holding the store or an age identity was lost.
- Signs of use by someone else: API traffic from unknown clients (`HookRelayAuthFailureSpike`
  together with successful authentications), unknown database or broker connections, receivers
  reporting webhooks HookRelay did not send, revoked certificates.
- The beta host, a backup, or the operations repository was accessed by someone without
  authorisation.
- L-19: a key was used in an environment where the reverted key-logging builds ran (case 9).

## Severity

Critical for cases 1, 2 and 5 (the signing secrets of every customer are, or may become, known);
critical for cases 3 and 4 while an unknown party may hold a live credential; critical for case 6
for the affected project (other tenants are not exposed); warning for case 7 (the worst outcome is
an outage through certificate revocation) and for case 8 unless the backups and their passphrase
leaked together (then case 2). Case 9 is planned hygiene.

## Diagnosis

Who reached the host, which stores are present, their modes, and that no identity lies on a disk
(the host identity never does, ADR-025; the check names any it finds):

```shell
last -n 20
journalctl -u ssh --since -7d --no-pager | grep -E 'Accepted|Failed' | tail -n 20
stat -c '%U %a %y %n' /etc/hookrelay/hookrelay.prod.enc.yaml /run/hookrelay/secrets /run/hookrelay/secrets/hookrelay.signing.decryption-keys
/opt/hookrelay/deploy/bin/check-secret-storage.py --path /run/hookrelay/secrets
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T rabbitmq rabbitmqctl list_connections user peer_host connected_at
```

Who is connected to the database (only the backend, `172.29.0.20` on the data network, should be),
which keys were used recently, and how many endpoints and projects a signing-key leak touches:

```sql
SELECT usename, client_addr, backend_start, state FROM pg_stat_activity WHERE datname = 'hookrelay' ORDER BY backend_start;
SELECT id, project_id, key_prefix, created_at, last_used_at, revoked_at FROM api_keys WHERE revoked_at IS NULL ORDER BY last_used_at DESC NULLS LAST LIMIT 20;
SELECT count(*) AS signed_endpoints, count(DISTINCT project_id) AS projects FROM endpoints WHERE deleted_at IS NULL AND signing_secret_nonce IS NOT NULL;
SELECT project_id, count(*) FROM endpoints WHERE deleted_at IS NULL AND enabled GROUP BY project_id ORDER BY count(*) DESC LIMIT 20;
```

Authentication outcomes and signing failures:

```promql
sum by (outcome) (rate(hookrelay_auth_requests_total[5m]))
sum by (reason) (increase(hookrelay_delivery_preflight_failures_total[1h]))
```

`last_used_at` is sampled (at most one write per sampling window), so it shows recent use, not
every request. Preserve evidence before restarting anything
([incident-response.md](incident-response.md)).

## Actions

1. **Signing master key only** (the key leaked; no copy of the database or of a backup with its
   passphrase left the host). Without ciphertexts the key reveals nothing, but every later copy of
   the database would. Rotate at once with
   [signing-master-key-rotation.md](signing-master-key-rotation.md) and run its step 6 right
   after step 4: the leaked key leaves the host the same day. Escrow it (step 5) only while
   backups from before the re-encryption must stay restorable; those backups now depend on the
   confidentiality of their passphrase. Endpoint secrets need no rotation.
2. **Signing master key and the database contents** (or a backup together with its passphrase).
   The holder can decrypt every endpoint signing secret and forge webhooks to every customer.
   Rotating the master key alone does not help: the secrets themselves are known.
   1. Rotate the master key (case 1), so that new secrets are protected by a key the holder lacks.
   2. Every endpoint secret must be replaced. There is no operator API for it (ADR-010); each
      project rotates its endpoints with its own key, `POST /v1/endpoints/{endpointId}/rotate-secret`
      (the new secret is returned once), and updates its receiver.
   3. Stop-gap per project, while it has not rotated: disable its endpoints, so that no legitimate
      webhook is signed with a known secret and the customer can treat every webhook as untrusted
      until it rotates. Queued deliveries wait (ADR-019) and expire at their cycle horizon if the
      endpoint stays disabled; the project re-enables each endpoint after rotating it
      (`POST /v1/endpoints/{endpointId}/enable`). With the project id from the Diagnosis:

      ```sql
      UPDATE endpoints SET enabled = false, updated_at = now() WHERE project_id = '22222222-2222-4222-8222-222222222222' AND deleted_at IS NULL;
      ```

   4. Tell every project, through its known contact, never through a webhook:

      ```text
      Subject: Action required: rotate your HookRelay webhook signing secrets

      Signing secrets of HookRelay endpoints may have been exposed between <start, UTC> and
      <end, UTC>. A third party could sign requests that pass verification. Until you rotate,
      treat every webhook as untrusted and confirm events through GET /v1/events/{eventId}.
      For each endpoint: call POST /v1/endpoints/{endpointId}/rotate-secret, install the
      returned secret in your receiver, then POST /v1/endpoints/{endpointId}/enable if we
      disabled it. API keys were not exposed (only their hashes are stored).
      ```

   5. A database copy also exposes event payloads and delivery history: decide on customer and
      regulatory notification with the maintainer ([incident-response.md](incident-response.md)).
      If the host itself was compromised, continue with cases 3, 4, 5 and 7.
3. **PostgreSQL password** (`spring.datasource.password` of the role `hookrelay`, or
   `postgres-superuser-password` of `postgres`). The database port is never published, so a holder
   also needs a foothold on the data network or the host.
   1. Replace the value in the store and render. Running containers keep the old value; the new
      file is now on the host.
   2. Change the role's password from that file through standard input, in a session that logs no
      statement, so the value appears in no argument list and no server log:

      ```bash
      { printf '\\set new_password '; cat /run/hookrelay/secrets/spring.datasource.password; printf '\n'
        printf "SET log_statement = 'none';\nSET log_min_error_statement = 'panic';\nALTER ROLE hookrelay PASSWORD :'new_password';\n"
      } | compose exec -T postgres psql -U postgres -d hookrelay -v ON_ERROR_STOP=1
      ```

      For the superuser, use `postgres-superuser-password` and `ALTER ROLE postgres`.
   3. Immediately run `/opt/hookrelay/deploy/bin/deploy.sh --recreate-backend` (application role
      only): open sessions survive a password change, but the old backend's new connections would
      fail, so keep steps 2 and 3 back to back.
   4. End any session that is not the backend's:

      ```sql
      SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'hookrelay' AND usename = 'hookrelay' AND client_addr IS DISTINCT FROM '172.29.0.20' AND pid <> pg_backend_pid();
      ```

   The files and the roles must stay in step: PostgreSQL reads them only when it initialises an
   empty data directory, so the rendered file is the value a rebuild uses.
4. **RabbitMQ password** (`spring.rabbitmq.password` of the user `hookrelay`). A holder on the data
   network can publish to and consume from `hookrelay.*`.
   1. Replace the value in the store and render (this also renders
      `rabbitmq-application-password.conf`).
   2. Change it in the broker, the value on standard input:

      ```bash
      { cat /run/hookrelay/secrets/spring.rabbitmq.password; echo; } | compose exec -T rabbitmq rabbitmqctl change_password hookrelay
      /opt/hookrelay/deploy/bin/deploy.sh --recreate-backend
      compose exec -T rabbitmq rabbitmqctl close_all_user_connections hookrelay 'credentials rotated'
      ```

      Open connections survive a password change; closing them all ends any foreign one, and the
      new backend reconnects with the new password at once.
   3. Check for consumed or injected notifications: fan-out rejections and published events
      without a fan-out ([broker-dlq-growth.md](broker-dlq-growth.md)).
5. **An age identity.** With the host identity and the encrypted store (on the host and in the
   operations repository, history included), every secret of the live store is known; with the
   maintainer identity, the escrow store's retired keys as well. The host identity lives off the
   host (the operator's password manager or workstation) and on the host only in tmpfs during an
   unlock; an identity found on a disk of the host (`check-secret-storage.py` and `unlock.sh` refuse
   one) is exposed, together with every snapshot of that disk.
   1. If the identity was found on a disk of the host, delete that file first: while it is there,
      `check-secret-storage.py` and `unlock.sh` refuse every render, so none of the rotations below
      could run. `shred` cannot guarantee erasure on a journaling file system or SSD-backed cloud
      storage, so the deletion only stops further use; the disk's snapshots are step 5.
   2. Generate a new identity off the host: on the workstation that will keep the host identity
      (`(umask 077 && age-keygen -pq=false -o hr-beta-host.agekey)`, a classic X25519 key, because
      `unlock.sh` refuses the post-quantum default of age-keygen 1.4.0 and later; leave out
      `-pq=false` on age-keygen older than 1.3.0, which has no such flag; `age-keygen -y` must print
      a recipient that starts with `age1` and not with `age1pq1`:
      [docs/secrets.md, Key type](../secrets.md#the-secret-store-sops-with-age-private-beta)), in the
      password manager for the maintainer's.
   3. On the maintainer's machine, replace the old recipient in `.sops.yaml`, then give each store
      the new recipients and a new data key: `sops updatekeys --yes hookrelay.prod.enc.yaml` and
      `sops rotate --in-place hookrelay.prod.enc.yaml` (the same for `hookrelay.escrow.enc.yaml`
      when the maintainer identity leaked), and copy the store to the host. `updatekeys` alone
      would keep the data key, which the old identity can still unwrap from an old revision. From
      now on only the new identity unlocks.
   4. Rotate every value in the store: cases 1 (case 2 if the database or a backup with its
      passphrase also leaked), 3, 4 and 8. Each of them renders through `unlock.sh` with the new
      host identity on standard input. Old revisions stay readable with the old identity.
   5. Remove the old identity wherever else it was kept, and delete or protect the snapshots and
      images of a disk that held it
      ([docs/secrets.md, Migrating a host](../secrets.md#migrating-a-host-deployed-with-the-r84-procedure));
      a rebuilt host is the clean answer. Then unlock with the new identity and verify (below).
6. **An API key.** Revoke exactly that key; the next request with it is answered 401, because
   `ApiKeyAuthService` checks `revoked_at IS NULL` on every request. With the id and project from
   the Diagnosis:

   ```sql
   UPDATE api_keys SET revoked_at = now() WHERE id = '44444444-4444-4444-8444-444444444444' AND project_id = '22222222-2222-4222-8222-222222222222' AND revoked_at IS NULL;
   ```

   Issue a new key ([deploy/README.md](../../deploy/README.md#provisioning-order), step 6) and
   review the project's endpoint audit trail ([api-key-compromise.md](api-key-compromise.md)).
7. **The Caddy ACME account key or a certificate key** (the `caddy_data` volume). The account key
   lets its holder revoke the API's certificates; a certificate key, with control of traffic or
   DNS, lets it impersonate the API. If a certificate key may be exposed, revoke that certificate
   first (Let's Encrypt accepts a revocation signed with the account key or the certificate key;
   Caddy has no revocation command). Then make Caddy register a new account and obtain new
   certificates:

   ```bash
   compose stop caddy && compose rm -f caddy
   docker volume rm hookrelay-prod_caddy_data
   /opt/hookrelay/deploy/bin/deploy.sh
   ```

   Respect Let's Encrypt's rate limits (five duplicate certificates per exact set of names per
   week): do it once, and check `https://<host>/v1/endpoints` before trying again
   ([certificate-acme-failure.md](certificate-acme-failure.md)).
8. **Backup credentials** (step R8.5). The SAS token: create a new stored access policy and token
   first (keeping the container limit of five policies in mind), put the new token into the store,
   render and recreate `postgres` with `unlock.sh --recreate-postgres` (on the running host; a locked
   host gets the plain `unlock.sh`, which starts every container) so PostgreSQL regenerates `/run/pgbackrest/pgbackrest.conf` with the new credential. Run
   `/opt/hookrelay/scripts/backup/pgbackrest.sh check` and confirm it succeeds before deleting the old
   policy. If the check fails, correct the replacement credential or configuration in the store and
   run `unlock.sh --recreate-postgres` again. Retry the check before proceeding,
   unless the immediate-revocation exception below applies. Then delete
   the compromised stored access policy, which revokes its token within 30 seconds
   ([deploy/azure/README.md](../../deploy/azure/README.md#10-storage-for-off-host-backups-beta),
   step 10, "Rotation"), wait 35 seconds for revocation propagation, run
   `/opt/hookrelay/scripts/backup/pgbackrest.sh check` to verify PostgreSQL succeeds with the new
   credential, and undelete any blobs deleted meanwhile
   (soft delete keeps them 7 days). If active attacker abuse cannot wait seconds for rotation, delete
   the exposed policy immediately (WAL archiving fails and retries safely while PostgreSQL waits),
   then create the replacement policy/token, render, recreate `postgres` and run
   `/opt/hookrelay/scripts/backup/pgbackrest.sh check`.
   The cipher passphrase: start a new repository at a new path with a new passphrase and a new full
   backup, drill it, then delete the old repository
   ([secrets.md, Rotating the backup cipher passphrase](../secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository));
   after a compromise run its step 8 as soon as steps 5 and 6 pass. Until then the existing backups
   stay readable with the old passphrase, so if the SAS leaked with it, this is case 2.
9. **L-19 historical key hygiene** (audit finding L-19: commits `aa3947e` and `30873a7` of PR #16
   logged the raw `X-Api-Key` of failed authentications at WARN and were reverted before merge).
   - [ ] List every environment where a build containing either commit ran: the PR #16 branch's
     CI runs and any shared or long-lived deployment of it.
   - [ ] List the API keys that were sent to those environments, valid or not.
   - [ ] Revoke and reissue each of them (case 6): a failed authentication logged the raw key too.
   - [ ] Delete the retained logs of those environments, including the GitHub Actions logs of
     those runs.
   - [ ] If one of those environments held real endpoint secrets, rotate its master key (case 1).
   - [ ] Confirm the current build logs no key: `scripts/verify-compose.py` and
     `scripts/verify-compose-prod.py --live` assert that no API key, password or signing key
     appears in any container log.
   - [ ] Record the outcome (environments found, keys revoked) in the incident log.
10. **Monitoring secrets** (ADR-040). The Alertmanager SMTP password (`alertmanager-smtp-password`, a
    Resend API key) sends mail as the notify domain: create a new key in Resend, put it into the
    store, and run `unlock.sh` (or `render-secrets.sh`, then `deploy.sh`). `deploy.sh` recreates
    Alertmanager when its mounted secret files differ from the rendered ones ("alertmanager recreated
    with the rotated secret files"), in every mode, a `--recreate-*` one included, because a
    bind-mounted file secret keeps the old file and SIGHUP does not reload it. Then revoke the old key in Resend and send a test alert (deploy/README.md,
    Monitoring, "Test the email path"). The ping URL (`alertmanager-heartbeat-url`) can only keep the
    host's check "up" or raise a false alarm: regenerate it in Healthchecks.io and deploy the same way.
    The Grafana administrator password is applied only when Grafana creates its database, so a
    recreate alone does not change it, and without one the container still mounts the old file:
    after rendering, recreate Grafana so it mounts the new file, then run `grafana cli admin
    reset-admin-password --password-from-stdin` inside the container with that file as standard
    input (deploy/README.md, Monitoring, "Grafana password rotation").

## Verification

- Case 1 and 2: the rotation runbook's Verification holds; every disabled endpoint is either
  rotated and re-enabled or deliberately left disabled; no receiver reports forged webhooks.
- Case 3: the backend is ready, `pg_stat_activity` lists only `172.29.0.20` for the role
  `hookrelay`, and a login with the old value fails.
- Case 4: `rabbitmqctl list_connections user peer_host` lists only the backend's address, and
  events fan out again (`hookrelay_fanout_messages_total` increases).
- Case 5: `sops decrypt` with the old identity fails on the current stores; `unlock.sh` works with
  the new host identity; `check-secret-storage.py` finds no identity at the locations it checks.
  Those are its configured paths only (`IDENTITY_PATHS`: `/etc/hookrelay/age.key`,
  `/root/hookrelay-backup.age.key` and SOPS's default `keys.txt` of root and `deploy`) and the files
  under `/etc/hookrelay`, not every file of the host's disks. A copy under another name or path
  passes it, so search the host's own file systems separately and record the result, for example
  as root: `grep -rlsI --exclude-dir=proc --exclude-dir=sys --exclude-dir=run --exclude-dir=docker -e AGE-SECRET-KEY- /`
  (text files only, `-I`; `/run` is tmpfs; Docker's data root, skipped for its size, holds the
  images and volumes: inspect `/srv/hookrelay-data/docker/volumes` by hand). Check shell histories,
  home directories, `/tmp`, `/var/tmp`, `/var/log/sudo-io` and the operations repository
  checkout, if any, explicitly; a match is a further exposure of the same identity.
- Case 6: a request with the revoked key answers 401 and `revoked_at` is set.
- Case 7: `https://<host>/v1/endpoints` answers 401 with a new certificate (new serial).
- Case 8: `pgbackrest check` (R8.5) succeeds with the new credential; the old token is refused.

## Rollback

A rotation or revocation is never undone: an exposed secret stays exposed. If a rotation breaks
something, fix forward: a missing signing key is re-added as a retired key
([signing-master-key-rotation.md](signing-master-key-rotation.md), Rollback); a refused database or
broker password is set again from the rendered file (case 3 or 4, step 2); a wrong store revision
is corrected in the store and rendered again. Disabled endpoints are re-enabled by their projects
(`POST /v1/endpoints/{endpointId}/enable`) once they have rotated.

## Escalation

Every case except a routine case 9 is a security incident: escalate to the HookRelay maintainer at
once and follow [incident-response.md](incident-response.md). Case 2, and every case where the
host was compromised, needs the maintainer's decision on customer and regulatory notification. The
paging route is defined by R8.6.
