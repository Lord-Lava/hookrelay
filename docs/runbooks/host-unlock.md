# Unlock the beta host after a boot

Procedure runbook for the locked beta host (remediation step R8.4b,
[ADR-025](../architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred),
[docs/secrets.md](../secrets.md#where-the-files-live-tmpfs-and-the-unlock)). The rendered secrets
live in tmpfs (`/run/hookrelay/secrets`) and the host's age identity on no disk of the VM, so after
every boot (a VM start after the daily auto-shutdown, a reboot, Azure maintenance, a host failure)
the host is **locked**: Docker starts Caddy but refuses every container that mounts a secret, and
every scheduled job refuses to run. Nothing unlocks it but the operator, from the workstation that
holds the identity.

Commands below run on the operator's workstation (`hr-beta` is the SSH alias of the beta host) or,
where they start with `sudo` or are marked "on the host", as root on the host with the release
checkout in `/opt/hookrelay`.

## Trigger

- A failed run of the **Beta host check** workflow (`.github/workflows/beta-host-check.yml`, every
  15 minutes; GitHub's failed-workflow e-mail): this is what pages today, because the beta does not
  run Prometheus yet ([observability.md, Host lock state](../observability.md#host-lock-state)).
  Open the run from the e-mail and read its error annotation:
  - `answered HTTP 503` (or 502, 504): the host is locked or its backend is down. Run Diagnosis
    below: `host: LOCKED` means this runbook, Action 1; `host: unlocked` means the backend is down
    ([backend-down.md](backend-down.md)). A run that lands between `az vm start` and the unlock
    fails this way once; after the unlock the next run passes.
  - `does not resolve`: the A record of the API host is missing or wrong (the static address does
    not change while the VM is off); fix DNS, the host itself may be fine.
  - `TLS ... failed`: the certificate is expired, not trusted or for another name
    ([certificate-acme-failure.md](certificate-acme-failure.md)).
  - any other status, or `did not answer in time`: Caddy or the backend answers wrongly; start with
    [backend-down.md](backend-down.md).

  A passing run with the notice `VM off (expected under the nightly auto-shutdown)` is normal while
  the VM is deallocated. The check cannot see a locked host whose Caddy is down as well: such a VM is
  up but accepts no connection on 443, which reads as off, so after a planned start always confirm
  the unlock yourself (Verification).
- Alert `HookRelayHostLocked` (critical): the host booted more than 15 minutes ago and is still
  locked. It pages once Prometheus and Alertmanager run for the beta
  ([observability.md, Host lock state](../observability.md#host-lock-state)).
- Alert `HookRelayHostStateMissing` (critical): the host's node exporter is scraped but exports no
  lock state, so `HookRelayHostLocked` cannot fire. `hookrelay-host-state.service` failed or is not
  enabled (`systemctl status hookrelay-host-state.service`; deploy/README.md, Provisioning order,
  step 9): treat the host as locked until `host-state.py status` says otherwise, and enable the unit.
- Alert `HookRelayHostSecretStorageUnsafe` (warning): the 15-minute storage check
  (`hookrelay-storage-check.timer`, `host-state.py check-storage`) refused, or has not run for an
  hour. `sudo journalctl --unit hookrelay-storage-check.service --since -1h` names the reason; the
  fixes are those of Action 2 (unencrypted swap: `sudo swapoff --all` at once, then remove it; an
  identity on disk: secret-compromise.md case 5). Swap that was active while the host was unlocked
  may have received rendered secrets: tell the maintainer, who decides on rotation
  ([secret-compromise.md](secret-compromise.md)). A stale check: `systemctl status
  hookrelay-storage-check.timer`.
- While the host is locked `HookRelayTargetDown` does not fire (its expression excludes a locked
  host), so the first 15 minutes after a boot page nothing and the lock pages once.
- After you start the VM (`az vm start`, for example after the 19:00 UTC auto-shutdown): every start
  needs an unlock, and a start without one is this runbook.
- `https://<api host>/v1/endpoints` answers 503 and the sign-in host answers 502, while
  `deploy/bin/deploy.sh` last succeeded (Caddy runs, the backend and Keycloak do not). Since v0.4.1
  that 503 is Caddy's own answer when no backend is ready, whatever the cause: the API's database
  problem document (detail `Database is temporarily unavailable`) with `Retry-After: 2` and without
  an `X-Request-Id`, so its detail alone does not mean that PostgreSQL is down; before v0.4.1 it had
  no body.
- `systemctl list-units --failed 'hookrelay-job@*'` lists scheduled jobs, and the journal says
  `refusing <job>: the host is locked`.

## Severity

Critical while the host is locked: events are not accepted (the API answers 503), webhooks are not
delivered, the dashboard cannot sign in, and no backup runs. Accepted events and the WAL archive up
to the shutdown are safe on the data disk and in the backup container; the outage lasts until the
unlock.

## Diagnosis

On the host: since when it runs, whether it is locked, and why a job was refused:

```shell
uptime --since
sudo /opt/hookrelay/deploy/bin/host-state.py status
sudo docker ps --all
sudo systemctl list-units --failed 'hookrelay-job@*'
sudo journalctl --unit 'hookrelay-job@*' --since -1d --no-pager --output cat | grep -E 'refusing|failed|succeeded'
sudo systemctl list-timers --all 'hookrelay-*'
```

`host-state.py status` prints `host: LOCKED` until a deployment of this boot succeeded, and for
every job its last success, its last scheduled time and `OVERDUE` when it has not succeeded since.
`docker ps` shows `caddy` up and the other containers `Exited`: Docker tried to start them once at
boot and failed, because their secret files (bind mounts) do not exist; it does not retry.

Whether the host still satisfies the storage rules that the unlock checks:

```shell
findmnt --noheadings --output FSTYPE --target /run/hookrelay
cat /proc/swaps
sudo ls -la /etc/hookrelay
```

The first prints `tmpfs`; `/proc/swaps` lists no area other than dm-crypt or zram; no age identity
lies in `/etc/hookrelay` (`check-secret-storage.py` names any it finds).

With Prometheus (once the host state is scraped):

```promql
hookrelay_host_unlocked
time() - hookrelay_host_boot_time_seconds
sum by (task) (hookrelay_host_task_refusals_total)
time() - hookrelay_host_task_last_success_timestamp_seconds
```

## Actions

1. **Unlock**, from the workstation, with the host identity on standard input (from its file, or
   piped from the password manager's command-line client):

   ```shell
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hr-beta-host.agekey
   ```

   `sudo` must not ask for a password here: the command has no terminal (`sudo: a terminal is
   required` otherwise), and `ssh -t` would give standard input a terminal, which `unlock.sh`
   refuses. Azure gives its admin user `deploy` passwordless `sudo` today. A later sudoers
   hardening must keep a passwordless rule at least for this command, for example
   `deploy ALL=(root) NOPASSWD: /opt/hookrelay/deploy/bin/unlock.sh` in a file under
   `/etc/sudoers.d` (checked with `visudo -cf`), and must not add `LOG_INPUT` or `log_input` for it
   (docs/secrets.md, "The rules and their checks"), or the host can no longer be unlocked safely.

   `unlock.sh` refuses a terminal on standard input, checks that the secrets directory is on tmpfs,
   that no unencrypted swap is active and that no age identity is on a disk, removes what an earlier
   unlock killed by SIGKILL left in `/run/hookrelay`, copies the identity into a private 0600 file in
   tmpfs, renders the secrets and deletes the file. Then, as the transient unit
   `hookrelay-unlock-deploy.service` (it follows the unit's journal and returns its result), it runs
   `deploy/bin/deploy.sh` (which records the unlock) and starts every scheduled job that is overdue
   through its unit, one after another (`systemctl start hookrelay-job@<job>.service`, waiting for
   each). It ends with
   `unlock: unlocked`. Running it again is safe; while one unlock renders, a second is refused
   (`another unlock.sh is running on this host`), and while a deployment runs (another unlock's
   `deploy.sh`, or `deploy.sh` run by hand), an unlock and `--render-only` are refused before they
   read the identity (`a deployment is running`): wait for it to end, then run it again.

   The deployment and the overdue jobs run under systemd: their output is in the journal
   (`sudo journalctl --unit hookrelay-unlock-deploy.service`, Diagnosis), and if the SSH session drops
   once the identity file is deleted, during `deploy.sh` or a long job (Sunday's full backup), both
   still complete; check the result with `host-state.py status`. An unlock while that unit still
   runs is refused (`the deployment of an earlier unlock is still running`). A job its timer had
   already started is not run a second time: the unit re-checks under the job lock that it is still
   overdue.
2. **It refuses before reading the identity** (`check-secret-storage: ...`):
   - not on tmpfs: `HOOKRELAY_SECRETS_DIR` in `deploy/.env.prod` must be `/run/hookrelay/secrets`;
   - unencrypted swap: `sudo swapoff --all` and remove the swap entry from `/etc/fstab` (and any swap
     that someone configured for Azure's resource disk), then unlock;
   - an age identity on disk: that identity has been on a disk and is in the disk's snapshots. Treat
     it as exposed ([secret-compromise.md](secret-compromise.md), case 5): delete the file, then the
     maintainer replaces the identity before the next unlock.
3. **The render fails** (`could not decrypt ...`): the identity is not a recipient of the store, or
   the store on the host is not the current one. Compare `age-keygen -y hr-beta-host.agekey` on the
   workstation with the recipients in the operations repository's `.sops.yaml`; the maintainer
   re-encrypts the store (`sops updatekeys`) and copies it to `/etc/hookrelay/hookrelay.prod.enc.yaml`.
   Refused before the render, with nothing rendered:
   - `standard input holds a post-quantum age identity`: the file was created by age-keygen 1.4.0
     or later without `-pq=false` (`AGE-SECRET-KEY-PQ-1...`; `age-keygen -y` prints `age1pq1...`),
     and `unlock.sh` accepts only a classic X25519 identity. The maintainer replaces it with a
     classic one, created with `age-keygen -pq=false`, as in Action 4
     ([docs/secrets.md, Key type](../secrets.md#the-secret-store-sops-with-age-private-beta));
   - `standard input holds no age identity`: standard input is not an age identity file at all
     (a recipient, a password, a truncated or wrong file).
4. **The identity is lost**: the store is also encrypted to the maintainer's identity, so nothing is
   lost. The maintainer creates a new host identity off the host (a classic X25519 key,
   `age-keygen -pq=false`, [docs/secrets.md, Key type](../secrets.md#the-secret-store-sops-with-age-private-beta)), replaces the old recipient in
   `.sops.yaml`, runs `sops updatekeys --yes hookrelay.prod.enc.yaml`, copies the store to the host
   and unlocks with the new identity ([docs/secrets.md](../secrets.md#the-secret-store-sops-with-age-private-beta)).
5. **`deploy.sh` fails** after the render: the secrets are rendered and the identity is deleted;
   follow the message, [backend-down.md](backend-down.md) or
   [deploy-rollback-rollforward.md](deploy-rollback-rollforward.md), then run `unlock.sh` again.
6. **An overdue job fails** (exit status 3, `the host is unlocked and deployed, but an overdue job
   did not succeed`): the stack serves. Read the job's journal
   (`sudo journalctl --unit hookrelay-job@backup-diff.service --since -1h`, or the job named) and run
   it again on the host through its unit with `sudo systemctl start hookrelay-job@backup-diff.service`;
   backup failures are in [backup-restore.md](../operations/backup-restore.md).

## Verification

- `unlock.sh` printed `unlock: unlocked`; `deploy.sh`'s smoke passed (401 with HSTS for the API,
  the sign-in host's discovery document).
- On the host, `sudo /opt/hookrelay/deploy/bin/host-state.py status` prints `host: unlocked at ...`
  and no `OVERDUE`; `sudo systemctl list-units --failed 'hookrelay-job@*'` lists nothing after
  `sudo systemctl reset-failed 'hookrelay-job@*'`.
- No identity or decrypted render directory is left:
  `sudo find /run/hookrelay -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' \)` prints
  nothing.
- The next run of the Beta host check passes with `answered HTTP 401`; to confirm at once, start it
  by hand (Actions tab, "Run workflow", or `gh workflow run beta-host-check.yml`).
- `HookRelayHostLocked` resolves once Prometheus scrapes `hookrelay_host_unlocked 1`.

## Rollback

An unlock is undone by locking the host again, for example before maintenance or on a suspicion,
on the host:

```shell
sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop
sudo rm -rf /run/hookrelay/secrets
sudo find /run/hookrelay -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' \) -exec rm -rf -- {} +
sudo /opt/hookrelay/deploy/bin/host-state.py lock
```

The containers stop, the rendered secrets leave memory (the `find` removes an identity directory or
a decrypted render directory that an unlock killed by SIGKILL left behind), the scheduled jobs
refuse again and `hookrelay_host_unlocked` returns to 0. Run it when no unlock is in progress. A
reboot does the same. Unlock again with Action 1.

Today this lock does not page. The `stop` above also stops Caddy, so the Beta host check finds no
connection on 443, reads the host as off and passes with its "VM off" notice: this is the check's
no-connection blind spot ([observability.md, Host lock state](../observability.md#host-lock-state)),
and the check sees nothing until the unlock. A lock that leaves Caddy serving does page: after a
reboot, Caddy starts and answers 503 until the unlock, and every run fails. For a planned reboot
that will stay locked, the maintainer disables the workflow first
(`gh workflow disable beta-host-check.yml`, or the Actions tab) and re-enables it after the unlock
(`gh workflow enable beta-host-check.yml`). The maintainer does both, because GitHub sends a
re-enabled scheduled workflow's notifications to whoever re-enabled it. Once alerting runs, the boot
is long past, so `HookRelayHostLocked` fires at its next evaluation: create a silence for it first,
for the planned duration and with the reason (Alertmanager UI, or
`amtool silence add alertname=HookRelayHostLocked --duration=2h --comment='planned lock: <reason>'`),
and expire the silence after the unlock.

## Escalation

Escalate to the HookRelay maintainer when the identity is lost or may be exposed (Actions 2 and 4,
[secret-compromise.md](secret-compromise.md)), when the store cannot be decrypted, or when the host
reboots without a known cause (Azure maintenance appears in the VM's activity log; a host failure in
`az vm get-instance-view`): repeated unplanned reboots mean repeated outages until each unlock, which
is the accepted consequence of ADR-025 that the maintainer reviews. Follow
[incident-response.md](incident-response.md) for an outage that customers notice.
