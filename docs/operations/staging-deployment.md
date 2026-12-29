# Staging environment: readiness record and deployment procedure (R9.2)

Remediation step R9.2 runs its game day on a dedicated staging environment (ruling X-20,
[ADR-024](../architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)
amendment of R8.3a), never on the beta host `hr-beta`. This document is the readiness record of that
environment (section 1) and the ordered procedure that takes it from "provisioned and deallocated"
to "deployed, backed up, restore-verified and delivering end to end" (sections 3 to 22). The game
day itself is [staging-game-day.md](staging-game-day.md).

**Status (2026-12-14):** sections 3 to 21 were deployed with v0.3.0 on 2026-12-13 (UTC) by the
guided, resumable runner [`scripts/deploy-staging.sh`](../../scripts/deploy-staging.sh) (its header
lists the variables it needs; `--plan` prints the sections); the record is
[staging-deployment-report-2026-12-13.md](staging-deployment-report-2026-12-13.md). The runner's own
section 13 assertions did not run that day (a command in the check script read the rest of the script
from standard input; see the report's correction), while `deploy.sh`'s deployment smoke of section 13
did. On 2026-12-14 the upgrade to v0.3.2 ran section 13's assertions (ALL PASS at 21:28:34 UTC) and
`scripts/deploy-staging.sh --recheck 13` passed them again at 21:29:23 UTC
([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md), section 1). Section 22 is not
part of the runner. The game day (GD-1 to GD-7) is recorded separately in
`docs/verification/GAME_DAY_<date>.md`. The Azure resources, DNS, the backup storage and the staging
secret store were provisioned and verified by the maintainer on 2026-12-11 (section 1.1). The first
release candidate was v0.3.0, tagged on `262fa2f6` and released on 2026-12-12 (UTC); its game day of
2026-12-13 did not qualify. Game day 2's candidate was **v0.3.2** (the merge of pull request #120,
`071beb8c`), with **v0.3.1** (`63afdb1b`) as N-1, the rollback release; game day 2 failed on 2026-12-14 and 15
([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md)). A deployed host moves to a new
candidate with `scripts/deploy-staging.sh --upgrade` and then `--recheck 13`
([Upgrading a deployed host](#upgrading-a-deployed-host)); the runner deploys only the releases of
its [pinned table](#the-release-table). R9.1 has passed (Gate B), and the monitoring stack (pull
request #95) and the scripted real restore (pull request #97) are merged. Every command below was
checked against the repository's scripts and documents on `main` @ `262fa2f6`, the commit v0.3.0 is
tagged on, and the steps that v0.3.1 and v0.3.2 change against v0.3.2's (the upgrade subsection
lists them); the runner runs the same steps with its own guards.

**Public-repository hygiene.** This repository is public. Following the convention of the
[deployment log](deployment-log.md) (its header, and how `hr-beta` is recorded there), this
document names resource groups, VM names and sizes, networks, disks, regions and the public host
names, and it does **not** name the public IPv4 addresses, the operator's allowlisted address, the
backup storage account, the stored access policy and its expiry, the commit of the private
operations repository, or the paths of the operator's identity files. The commands read those values
from shell variables that the operator sets from the private record (the maintainer handoff and the
private operations repository). Some beta entries of the deployment log name stored access
policies, their expiries and commits of the operations repository; for staging these stay in the
private record as well.

## Contents

1. [Readiness record](#1-readiness-record)
2. [Conventions for the commands](#2-conventions-for-the-commands)
3. [Preconditions](#3-preconditions)
4. [Start both VMs](#4-start-both-vms)
5. [SSH and host verification](#5-ssh-and-host-verification)
6. [Release: download, digests and signatures](#6-release-download-digests-and-signatures)
7. [Release checkout on both hosts](#7-release-checkout-on-both-hosts)
8. [Host firewall (egress policy)](#8-host-firewall-egress-policy)
9. [SOPS and age on the staging host](#9-sops-and-age-on-the-staging-host)
10. [The encrypted staging store](#10-the-encrypted-staging-store)
11. [The staging environment file](#11-the-staging-environment-file)
12. [The staging receiver on hr-staging-receiver](#12-the-staging-receiver-on-hr-staging-receiver)
13. [First unlock and first deployment](#13-first-unlock-and-first-deployment)
14. [Publicly trusted certificates](#14-publicly-trusted-certificates)
15. [Keycloak realm and clients](#15-keycloak-realm-and-clients)
16. [Egress verification](#16-egress-verification)
17. [pgBackRest: stanza, schedules, first full backup](#17-pgbackrest-stanza-schedules-first-full-backup)
18. [Encrypted logical backups](#18-encrypted-logical-backups)
19. [Restore verification with a scoped drill credential](#19-restore-verification-with-a-scoped-drill-credential)
20. [Synthetic tenants and end-to-end delivery acceptance](#20-synthetic-tenants-and-end-to-end-delivery-acceptance)
21. [Host security, egress, resources and health](#21-host-security-egress-resources-and-health)
22. [Lock and deallocate](#22-lock-and-deallocate)

## 1. Readiness record

### 1.1 Provisioned and verified by the maintainer (2026-12-11)

Verified means: checked by the maintainer with the commands of
[deploy/azure/README.md](../../deploy/azure/README.md) steps 1 to 10 and reported on 2026-12-11. No
check of this table was re-run for this document.

| Item | State |
|---|---|
| Subscription, region | Azure for Students; resource group `hookrelay-staging`, region `centralindia`, availability zone 2 |
| Application host | `hr-staging`, `Standard_B2s_v2` (2 vCPU, 8 GiB); static public IPv4 (redacted); VNet `hr-staging-vnet`, subnet `hr-staging-subnet`, NSG `hr-staging-nsg`; OS disk 30 GiB; data disk `hr-staging-data-z2` (64 GiB, LUN 0, delete option Detach) |
| Receiver host | `hr-staging-receiver`, `Standard_B2ts_v2` (2 vCPU, 1 GiB: about 835 MiB usable, about 502 MiB free after provisioning); public IPv4 (redacted); VNet `hr-staging-receiver-vnet`, subnet `hr-staging-receiver-subnet`, NSG `hr-staging-receiver-nsg`; data disk `hr-staging-receiver-data` (16 GiB) |
| Both hosts | Ubuntu 24.04 image `24.04.202612030`, Trusted Launch with Secure Boot and vTPM; SSH by public key only, from the operator's address only; inbound otherwise only 80/tcp, 443/tcp and 443/udp; `deploy/azure/cloud-init.yaml` ran with 0 errors; Docker Engine 29.10.1 and Compose 5.8.1, Docker's data root `/srv/hookrelay-data/docker` on the ext4 data disk at `/srv/hookrelay-data`; auto-shutdown 19:00 UTC; both deallocated |
| Host checks | `hr-staging`: SSH hardening (`sshd -T`) and the four Docker package holds verified. `hr-staging-receiver`: cloud-init, Docker and the data-disk mount verified |
| DNS (checked through 1.1.1.1) | `api.staging.hook-relay.dev`, `app.staging.hook-relay.dev`, `auth.staging.hook-relay.dev` resolve to the application host's address; `receiver.staging.hook-relay.dev` to the receiver host's address. No certificate issued yet |
| Backup storage | the staging backup storage account (name redacted): StorageV2, Standard LRS, Hot, TLS 1.2 minimum, HTTPS only, anonymous access off; network default deny, no trusted-service bypass, allowing only the staging subnet and the operator's address; container `hookrelay-backups`; blob and container soft delete 7 days; lifecycle rule deleting `hookrelay-backups/logical/` after 21 days |
| Backup credential | a container SAS (`rwdl`, HTTPS only) under a stored access policy whose name and expiry are in the private record (rotate before the expiry: [deploy/azure/README.md, step 10](../../deploy/azure/README.md#10-storage-for-off-host-backups-beta)); the token exists only encrypted in the staging SOPS store |
| Staging SOPS store | `hookrelay.staging.enc.yaml` in the private operations repository (branch `main`; commit in the private record); beta and escrow stores unchanged. Eleven secrets (2026-12-13; the commit is in the private record): the ten required ones, `hookrelay.signing.encryption-key`, `spring.datasource.password`, `postgres-superuser-password`, `spring.rabbitmq.password`, `keycloak-db-password`, `keycloak-dashboard-client-secret`, `hookrelay.console.keycloak-admin.client-secret`, `pgbackrest-repo1-azure-key`, `pgbackrest-repo1-cipher-pass` and `grafana-admin-password` (monitoring, ADR-040), plus the optional `keycloak-smtp-password`, a Resend key restricted to `notify.staging.hook-relay.dev` (maintainer, 2026-12-13). Keycloak SMTP stays **disabled** (`KEYCLOAK_SMTP_ENABLED=false`) for the initial deployment and all of R9.2, so that key is rendered but unused. No `alertmanager-smtp-password` and no `alertmanager-heartbeat-url`: staging's private alert receivers send and ping nothing, and `deploy.sh` refuses a ping URL there. A candidate that sends email (v0.4.0 on) needs a twelfth, `resend-api-key` (section 10, "From v0.4.0") |
| Identities | classic X25519 age identities kept on the operator's workstation only: the staging host identity (recipient `age1p9w06d2x...`) and the staging logical-dump identity (recipient `age1rpzdpked...`); the maintainer identity in the maintainer's custody |
| Store isolation | 9 of 9 checks passed: the maintainer identity decrypts all three stores, the beta host identity only the beta store, the staging host identity only the staging store |
| Quota | 6 of 6 regional vCPUs used (beta 2, staging 2, receiver 2); Bsv2 family 6 of 10. No increase is possible and deallocating does not free quota: the sizes above are final for R9.2 ([staging-game-day.md, section 12](staging-game-day.md#12-measurement-window-review-standard_b4s_v2)) |

### 1.2 Pending

| Item | State | Owner | Section |
|---|---|---|---|
| Backup of the staging identities | **Maintainer-approved deviation (2026-12-13):** the three identities (the staging host and logical-dump age identities and the staging SSH key) were verified and copied to a protected local laptop backup, and the maintainer accepted the residual risk | maintainer | handoff |
| R9.1 gate PASS and a published release candidate | Gate B PASS, merged (pull request #92); the first candidate was **v0.3.0, tagged on `262fa2f6` and released on 2026-12-12 (UTC)**. Game day 2's candidate was **v0.3.2** (`071beb8c`, released 2026-12-14 with its four digest assets after a green tag-push release run), N-1 **v0.3.1** (`63afdb1b`, released 2026-12-13); its record ([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md)) does not show the maintainer's confirmation of the release table's v0.3.2 entry against the pushed tag; the next candidate is still to be chosen | maintainer | 3 |
| Application deployment on `hr-staging` | **deployed 2026-12-13** (v0.3.0; `deploy.sh`'s deployment smoke passed). The runner's own section 13 assertions did not run ([report, correction](staging-deployment-report-2026-12-13.md#correction-2026-12-14)). **Upgraded to v0.3.2 on 2026-12-14** with `scripts/deploy-staging.sh --upgrade` (section 13 ALL PASS at 21:28:34 UTC), then `scripts/deploy-staging.sh --recheck 13` ALL PASS at 21:29:23 UTC ([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md), section 1; [Upgrading a deployed host](#upgrading-a-deployed-host)) | operator | 6, 7, 11, 13 |
| Publicly trusted certificates (four names) | issued and verified 2026-12-13 | operator | 12, 14 |
| Keycloak realm configuration, test accounts | configured 2026-12-13; `gd-owner` and `gd-member` created with verified synthetic aliases, temporary administrator removed (delegated: done by the assistant on the maintainer's behalf) | operator | 15 |
| Host egress policy on `hr-staging` | installed and verified 2026-12-13 | operator | 8, 16 |
| Live backup access (stanza, first full backup, WAL archiving, logical dump upload) | verified 2026-12-13, including the off-host check of the logical dumps | operator | 17, 18 |
| Restore drill on the staging host | PASS 2026-12-13 (isolated `--latest` drill); its read-and-list drill credential was created for it and revoked afterwards | operator, with the maintainer for Azure access | 19 |
| Staging receiver deployment and its R8.3 acceptance check (criterion 13) | receiver deployed and the acceptance delivery verified 2026-12-13 (section 20, delegated); criterion 13 also needs section 13's empty `JAVA_TOOL_OPTIONS`, which the v0.3.2 upgrade's section 13 assertions and the recheck passed on 2026-12-14 ([GAME_DAY_2026-12-14.md](../verification/GAME_DAY_2026-12-14.md), section 1) | operator | 12, 20 |
| Monitoring stack (Prometheus, Alertmanager, Grafana) | decided 2026-12-12 (P1); merged on 2026-12-12 (pull request #95, ADR-040), so v0.3.0 includes it. Always-on services of `deploy/compose.prod.yml` on network `obs`: Prometheus `172.33.0.10` (also `edge` `.50` and `data` `.50` for its scrapes), Alertmanager `172.33.0.20`, Grafana `172.33.0.30`; no published port. Staging selects `HOOKRELAY_ALERT_RECEIVER=private` (`deploy/compose.alert-private.yml`: receivers `page` and `ticket` without integrations, no SMTP network); the SSH tunnel to `obs` is not yet exercised on a host | implementation step (merge) | [game day, section 2](staging-game-day.md#2-pre-registered-decisions), sections 2, 11, 13 |
| Staging SOPS entry of the monitoring stack: `grafana-admin-password` (32 or more letters or digits, different from every other password; required on every host) | **in the staging store** (2026-12-13; the commit is in the private record). `alertmanager-smtp-password` and `alertmanager-heartbeat-url` exist only in email mode (beta, production) and are **not** in the staging store. The store is copied to the host only after the v0.3.0 checkout (section 10) | maintainer | 10, 11 |
| Scripted real restore (`scripts/backup/restore-host.sh`, `restore-point.sh`) | decided 2026-12-12 (P9); merged on 2026-12-12 (pull request #97, R8.5/R8.6) and called by [restore-from-backup.md](../runbooks/restore-from-backup.md). It needs `HOOKRELAY_PG_VOLUME` and `HOOKRELAY_HOST_NAME` (section 11), the volume created before the first deployment (section 11) and the loaded firewall of the checkout (sections 7, 8); not yet run on a host | operator | [game day, GD-4](staging-game-day.md#gd-4-restore-under-load-destructive--runbook-restore-from-backup-g-a1) |
| Operator of the runbooks (criterion 9) | decided 2026-12-12 (P4): the maintainer, who is both conductor and operator and wrote none of the runbooks (the remediation agents wrote them), with a signed deviation log. Amended 2026-12-15 (P4): a delegated assistant that the maintainer authorises in writing for the run operates, and the maintainer signs the deviation log. Amended 2026-12-16 (P11): a delegated agent so authorised may also conduct, with rule-based decisions and time-boxed access that is revoked or rotated after the run; the maintainer's signature stays required | maintainer | [game day, section 1](staging-game-day.md#1-roles-rules-and-authority) |
| Game day GD-1 to GD-7, S-A1 to S-A5, G-A1 to G-A4 | recorded separately in `docs/verification/GAME_DAY_<date>.md` | the conductor and operator of the game day's section 1 (P4 and P11 as amended) | [staging-game-day.md](staging-game-day.md) |

### 1.3 Resource budget

**Application host (8 GiB).** The memory limits of `deploy/compose.prod.yml` with the monitoring
stack (ADR-040) add up to 6,528 of 8,192 MiB (Caddy 256, backend 1,536, PostgreSQL 1,280, RabbitMQ
1,024, Keycloak 1,024, dashboard 512, Prometheus 384, Alertmanager 128, Grafana 384), which leaves
1,664 MiB for the kernel, Docker and the host's own services. The limits are upper bounds, not
usage: G-A4 measures the real headroom (at least 512 MiB) under load. CPU is burstable:
`Standard_B2s_v2` has a base performance of 40 % of its two vCPUs, 60 initial credits, 48 credits
banked per hour and at most 1,152 banked
([Bsv2-series](https://learn.microsoft.com/en-us/azure/virtual-machines/sizes/general-purpose/bsv2-series),
consulted 2026-12-12); section 21 and the game day monitor `CPU Credits Remaining`.

**Receiver host (1 GiB, about 502 MiB free after provisioning).**
[`deploy/staging-receiver/compose.yml`](../../deploy/staging-receiver/compose.yml) limits the
receiver to 128 MiB and its Caddy to 128 MiB: 256 MiB of limits against about 502 MiB free, which
**fits without a change**, leaving about 246 MiB for Docker's per-container shims, image pulls and
the game day's load generators. Counted at their limits, the generators' shared slice (192 MiB,
game day section 3) brings the total to 448 MiB against about 502 MiB free, so the margin rests on
real usage being far below the limits: the baseline records the receiver containers' and the
slice's actual memory (`docker stats`, `systemctl status hr-gameday.slice`), and the day stops when
`available` falls below 150 MiB. Two
operational settings keep it inside the budget and need no repository change: the request log
(`RECEIVER_LOG_DIR`) lives on the data disk (`/srv/hookrelay-data/receiver-log`), not on the OS disk,
because a 7-hour game day writes roughly 1 to 2 GiB of JSON lines; and section 12 records `free -m`
after the start (stop if `available` falls below 200 MiB). The base performance of
`Standard_B2ts_v2` is 20 % (60 initial credits, 24 banked per hour).

## 2. Conventions for the commands

- **Where.** "Workstation" is the operator's machine (Bash, Azure CLI, `gh`, `ssh`, `cosign` 3.1.6,
  age 1.3 or later, Python 3.11 or later, Docker). "Host" is `hr-staging` as root (`sudo -i`) with the
  release checkout in `/opt/hookrelay`; "receiver" is `hr-staging-receiver` (as `deploy` with `sudo`
  in sections 5 to 12, as root from section 20 on, for the game day's tmpfs files).
- **Private values** come from the maintainer handoff and the private operations repository. Set
  them once per workstation shell; they are never written into this repository or an evidence file:

  ```bash
  # In bash on the workstation. The values are in the private record; nothing here is a secret
  # value, but the account name, the paths and the addresses stay out of the public repository.
  export RC=v0.4.4   # the release candidate tag (game day 4); the runner's release table pins its commit (section 3 checks the release and the tag)
  export N1=v0.4.3   # the release right before it in the table (the rollback rehearsal of the game day)
  export HR_RG=hookrelay-staging
  export HR_STAGING_HOST_AGEKEY=      # local path of the staging host identity
  export HR_STAGING_DUMPS_AGEKEY=     # local path of the staging logical-dump identity
  export HR_STAGING_HOST_RECIPIENT=   # age1p9w06d2x... (full value in the private record)
  export HR_STAGING_DUMPS_RECIPIENT=  # age1rpzdpked... (full value in the private record)
  export HR_STAGING_BACKUP_ACCOUNT=   # the staging backup storage account
  export HR_OPERATOR_IP=              # the operator's public IPv4, as allowlisted
  export HR_STAGING_MAINTAINER_RECIPIENT=  # the maintainer's age recipient, the store's second one (private record)
  export HR_STAGING_STORE_FILE=       # local path of hookrelay.staging.enc.yaml in the private operations repository
  export HR_ACME_EMAIL=               # the operator mailbox: ACME_EMAIL of sections 11 and 12
  export HR_EMAIL_REPLY_TO=           # the monitored support mailbox: HOOKRELAY_EMAIL_REPLY_TO of section 11 (a candidate that sends email, v0.4.0 on)
  export GD_LOCAL="$HOME/hookrelay-gameday/$(date -u +%F)"; mkdir -p -m 0700 "$GD_LOCAL"
  for v in RC N1 HR_STAGING_HOST_AGEKEY HR_STAGING_DUMPS_AGEKEY HR_STAGING_HOST_RECIPIENT \
    HR_STAGING_DUMPS_RECIPIENT HR_STAGING_BACKUP_ACCOUNT HR_OPERATOR_IP \
    HR_STAGING_MAINTAINER_RECIPIENT HR_STAGING_STORE_FILE HR_ACME_EMAIL HR_EMAIL_REPLY_TO; do
    [ -n "${!v:-}" ] || echo "unset: $v"
  done
  ```

  Expected: no `unset:` line (`HR_EMAIL_REPLY_TO` may stay unset only for a v0.3.x candidate). The
  runner needs the same variables; it refuses a reply-to that is not an address, is on a placeholder
  domain or is on the sending domain `notify.staging.hook-relay.dev` (which receives no mail), and
  names the rule, never the value. Every mode reads `RC` and `N1`: for a mode on a state of an
  older candidate (`--recheck 13`, `--update-operator-ip`, `--revoke-drill` on game day 2's v0.3.2
  state), set them to that state's pair (`RC=v0.3.2 N1=v0.3.1`), since the defaults follow the
  table. It keeps its own state under
  `$GD_LOCAL/.staging-deploy` (its default `GD_LOCAL` is `$HOME/hookrelay-gameday/r92-staging`).
- **The release table.** `RC` and `N1` must be entries of the runner's pinned release table, `N1`
  the entry right before `RC` (the runner's defaults are the table's last entry and the one before
  it); see
  [The release table](#the-release-table) below.
- **SSH aliases.** `hr-staging` and `hr-staging-receiver` are entries of the operator's
  `~/.ssh/config` (`HostName` `api.staging.hook-relay.dev` and `receiver.staging.hook-relay.dev`,
  `User deploy`, the staging SSH key, `IdentitiesOnly yes`); the exact stanzas are in the handoff.
- **Host helpers.** Paste this block into every root shell on the host:

  ```bash
  cd /opt/hookrelay
  compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml -f /opt/hookrelay/deploy/compose.alert-private.yml "$@"; }
  prom() { compose exec -T prometheus wget -qO- "http://127.0.0.1:9090$1" </dev/null; }   # /api/v1/alerts, /api/v1/targets, /metrics
  am() { compose exec -T alertmanager wget -qO- "http://127.0.0.1:9093$1" </dev/null; }   # /api/v2/alerts, /api/v2/alerts/groups, /api/v2/status, /metrics
  psql_app() {  # with arguments (-c) it reads no input; without any it runs the SQL of its standard input (<<'SQL')
    if [ "$#" -gt 0 ]; then compose exec -T postgres psql -U hookrelay -d hookrelay -At -v ON_ERROR_STOP=1 "$@" </dev/null
    else compose exec -T postgres psql -U hookrelay -d hookrelay -At -v ON_ERROR_STOP=1; fi
  }
  mgmt() { compose exec -T backend bash -c 'exec 3<>/dev/tcp/127.0.0.1/9090; printf "GET %s HTTP/1.0\r\n\r\n" "$1" >&3; cat <&3' mgmt "$1" </dev/null; }
  export GD_DIR="/var/lib/hookrelay/gameday/$(date -u +%F)"; install -d -m 0700 "$GD_DIR"
  install -d -m 0700 /run/hookrelay/gameday   # tmpfs: synthetic credentials only, gone at reboot
  ```

  `mgmt /actuator/health/readiness` reads the private management port from inside the backend
  container (deploy/README.md, "Operating"); 9090 is never published. `compose` names the same files
  as `deploy.sh` with `HOOKRELAY_ALERT_RECEIVER=private` (the staging overlay
  `compose.alert-private.yml`, ADR-040). `prom` and `am` read Prometheus's and Alertmanager's APIs
  inside their containers, which publish nothing; `compose exec -T alertmanager amtool alert query
  --alertmanager.url=http://127.0.0.1:9093` lists the alerts, and
  `compose exec -T grafana wget -qO- http://127.0.0.1:3000/api/health` checks Grafana.
- **A block run through SSH instead of pasted** (an agent, a script): never pipe it into `bash -s`. Bash
  then reads the script from standard input line by line, and a command that reads standard input as
  well takes the rest of it: `docker compose exec -T` always forwards it, so `deploy.sh`,
  `pgbackrest.sh` and the helpers above did. Bash reaches the end of the input and exits 0, and the
  lines after that command never run (the deployment of 2026-12-13 and the load trial of
  2026-12-28). The blocks here therefore give such commands `</dev/null`; keep it when you copy one. Send
  the block, with the helpers it needs in front, as a file through this function, which reads all of it
  first and runs it without standard input:

  ```bash
  run_block() {  # run_block <hr-staging|hr-staging-receiver> < block.sh
    ssh "$1" 'sudo -n bash -c '\''script=$(cat); exec bash -c "$script" </dev/null'\'
  }
  ```

  End the file with `echo "block complete"`: without that line in the output, the block did not run to its
  end. A block that asks for something (section 15, the keys of section 20) needs a terminal: paste it into
  `ssh -t <host> sudo -i`. The runner's `remote_script` does the same with a token that it checks.
- **Identities** go from their local file to `unlock.sh` on standard input, never as an argument,
  never through a terminal, never copied to a VM.
- **Expected output** follows each block. A different output is a stop: record it in the deployment
  log draft and fix the cause before going on.

### The release table

`scripts/deploy-staging.sh` deploys only the releases of its table `RELEASE_TABLE`, each tag with the
full commit its annotated tag points to:

| Release | Commit | Note |
|---|---|---|
| v0.3.0 | `262fa2f66f80b7d87f049a013078b8dd7308f18c` | the first candidate (2026-12-13 deployment); now only an upgrade origin and N-1 of v0.3.1, since no entry precedes it |
| v0.3.1 | `63afdb1ba963ad67515fa973b972dc39a9316501` | N-1 of game day 2 |
| v0.3.2 | `071beb8c7df6e7165181af8d6c3092c452a06655` | game day 2's candidate (2026-12-14): the merge commit of pull request #120 on `main` |
| v0.4.0 | `f890e6faef2fa1ca288ef735437facb7d923c0c1` | the first release with transactional email (rule CFG-21: a console needs email); N-1 of game day 3: the merge commit of pull request #133 on `main`. Not a game-day candidate itself: its N-1, v0.3.2, has no email, and v0.4.0's notes forbid that image rollback on a console host ("Going back to v0.3.x"); the runner warns for such a pair |
| v0.4.1 | `3a9a89e4cfa2caef36c472343b0e2232d67812ef` | game day 3's candidate: the commit its annotated tag points to |
| v0.4.2 | `bc62781cbc9cf780bc4aefd88d66924824995280` | the commit its annotated tag points to. Staging never ran it: `--upgrade` moves v0.4.1 to v0.4.3 directly |
| v0.4.3 | `65194f8df59c4786439733ace07385b94a91750b` | N-1 of game day 4: the commit its annotated tag points to. The load trial of 2026-12-28 ran on it and closed the start gate, so the game day does not start on it ([record](../verification/LOAD_TRIAL_2026-12-28.md)) |
| v0.4.4 | `3b8dbb86382c324a909077b69c906515773b61af` | candidate of game day 4: the commit its annotated tag points to. Staging runs it since 2026-12-29. The load trial of that day opened the start gate ([record](../verification/LOAD_TRIAL_2026-12-29.md)) |

It refuses an `RC` or `N1` outside the table, an `N1` other than the entry right before `RC`, and a
tag that GitHub resolves to another commit than its entry (the tag-move protection: sections 3 and
6 and the manifest check it on every run, and the release workflow must have succeeded for the
tag's own push at that commit, and its release must be published). It reads the release's
`deploy/.env.prod.example` at the pinned commit, not through a local tag. Run the runner from a
checkout of `main` that contains the table: the tree of a release tag carries the runner of its own
time (v0.3.2's still pins only v0.3.0).

**Before a run, the maintainer confirms the candidate's and N-1's entries against the pushed tags**
(v0.3.2's entry was written before its tag was pushed; game day 2's record does not show this
confirmation):

```bash
git fetch --tags origin && git rev-parse 'v0.4.3^{commit}' 'v0.4.4^{commit}'
```

Expected: the commits of v0.4.3 and v0.4.4 in the table above, and for each other entry the run
uses, its commit there. If one differs, do not run: correct the entry
in a reviewed change (the runner's comment above the table, and this table). With the tag fetched,
`scripts/test_deploy_staging.py` compares every entry with its local tag and fails on a difference;
without the tag it skips that comparison and says so. A later release is added to the table the
same way, in a reviewed change.

## 3. Preconditions

Workstation:

```bash
gh release view "$RC" --repo Lord-Lava/hookrelay --json tagName,isDraft,isPrerelease,publishedAt,assets \
  --jq '{tag: .tagName, draft: .isDraft, prerelease: .isPrerelease, published: .publishedAt, assets: [.assets[].name]}'
git ls-remote --tags https://github.com/Lord-Lava/hookrelay.git "refs/tags/$RC^{}" "refs/tags/$N1^{}"
gh run list --repo Lord-Lava/hookrelay --workflow release.yml --limit 5 --json event,headBranch,headSha,conclusion
```

Expected: the release exists and is not a draft; each annotated tag's commit (the `^{}` lines, the
commit the tag points to; release-process.md: a release is an annotated tag on a commit of `main`)
is its entry of [the release table](#the-release-table) (a checkout of the repository may use
`origin` in place of the URL); its assets include `image-digest.txt`, `postgres-image-digest.txt`,
`keycloak-image-digest.txt`, `frontend-image-digest.txt` and the SBOM and Trivy files of
[release-process.md](../release-process.md#release-artefacts); the `Release` run of the tag's push
(event `push`, `headBranch` the tag) succeeded at that commit, for `$RC` and for `$N1`. A
`workflow_dispatch` run on `main` at the same commit is a dry run that publishes and signs nothing,
and does not count. Stop if R9.1's gate is not PASS on `main` (README status row and
`docs/verification/FAILURE_INJECTION_EVIDENCE.md`), or if `hr-beta` would be touched by any step:
nothing in this document names its resource group.

## 4. Start both VMs

```bash
az account show --query "{name:name, state:state}" --output table
for vm in hr-staging hr-staging-receiver; do az vm start --resource-group "$HR_RG" --name "$vm"; done
for vm in hr-staging hr-staging-receiver; do
  az vm get-instance-view --resource-group "$HR_RG" --name "$vm" \
    --query "instanceView.statuses[?starts_with(code, 'PowerState/')].displayStatus" --output tsv
done
az vm list --resource-group "$HR_RG" --query "[].{name:name, size:hardwareProfile.vmSize}" --output table
```

Expected: `Azure for Students`, `Enabled`; `VM running` twice; sizes `Standard_B2s_v2` and
`Standard_B2ts_v2`. For a session past 19:00 UTC turn the auto-shutdown off and set it again in
section 22:

```bash
az vm auto-shutdown --resource-group "$HR_RG" --name hr-staging --off
az vm auto-shutdown --resource-group "$HR_RG" --name hr-staging-receiver --off
```

**The 19:00 UTC schedule and the lock.** The schedule deallocates both VMs without section 22's
lock. Lock the host before 19:00 UTC with section 22's host block when a session ends, or turn the
schedule off as above for a longer one. If the schedule fires on an unlocked host, no secret
reaches a disk: a deallocation discards memory and with it tmpfs, as a reboot does
([host-unlock.md, Rollback](../runbooks/host-unlock.md#rollback)); section 5 verifies there is no
swap, and the schedule deallocates without hibernating. What it skips is section 22's ordered
`compose stop`: PostgreSQL then stops with Docker's shutdown and recovers from its WAL at the next
start. Record that as a deviation in the deployment log. The runner keeps the schedule unless the
operator types `DISABLE` in section 4.

CPU credits at the start (section 21 repeats it):

```bash
az monitor metrics list --resource "$(az vm show -g "$HR_RG" -n hr-staging --query id -o tsv)" \
  --metric "CPU Credits Remaining" --interval PT5M --offset 1h --output table
```

## 5. SSH and host verification

Confirm each host key out of band before the first SSH connection (Azure's agent runs the command
as root; the output is a public-key fingerprint):

```bash
for vm in hr-staging hr-staging-receiver; do
  az vm run-command invoke --resource-group "$HR_RG" --name "$vm" --command-id RunShellScript \
    --scripts "ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub" --query "value[0].message" --output tsv
done
ssh hr-staging true; ssh hr-staging-receiver true   # accept only the fingerprint printed above
```

Then, for each of `hr-staging` and `hr-staging-receiver`, the checks of
[deploy/azure/README.md, step 8](../../deploy/azure/README.md#8-wait-for-cloud-init-and-check-the-host):

```bash
for h in hr-staging hr-staging-receiver; do
  ssh "$h" 'cloud-init status --long | head -n 3; dpkg-query --show docker-ce docker-ce-cli containerd.io docker-compose-plugin; apt-mark showhold; docker info --format "{{.DockerRootDir}} {{.ServerVersion}}"; docker compose version --short; findmnt --target /srv/hookrelay-data --output SOURCE,FSTYPE,OPTIONS; sudo sshd -T | grep -E "^(passwordauthentication|kbdinteractiveauthentication|permitrootlogin) "; systemctl is-enabled nftables.service; free -m; swapon --show; test -f /var/run/reboot-required && echo REBOOT-REQUIRED || true'
  ssh -o PubkeyAuthentication=no -o PreferredAuthentications=password,keyboard-interactive "$h" true
done
```

Expected per host: `status: done`; the four pinned versions, all four held; `/srv/hookrelay-data/docker
29.10.1`; `5.8.1`; an ext4 filesystem; `no` three times; `masked`; no swap line; the password login
fails with `Permission denied (publickey)`. On `REBOOT-REQUIRED`, `ssh <host> sudo reboot` and repeat.
From the workstation, the NSG check (every line `closed`):

```bash
for h in api.staging.hook-relay.dev receiver.staging.hook-relay.dev; do
  for port in 8080 9090 9091 9093 5432 5672 15672 3000 8081 9000; do
    nc -z -w 5 "$h" "$port" && echo "OPEN $h $port" || echo "closed $h $port"
  done
done
```

## 6. Release: download, digests and signatures

On the workstation (`cosign` 3.1.6 as pinned in [stack-versions.md](../stack-versions.md); the
repository pins no host-install checksum for cosign, so it runs on the workstation, not on the VM):

```bash
cd "$GD_LOCAL" && mkdir -p "release-$RC" && cd "release-$RC"
gh release download "$RC" --repo Lord-Lava/hookrelay --pattern '*-digest.txt'
gh api "repos/Lord-Lava/hookrelay/releases/tags/$RC" \
  --jq '.assets[] | select(.name | endswith("-digest.txt")) | "\(.digest | sub("^sha256:"; ""))  \(.name)"' > assets.sha256
wc -l < assets.sha256
shasum -a 256 -c assets.sha256          # sha256sum -c on Linux
cat image-digest.txt postgres-image-digest.txt keycloak-image-digest.txt frontend-image-digest.txt
```

Expected: `4`; four `OK` lines from `shasum` (the asset digests GitHub recorded at upload); four
references of the form `ghcr.io/lord-lava/<name>@sha256:<64 hex>`. If the API returns no `digest`
for an asset, record "asset digest not available" and rely on the signatures below, which bind the
image digests themselves.

Signatures with the identity a deployment requires
([release-process.md, Consuming a release](../release-process.md#consuming-a-release-deployments)):

```bash
identity='^https://github\.com/Lord-Lava/hookrelay/\.github/workflows/release\.yml@refs/tags/v[0-9]+\.[0-9]+\.[0-9]+$'
issuer=https://token.actions.githubusercontent.com
for f in image-digest.txt frontend-image-digest.txt; do
  cosign verify --certificate-identity-regexp "$identity" --certificate-oidc-issuer "$issuer" "$(cat "$f")" >/dev/null && echo "signature ok $f"
  cosign verify-attestation --type cyclonedx --certificate-identity-regexp "$identity" --certificate-oidc-issuer "$issuer" "$(cat "$f")" >/dev/null && echo "attestation ok $f"
done
for f in postgres-image-digest.txt keycloak-image-digest.txt; do
  cosign verify --certificate-identity-regexp "$identity" --certificate-oidc-issuer "$issuer" "$(cat "$f")" >/dev/null && echo "signature ok $f"
done
```

Expected: six `ok` lines. `deploy.sh` verifies the backend and dashboard images itself only with
`HOOKRELAY_REQUIRE_SIGNATURE=true`, which `unlock.sh` does not pass through; this workstation check
is therefore the signature evidence of the staging deployment. The release commit:

```bash
gh api "repos/Lord-Lava/hookrelay/commits/$RC" --jq .sha | tee rc-commit.txt
```

Do the same for `$N1` (into `release-$N1`, `image-digest.txt` only, signature and attestation): the
game day's rollback rehearsal deploys it. The runner verifies both with the exact identity of each
tag (`release.yml@refs/tags/$RC` and `@refs/tags/$N1`) rather than the pattern above. v0.3.1's
release has the same four digest assets as v0.3.0's, each with the digest GitHub recorded (checked
2026-12-14), and its tag-push release run signed all four images and attested the backend's and the
dashboard's SBOMs under that identity.

## 7. Release checkout on both hosts

Copy the verified digest files (no secret) and check out the tag:

```bash
for f in image-digest.txt postgres-image-digest.txt keycloak-image-digest.txt frontend-image-digest.txt; do
  scp "$GD_LOCAL/release-$RC/$f" hr-staging:
done
scp "$GD_LOCAL/release-$N1/image-digest.txt" hr-staging:n1-image-digest.txt
for h in hr-staging hr-staging-receiver; do
  ssh "$h" "sudo test -d /opt/hookrelay/.git || sudo git clone https://github.com/Lord-Lava/hookrelay.git /opt/hookrelay
            sudo git -C /opt/hookrelay fetch --tags --force && sudo git -C /opt/hookrelay checkout --detach '$RC'
            sudo git -C /opt/hookrelay rev-parse HEAD; sudo git -C /opt/hookrelay status --porcelain | wc -l"
done
cat "$GD_LOCAL/release-$RC/rc-commit.txt"
```

Expected: both hosts print the commit of `rc-commit.txt` and `0`. On `hr-staging`, install the
assets as [deploy/README.md, step 4](../../deploy/README.md#provisioning-order) requires:

```bash
ssh hr-staging 'sudo install -d -m 0700 /var/lib/hookrelay/releases && \
  sudo install -o root -g root -m 0644 ~/image-digest.txt ~/n1-image-digest.txt /var/lib/hookrelay/releases/ && \
  for f in postgres keycloak frontend; do sudo install -o root -g root -m 0644 ~/$f-image-digest.txt /opt/hookrelay/deploy/$f-image-digest.txt; done && \
  rm -f ~/image-digest.txt ~/n1-image-digest.txt ~/postgres-image-digest.txt ~/keycloak-image-digest.txt ~/frontend-image-digest.txt && \
  sudo cat /var/lib/hookrelay/releases/image-digest.txt /opt/hookrelay/deploy/postgres-image-digest.txt /opt/hookrelay/deploy/keycloak-image-digest.txt /opt/hookrelay/deploy/frontend-image-digest.txt'
```

Expected: the four references of section 6, unchanged. Then, on the host, the repository's own
reference check of every digest:

```bash
ssh hr-staging 'cd /opt/hookrelay && for f in /var/lib/hookrelay/releases/image-digest.txt deploy/postgres-image-digest.txt deploy/keycloak-image-digest.txt deploy/frontend-image-digest.txt; do sudo python3 scripts/check-image-pins.py --reference "$(sudo cat "$f")" || echo "REFUSED $f"; done'
```

Expected: no `REFUSED` line.

**A later candidate** (a re-run after a fix, section 10 of the game day) checks out the new tag the
same way; on a host deployed with the runner, `--upgrade` does it
([Upgrading a deployed host](#upgrading-a-deployed-host)). Its host firewall can differ, and the systemd unit reads the policy only when it starts
or reloads, so before `deploy.sh` and before any restore or drill, on the host as root
([deploy/README.md, Upgrades](../../deploy/README.md#upgrades)):

```bash
systemctl reload hookrelay-egress
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
```

Expected: the loaded table names the checkout's `egress/hookrelay-egress.nft`. Without the reload
`deploy.sh` refuses to deploy, and `restore-host.sh` and `restore-drill.sh` fail at their first
repository read: an older policy has no chain `from_restore` and drops the restore network
`hr-restore` (`restore-host.sh` then exits `3`, nothing stopped or changed).

## 8. Host firewall (egress policy)

On the host as root, [deploy/README.md, step 2](../../deploy/README.md#provisioning-order) with the
operator's address. Keep a second SSH session open while the policy loads the first time.

```bash
install -d -m 0755 /etc/hookrelay
install -m 0644 /opt/hookrelay/deploy/egress/egress.conf.example /etc/hookrelay/egress.conf
sed -i "s#^HOOKRELAY_SSH_ALLOW_V4=.*#HOOKRELAY_SSH_ALLOW_V4=<operator address>/32#" /etc/hookrelay/egress.conf
grep -E '^HOOKRELAY_(SSH_ALLOW_V4|SSH_ALLOW_V6|DNS_RESOLVERS_V4|EDGE_SOURCES_V4|BACKUP_EGRESS_V4|ALERT_SMTP_PORT|ALERT_SMTP_V4|ALERT_HEARTBEAT_EGRESS)=' /etc/hookrelay/egress.conf
/opt/hookrelay/deploy/egress/load-egress-policy.sh --check
install -m 0644 /opt/hookrelay/deploy/egress/hookrelay-egress.service /etc/systemd/system/
install -D -m 0644 /opt/hookrelay/deploy/egress/docker-requires-egress.conf /etc/systemd/system/docker.service.d/hookrelay-egress.conf
systemctl daemon-reload && systemctl enable --now hookrelay-egress.service
nft list table inet hookrelay_egress >/dev/null && echo loaded
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
```

Replace `<operator address>` with `$HR_OPERATOR_IP` of the workstation (type it; it is not a secret,
but it stays out of this repository). Expected: the SSH line with that `/32`, the other seven empty
(no DNS override, no edge provider: decision D-07 stays open for staging, no pinned backup ranges;
`HOOKRELAY_ALERT_SMTP_PORT` and `HOOKRELAY_ALERT_SMTP_V4` empty: the staging Alertmanager sends
nothing, so no SMTP port is admitted; and `HOOKRELAY_ALERT_HEARTBEAT_EGRESS` empty: staging has no
dead man's switch, and `deploy.sh` refuses to deploy in private mode while the loaded chain
`alert_heartbeat_targets` holds any rule);
`--check` and `--verify-loaded` succeed; `loaded`. Then from a new workstation terminal
`ssh hr-staging true` still works. This host only: the receiver host runs no HookRelay service and
gets no host policy ([deploy/azure/README.md, receiver variant](../../deploy/azure/README.md#variant-the-staging-webhook-receiver-host)).

If the operator's address changes later, move both NSG rules, this allowlist and the storage
firewall to it ([deploy/azure/README.md, Operating](../../deploy/azure/README.md#operating), "Your
address changed"), then let the runner record it: `scripts/deploy-staging.sh --update-operator-ip`
(with `GD_LOCAL` set to the deployment's directory) repeats this section's allowlist check over SSH
from the new address, and checks that the loaded SSH sets hold exactly that address, before it
updates its state.

## 9. SOPS and age on the staging host

As root on the host, the pinned tools of [docs/secrets.md](../secrets.md#the-secret-store-sops-with-age-private-beta):

```bash
cd /root
curl -fsSLO https://github.com/getsops/sops/releases/download/v3.13.3/sops-v3.13.3.linux.amd64 && \
  echo 'e5bec3346a873ae91d871550f3e698c1aad962aff462a080e40f25fde17fef6b  sops-v3.13.3.linux.amd64' | sha256sum --check && \
  install -m 0755 sops-v3.13.3.linux.amd64 /usr/local/bin/sops && \
  rm sops-v3.13.3.linux.amd64
apt-get update && apt-get install --no-install-recommends -y age
sops --version 2>&1 | head -n 1
dpkg-query --show age
```

Expected: `sops-v3.13.3.linux.amd64: OK`; SOPS `3.13.3`; `age 1.1.1-1ubuntu0.24.04.3` or a later
noble-security build of 1.1.1 (record the exact version in the deployment log).

## 10. The encrypted staging store

**Order.** Copy the store to the host only after the candidate's checkout of section 7 (v0.3.0 or later): its eleven
entries include `grafana-admin-password`, which the render scripts of releases before the
monitoring stack refuse as an unknown name, so an older checkout cannot unlock with it.

Only the ciphertext travels. On the workstation, from the private operations repository's checkout
at the commit of the private record:

```bash
ops=<checkout of the private operations repository>
git -C "$ops" log -1 --format=%H -- hookrelay.staging.enc.yaml
grep -c 'ENC\[' "$ops/hookrelay.staging.enc.yaml"
scp "$ops/hookrelay.staging.enc.yaml" hr-staging:hookrelay.staging.enc.yaml
```

Expected: the commit of the private record; `12` encrypted values or more (one per secret, eleven;
SOPS also encrypts its own MAC). On the host as root, install it at the path `unlock.sh` reads by default, so
every runbook command applies verbatim:

```bash
install -o root -g root -m 0600 ~deploy/hookrelay.staging.enc.yaml /etc/hookrelay/hookrelay.prod.enc.yaml
rm -f ~deploy/hookrelay.staging.enc.yaml
awk '/^sops:/{exit} /^[^ #]/ && !/ENC\[/' /etc/hookrelay/hookrelay.prod.enc.yaml
awk '/^sops:/{exit} /^[^ #]/{sub(":.*", ""); print}' /etc/hookrelay/hookrelay.prod.enc.yaml | sort
grep -o 'recipient: age1[0-9a-z]*' /etc/hookrelay/hookrelay.prod.enc.yaml | cut -c1-30
ls -l /etc/hookrelay
```

Expected: the first `awk` prints nothing (no plaintext value); the second prints the eleven names of
section 1.1: the ten required ones (with `grafana-admin-password`, ADR-040) and
`keycloak-smtp-password` (rendered but unused: Keycloak SMTP stays disabled for all of R9.2), and
neither `alertmanager-smtp-password` nor `alertmanager-heartbeat-url` (email mode only; `deploy.sh`
refuses a ping URL in private mode); the
recipients are the staging host's (`age1p9w06d2x...`) and the maintainer's, and never the beta
host's; `/etc/hookrelay` holds `egress.conf` and `hookrelay.prod.enc.yaml` (0600) and no identity.
The file name is the default of `unlock.sh` and says nothing about the environment: only the staging
identity can decrypt it (isolation check of section 1.1). Never copy a decrypted store anywhere.

**From v0.4.0: `resend-api-key`.** A candidate that sends email (its `deploy/.env.prod.example` has
`HOOKRELAY_EMAIL_ENABLED`; v0.4.0 and later) needs a twelfth entry, `resend-api-key`: the backend's
own Resend API key, with sending access restricted to `notify.staging.hook-relay.dev` and different
from Keycloak's and Alertmanager's ([EMAIL_PLAN.md](../EMAIL_PLAN.md) E7 step 3; v0.4.0's
[mandatory upgrade steps](../release-notes/v0.4.0.md)). The maintainer adds it to the store with
`sops` (an editor, never `echo`). It reaches the host only with that release's checkout: v0.3.x's
`render-secrets.sh` refuses the name, so an older checkout cannot unlock with it. The runner
requires it for such a candidate and refuses it for a v0.3.x one; `--upgrade` copies the store with
it only after the checkout (section 13, "Upgrading a deployed host"). With it the second `awk` above
prints twelve names.

Rotation on staging follows [deploy/README.md, Monitoring](../../deploy/README.md#monitoring-adr-040)
("Operations"): in private mode Alertmanager mounts no secret file, so `deploy.sh`'s recreation of
Alertmanager after a rotation of its mounted secrets (email mode) does not apply here; a change of
`grafana-admin-password` needs Grafana recreated, then its administrator password reset from the
mounted file ("recreate, then reset"). The game day rotates neither.

## 11. The staging environment file

As root on the host. Every key of the candidate's `deploy/.env.prod.example`, the one in the host's
checkout (38 keys at v0.3.0, v0.3.1 and v0.3.2, the same set; among them the real restore's
`HOOKRELAY_PG_VOLUME` and `HOOKRELAY_HOST_NAME` and the six of the monitoring stack, ADR-040), each
once, with the staging value; values may hold only letters, digits and `. _ : / @ + -` (`deploy.sh`
refuses everything else, so a leftover `<...>` placeholder stops the deployment). `main`'s copy of the
example already has v0.4.0's `KEYCLOAK_SMTP_REPLY_TO`, which a v0.3.x host must not have: the runner
reads the example at the candidate's pinned commit, never `main`'s.

```bash
install -m 0600 /dev/null /opt/hookrelay/deploy/.env.prod
cat > /opt/hookrelay/deploy/.env.prod <<EOF
HOOKRELAY_IMAGE=$(cat /var/lib/hookrelay/releases/image-digest.txt)
HOOKRELAY_POSTGRES_IMAGE=$(cat /opt/hookrelay/deploy/postgres-image-digest.txt)
HOOKRELAY_FRONTEND_IMAGE=$(cat /opt/hookrelay/deploy/frontend-image-digest.txt)
HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data
HOOKRELAY_BACKUP_AZURE_ACCOUNT=<the staging backup storage account>
HOOKRELAY_PGBACKREST_REPO_PATH=
HOOKRELAY_DUMP_RECIPIENT=<the staging dump recipient, age1rpzdpked...>
HOOKRELAY_PUBLIC_HOST=api.staging.hook-relay.dev
HOOKRELAY_AUTH_HOST=auth.staging.hook-relay.dev
HOOKRELAY_DASHBOARD_HOST=app.staging.hook-relay.dev
ACME_EMAIL=<the operator mailbox for ACME notices>
HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets
HOOKRELAY_RUNTIME_DIR=/etc/hookrelay/runtime
KEYCLOAK_IMAGE=$(cat /opt/hookrelay/deploy/keycloak-image-digest.txt)
KEYCLOAK_SMTP_ENABLED=false
KEYCLOAK_SMTP_HOST=
KEYCLOAK_SMTP_PORT=587
KEYCLOAK_SMTP_FROM=
KEYCLOAK_SMTP_USER=
SIGNING_KEY_VERSION=v1
SIGNING_REENCRYPT_ON_STARTUP=false
SIGNING_VERIFY_ON_STARTUP=false
FANOUT_ENABLED=true
FANOUT_ROLLOUT_REVIEWED=true
FANOUT_ACCEPT_EVENTS_FROM=$(date -u +%Y-%m-%dT%H:%M:%SZ)
DELIVERY_DISPATCHER_ENABLED=true
RETENTION_ENABLED=false
HOOKRELAY_ENVIRONMENT=staging
HOOKRELAY_INSTANCE_ID=staging-1
HOOKRELAY_HOST_NAME=$(uname -n)
HOOKRELAY_ALERT_RECEIVER=private
HOOKRELAY_ALERT_SMTP_HOST=
HOOKRELAY_ALERT_SMTP_PORT=
HOOKRELAY_ALERT_SMTP_FROM=
HOOKRELAY_ALERT_SMTP_TO=
HOOKRELAY_ALERT_SMTP_USERNAME=
DB_POOL_MAX_SIZE=24
HOOKRELAY_CONSOLE_ENABLED=true
EOF
editor /opt/hookrelay/deploy/.env.prod   # replace the three <...> values
grep -c . /opt/hookrelay/deploy/.env.prod; grep -n '[<>]' /opt/hookrelay/deploy/.env.prod; stat -c '%U %a' /opt/hookrelay/deploy/.env.prod
grep -cE '^[A-Z][A-Z0-9_]*=' /opt/hookrelay/deploy/.env.prod.example
diff <(grep -oE '^[A-Z][A-Z0-9_]*' /opt/hookrelay/deploy/.env.prod.example | sort) <(grep -oE '^[A-Z][A-Z0-9_]*' /opt/hookrelay/deploy/.env.prod | sort) && echo "same keys"
grep -E '^HOOKRELAY_(HOST_NAME|PG_VOLUME)=' /opt/hookrelay/deploy/.env.prod; uname -n
docker volume create hookrelay-prod_postgres_data && docker volume inspect hookrelay-prod_postgres_data --format '{{.Name}} {{.Mountpoint}}'
```

Expected: `38`; no line with `<` or `>`; `root 600`. The count is the one of this release: recount
against the release's `deploy/.env.prod.example` (the second line; `38` at the candidate) and
`same keys`; every key the release adds is set here too, and a key the example lacks makes
`deploy.sh` refuse. Then `HOOKRELAY_HOST_NAME=hr-staging`,
`HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data` and `hr-staging`; the volume's name and a mount
point under `/srv/hookrelay-data/docker/volumes/`. Notes:

- **The PostgreSQL volume** is external to Compose: `deploy/compose.prod.yml` mounts the volume
  `HOOKRELAY_PG_VOLUME` names, Compose never creates or deletes it, and `deploy.sh` refuses a name
  without a volume, so it is created here, once, before the first deployment
  ([deploy/README.md, step 4](../../deploy/README.md#provisioning-order) and
  [Mandatory upgrade](../../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume)). It stays empty
  until the first deployment initialises it. A real restore (`restore-host.sh`, GD-4) fills a new
  volume `hookrelay-prod_postgres_data-<UTC>`, rewrites this one line atomically and keeps the
  previous volume untouched; GD-4 removes that previous volume in its step 10 once the restore has
  passed every check (decision G4-4). After GD-4 the line names the restored volume, so read the
  current name from the file (`grep '^HOOKRELAY_PG_VOLUME=' deploy/.env.prod`), never assume it.
  Never run `docker volume prune` on the host: it would delete a kept previous volume.
- **`HOOKRELAY_HOST_NAME`** is the host's `uname -n` (`hr-staging`). Compose does not use it;
  `restore-host.sh` refuses to run on a machine with another name and asks the operator to confirm
  exactly this name.

- **Monitoring (ADR-040).** `HOOKRELAY_ALERT_RECEIVER=private` is the staging mode: Alertmanager
  routes, groups and inhibits as on the beta host and shows each alert with its receiver (`page`,
  `ticket` or `heartbeat`) in its API, but sends and pings nothing (`deploy.sh` adds `deploy/compose.alert-private.yml`).
  `deploy.sh` accepts it only with `HOOKRELAY_ENVIRONMENT=staging`, exactly one of `beta`, `staging`
  or `production`, and a `HOOKRELAY_PUBLIC_HOST` exactly one label under `staging.hook-relay.dev`,
  anchored at the end (`api.staging.hook-relay.dev`), so a staging file copied to another host
  fails. The five
  `HOOKRELAY_ALERT_SMTP_*` keys stay empty: `render-alertmanager.py` reads them in email mode only,
  and `egress.conf`'s `HOOKRELAY_ALERT_SMTP_PORT` and `HOOKRELAY_ALERT_HEARTBEAT_EGRESS` stay empty
  with them (section 8). `deploy.sh` refuses `HOOKRELAY_ALERT_RECEIVER=email` on staging
  (`HOOKRELAY_ENVIRONMENT=staging`), refuses the secret `alertmanager-heartbeat-url` in staging's
  store, and refuses any rule in the loaded chain `alert_heartbeat_targets`: staging has no dead
  man's switch. In private mode the always-firing `HookRelayAlertingHeartbeat` is routed to the
  receiver `heartbeat` without an integration, like `page` and `ticket`.

- `HOOKRELAY_BACKUP_AZURE_ACCOUNT` is held only by this file on the host (and the private record).
- `HOOKRELAY_PGBACKREST_REPO_PATH` empty is the repository `/hookrelay` in the staging container.
- `FANOUT_ACCEPT_EVENTS_FROM` is the moment the file is written: events accepted earlier would be
  rejected as `HISTORICAL_EVENT`, and there are none on a new host. Read
  [PHASE_3_STEP_2_VERIFICATION.md](../PHASE_3_STEP_2_VERIFICATION.md) once before setting
  `FANOUT_ROLLOUT_REVIEWED=true`.
- `SIGNING_KEY_VERSION=v1` labels the store's first signing key; the game day's master-key rotation
  (GD-6) moves it to `v2`.
- `RETENTION_ENABLED=false` for the whole game day: the data set is synthetic and new, and the
  restore exercise compares row counts that a retention run would change.
- `HOOKRELAY_CONSOLE_ENABLED=true` with the dashboard, because S-A1 to S-A5 and G-A1 to G-A4 use
  the console.
- **Transactional email, from v0.4.0** (45 keys). Its console needs email (rule CFG-21:
  `deploy.sh` and the backend refuse `HOOKRELAY_CONSOLE_ENABLED=true` without
  `HOOKRELAY_EMAIL_ENABLED=true`), so a candidate whose example has `HOOKRELAY_EMAIL_ENABLED` gets
  these seven lines after the 38 ([EMAIL_PLAN.md](../EMAIL_PLAN.md) E7 step 4 and staging's share of
  Section 7.5, D-E60):

  ```bash
  KEYCLOAK_SMTP_REPLY_TO=
  HOOKRELAY_EMAIL_ENABLED=true
  HOOKRELAY_EMAIL_FROM_ADDRESS=notifications@notify.staging.hook-relay.dev
  HOOKRELAY_EMAIL_FROM_NAME=
  HOOKRELAY_EMAIL_REPLY_TO=<HR_EMAIL_REPLY_TO, the monitored support mailbox>
  HOOKRELAY_EMAIL_BUDGET_DAILY=20
  HOOKRELAY_EMAIL_BUDGET_MONTHLY=500
  ```

  The reply-to comes from the runner's environment, never from this repository. The display name
  stays empty, so the release's own default applies (`deploy/compose.email.yml`). Keycloak's
  reply-to stays empty with its SMTP: off for all of R9.2 (P7). The runner refuses any other value
  for these lines and a release whose example has neither 38 nor 45 known settings.

## 12. The staging receiver on hr-staging-receiver

On the receiver as `deploy`, [deploy/staging-receiver/README.md](../../deploy/staging-receiver/README.md#host-preparation)
with the log on the data disk:

```bash
free -m
sudo install -d -o 10003 -g 10003 -m 0750 /srv/hookrelay-data/receiver-log
cd /opt/hookrelay
sudo install -m 0644 deploy/staging-receiver/.env.example deploy/staging-receiver/.env
sudo sed -i -e 's#^RECEIVER_PUBLIC_HOST=.*#RECEIVER_PUBLIC_HOST=receiver.staging.hook-relay.dev#' \
  -e 's#^RECEIVER_LOG_DIR=.*#RECEIVER_LOG_DIR=/srv/hookrelay-data/receiver-log#' deploy/staging-receiver/.env
sudo editor deploy/staging-receiver/.env   # ACME_EMAIL: the same operator mailbox as section 11
sudo docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml up -d --wait
sudo docker compose --env-file deploy/staging-receiver/.env -f deploy/staging-receiver/compose.yml ps
sudo docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}'
free -m
```

Expected: both services `healthy`; each container well under its 128 MiB limit; `free -m`
`available` at least 200 MiB (otherwise stop the project and record it: the budget of section 1.3
does not hold). From the workstation:

```bash
curl -sS -o /dev/null -w '%{http_code} %{ssl_verify_result}\n' -X POST -H 'Content-Type: application/json' \
  --data '{}' https://receiver.staging.hook-relay.dev/hook/ok
for p in gone http503; do curl -sS -o /dev/null -w "$p %{http_code}\n" -X POST --data '{}' "https://receiver.staging.hook-relay.dev/hook/$p"; done
ssh hr-staging-receiver 'sudo tail -n 3 /srv/hookrelay-data/receiver-log/requests.jsonl | cut -c1-120'
```

Expected: `200 0` (a publicly trusted certificate), `gone 410`, `http503 503`, three request lines.
The runner adds `?smoke=<random>` to its three requests (the receiver routes on the path only and
records the full path) and requires exactly one ledger line for each of them.
The `slowdrip` and `hold` routes are exercised by the game day (GD-3), not here.

## 13. First unlock and first deployment

Preconditions: the candidate's checkout (section 7), then the eleven-entry store on the host (section 10;
twelve entries with `resend-api-key` from v0.4.0),
and the PostgreSQL volume `hookrelay-prod_postgres_data`, created once before this first deployment
(section 11; `deploy.sh` refuses a missing one). `docker volume prune` is never used on this host.

From the workstation, with the staging host identity on standard input
([host-unlock.md](../runbooks/host-unlock.md#actions), Action 1) and the first-deployment flag
`--defer-overdue` (no stanza and no job unit exist yet; [deploy/README.md, step 5](../../deploy/README.md#provisioning-order)):

```bash
[ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] && echo "identity matches"
ssh hr-staging 'sudo /opt/hookrelay/deploy/bin/unlock.sh --defer-overdue' < "$HR_STAGING_HOST_AGEKEY"
```

Expected: `identity matches`; then `deploy: environment, secrets, host firewall and Compose
configuration are valid`, `deploy: broker policies hookrelay-events and hookrelay-dlq applied`, the
four `deploy: smoke passed` lines (API 401 with HSTS; the monitoring stack: `smoke passed:
Prometheus and Alertmanager reloaded their configuration, Prometheus scrapes hookrelay-backend and
rabbitmq, Alertmanager routes to the private receivers (HookRelayAlertingHeartbeat active for
heartbeat), Grafana is healthy`, from v0.3.1 with `hookrelay-backend, rabbitmq and alertmanager`;
the sign-in host's discovery document; the dashboard's `/healthz`),
`deploy: deployed ghcr.io/lord-lava/hookrelay@sha256:...`, and `unlock: unlocked`. The first start
includes PostgreSQL's initialisation and Keycloak's realm import (about two minutes). Certificates
are issued during this start (section 14). If the smoke fails only because a certificate is still
being issued, wait two minutes and run the same command again.

On the host (root, helpers of section 2):

```bash
docker inspect --format '{{.Name}} restarts={{.RestartCount}} health={{if .State.Health}}{{.State.Health.Status}}{{end}}' $(compose ps -q)
compose logs backend | grep -E 'HikariPool-1 - (Start completed|Default transaction isolation)|Flyway|Successfully applied' | cut -c1-200 | tail -n 5
compose logs keycloak | grep -E "Realm 'hookrelay' (imported|already exists)" | cut -c1-200
docker volume inspect hookrelay-prod_postgres_data --format '{{.Mountpoint}}'
psql_app -c "SELECT max(version::int) FROM flyway_schema_history WHERE success"
mgmt /actuator/health/readiness | head -n 1
/opt/hookrelay/deploy/bin/deploy.sh --check </dev/null
/opt/hookrelay/deploy/bin/host-state.py status
find /run/hookrelay -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' -o -name '.restore.*' -o -name '.drill.*' \)
compose exec -T backend sh -c '[ -z "${JAVA_TOOL_OPTIONS:-}" ] && echo "JAVA_TOOL_OPTIONS empty" || echo "JAVA_TOOL_OPTIONS SET"' </dev/null
compose exec -T backend env </dev/null | grep -c -i -E 'SSLBUNDLE|SSL_BUNDLE|SPRING_SSL|TRUSTSTORE'
grep -n 'ssl-bundle:' backend/src/main/resources/application*.yml
compose config | grep -nE "ports|profiles|SPRING_PROFILES_ACTIVE"
compose config --profiles
prom /api/v1/targets | python3 -c 'import json, sys; print(sorted((t["labels"]["job"], t["health"]) for t in json.load(sys.stdin)["data"]["activeTargets"]))'
am /api/v2/alerts | python3 -c 'import json, sys; print([(a["labels"]["alertname"], a["status"]["state"], [r["name"] for r in a["receivers"]]) for a in json.load(sys.stdin) if a["labels"]["alertname"] == "HookRelayAlertingHeartbeat"])'
compose exec -T alertmanager amtool alert query --alertmanager.url=http://127.0.0.1:9093 </dev/null
compose exec -T grafana wget -qO- http://127.0.0.1:3000/api/health </dev/null
```

Expected: nine containers (`caddy`, `backend`, `postgres`, `rabbitmq`, `keycloak`, `frontend`,
`prometheus`, `alertmanager`, `grafana`) with `restarts=0` and `healthy`; Hikari started and Flyway
applied every migration of the release without an error; `Realm 'hookrelay' imported`; a mount point
under `/srv/hookrelay-data/docker/volumes/`; the release's newest migration version; `HTTP/1.1 200`;
`deploy: environment, secrets, ... are valid`; `host: unlocked at ...` with every job `OVERDUE`
(deferred); `find` prints nothing; `JAVA_TOOL_OPTIONS empty`; `0` (no trust-store or SSL-bundle
variable; the count, never a value, is printed); `ssl-bundle:` only in a comment line of
`application.yml` (the receiver README's acceptance check: `hookrelay.delivery.transport.ssl-bundle`
unset, so the JDK trust store applies); the plan's step F.1 check: `ports` lines only under `caddy`
(80/tcp, 443/tcp, 443/udp; the monitoring services publish none), `SPRING_PROFILES_ACTIVE: prod`,
and no `profiles` line, and `compose config --profiles` prints nothing (`compose config` leaves out
a service whose profile is not enabled, so the `grep` alone cannot show one); the targets `[('hookrelay-backend', 'up'), ('prometheus', 'up'),
('rabbitmq', 'up')]` at v0.3.0, and from v0.3.1 also `('alertmanager', 'up')` (one per `job_name` of
the release's `deploy/observability/prometheus/prometheus.prod.yml`); `[('HookRelayAlertingHeartbeat', 'active', ['heartbeat'])]`, the positive check
that rule evaluation, Prometheus to Alertmanager and the private routing work end to end (ADR-040:
the heartbeat always fires, severity `info`, routed only to the receiver `heartbeat`, never to `page`
or `ticket`, exempt from every inhibition; on staging that receiver pings nothing);
`amtool` lists `HookRelayAlertingHeartbeat`; Grafana's health JSON with `"database": "ok"`. A
restart above 0 is a finding: keep the logs (deploy/README.md, step 5).

**Re-check.** `scripts/deploy-staging.sh --recheck 13` (workstation, with section 2's variables but
`GD_LOCAL` set to the directory the deployment used, which holds the runner's state) repeats these
checks on the started and unlocked host: one `PASS` or `FAIL` line per check, then
`SECTION 13: ALL PASS`. It is read-only, writes no checkpoint and only logs its result. It leaves out
the first start's container count and restart check, since later operations may restart a container
legitimately; it reads the PostgreSQL volume from `HOOKRELAY_PG_VOLUME`, which a real restore
changes, and requires the running postgres container to mount it; its `prom-targets` expects one
`up` target for each scrape job of the checkout's `prometheus.prod.yml`, and no other; and it adds
`release-pins`: the checkout at `$RC`'s pinned commit and clean, and the backend, PostgreSQL,
Keycloak and dashboard containers running the release's pinned images, and RabbitMQ the image that the
checkout's `compose.prod.yml` pins; `caddy-cpu`: Caddy with the CPU
limit of the checkout's `compose.prod.yml` (v0.4.2 on; a release without one passes); and
`keycloak-admin`, in `--recheck 13` only: realm `master` has the frontend URL that `configure-realm.sh`
sets from v0.4.3 on, and `tmp-admin` is gone. It refuses a state that
belongs to another candidate than `$RC` and `$N1`, or whose upgrade is still in progress.

### Upgrading a deployed host

A host that the runner deployed with an earlier candidate of [the release table](#the-release-table)
(on 2026-12-13: v0.3.0, with N-1 v0.2.1) moves to `$RC` with `scripts/deploy-staging.sh --upgrade`,
using the deployment's own state (`GD_LOCAL` the directory that deployment used). It runs only what
a release upgrade needs, for `$RC` and `$N1`. `$RC` may be more than one release ahead (v0.4.1 to
v0.4.3); then the mandatory steps of every release in between apply as well. The host must be unlocked
with its current release, because the first step is a dump:

**Decision: PROPOSED (lead's recommendation, 2026-12-14), pending maintainer confirmation.** The
upgrade mode, not a fresh-state run: on a deployed host a fresh state refuses at section 11 (a new
record has a new `FANOUT_ACCEPT_EVENTS_FROM`, so it is not the host's file), its section 13 expects
a first start, it repeats the manual sections 15 and 20 and a section 19 drill with a new storage
policy, and it separates the v0.3.0 evidence from the state.

| Section | What the upgrade does |
|---|---|
| before 6 | runs the `logical-dump` job (`pg-dump.sh`, encrypted and uploaded, the database `keycloak` included), checks the new Keycloak dump against its checksum file, reads both dumps off the host with section 18's checks and records the stamp and the SHA-256 in the state (v0.4.2's mandatory step; done for every upgrade). A resumed upgrade takes a new dump only while the earlier Keycloak still runs; once its container has another image or is not the only one (an interrupted recreation), only the recorded dump counts |
| 6 | downloads and verifies `$RC`'s and `$N1`'s assets, digests, signatures and attestations; both tags, both published releases and both tag-push release runs are checked against the table first |
| 7 | checks out `$RC`'s pinned commit on both hosts (the receiver too: the game day's load generator, R9.2-D7, runs from its checkout) and installs the four digest files and `$N1`'s backend digest |
| 11 | sets the four image lines of `deploy/.env.prod` (`HOOKRELAY_IMAGE`, `HOOKRELAY_POSTGRES_IMAGE`, `HOOKRELAY_FRONTEND_IMAGE`, `KEYCLOAK_IMAGE`) to `$RC`'s verified digests; when `$RC` sends email and the recorded file has no email settings yet (v0.3.x to v0.4.x), it appends the seven lines of section 11, "Transactional email", once; it changes no other line. The result is checked like a new file (the keys of `$RC`'s example, 38 or 45, and the staging policy) before section 7's checkout as well, so the email lines follow the checkout at once (v0.4.0's notes: the new checkout's scheduled jobs need `HOOKRELAY_EMAIL_ENABLED`), and the host's file is replaced only if it is still the one the deployment recorded |
| 12 | section 12 again, from `$RC`'s checkout: `docker compose ... up -d --wait` for the receiver's own Compose project, which `deploy.sh` never touches, with the recorded environment file; its checks, its three smoke requests (three more lines in the receiver's ledger), and Caddy's CPU limit as the checkout sets it (0.25 CPU from v0.4.2) |
| 13 | `systemctl reload hookrelay-egress` and `--verify-loaded` (section 7, "A later candidate"); the checkout's Docker drop-in installed, `systemctl daemon-reload`, and the check that systemd applies it (v0.4.3's first mandatory step; nothing is restarted); for an upgrade that turns email on, the store with `resend-api-key` (section 10) replaces the host's store, only if the host's store has the same entry names and recipients without `resend-api-key` and an older SOPS `lastmodified` (that the local store is the host's current one plus only the key is the operator's confirmation; v0.4.0's notes: the key reaches the host only after the checkout); the normal unlock (`unlock.sh` without `--defer-overdue`: section 17 created the jobs, so overdue jobs run), which renders `resend-api-key`; the deployment, then Caddy's configuration: the SHA-256 of every file the running Caddy has mounted must equal the checkout's `deploy/caddy` file, under the host's deployment lock (a follow-up of R9.2-D2): from v0.4.1 `$RC`'s `deploy.sh` applies them itself, so a difference fails the upgrade; for an earlier candidate the runner recreates Caddy and compares again; for a candidate that sends email, `deploy/egress/verify-egress.sh` (as in section 16, evidence file `verify-egress-upgrade-<tag>.txt`) and the email runbook's backend probe of `api.resend.com:443` (`connected`; E7 step 4); then section 13's assertions for `$RC` |

Everything else carries over, because nothing in it depends on the candidate: the release notes of
v0.3.1 and v0.3.2 change no setting, secret, `egress.conf` entry or firewall rule (the key set of
`deploy/.env.prod.example` is the same 38 keys at v0.3.0, v0.3.1 and v0.3.2), v0.3.1's notes say the
staging host needs nothing for its `/fail` signal (no ping URL on staging), v0.3.2 has no mandatory
step, and its alert-rule change reaches the host with the checkout and the deployment's Prometheus
reload. Sections 14, 16 and 21 are not repeated: their v0.3.0 results stay historical evidence, and
the game day's session setup and slot 1 run `verify-egress.sh` again (for a candidate that sends
email, the upgrade's section 13 also runs section 16's verifier, table above).

**To v0.4.x.** v0.4.0's [mandatory upgrade steps](../release-notes/v0.4.0.md) for a host whose
console is enabled, and where the runner carries each out:

| v0.4.0 step | On staging |
|---|---|
| The stop gate (E7 step 0) | not taken: staging (`HOOKRELAY_ALERT_RECEIVER=private`) sends no alert email; it follows E7 steps 1 to 10 instead |
| The sending domain and its DNS; the backend's own key (E7 steps 1 to 3) | by the operator and the maintainer before the upgrade; the runner cannot see Resend, so before the upgrade changes anything it asks the operator to confirm them (`YES`), and it requires `resend-api-key` in `HR_STAGING_STORE_FILE` |
| Reload the firewall right after the checkout | section 13, before the unlock (`deploy.sh` refuses to deploy until then) |
| The email lines right after the checkout | section 11, right after section 7, built and checked before the checkout |
| `resend-api-key` only once the release is checked out, rendered with the identity piped in | section 13: the store goes to the host after the checkout, and the unlock renders it |
| `verify-egress.sh` and the probe of `api.resend.com:443` afterwards | section 13, after the deployment |
| An invitation to a mailbox the operator controls (E7 steps 5 and 6) | not the runner's: E7 steps 5 to 10 follow the upgrade (game day 3, precondition 3) |
| `DB_POOL_MAX_SIZE` of at least 21 | staging's 24 (checked in section 11) |

v0.4.1's one mandatory step concerns only a host that sets `HOOKRELAY_DELIVERY_RETRY_SCHEDULE`, a
key that `deploy/.env.prod.example` does not list, so the staging file never has it. Its `deploy.sh`
applies changed Caddy files itself, which the runner checks after the deployment (table above). No
Caddy restart or other manual step remains. Keycloak's SMTP stays off (`KEYCLOAK_SMTP_ENABLED=false`,
P7): v0.4.0's Keycloak part needs only the firewall reload.

The state never holds checkpoints of two candidates. Before the manifest names `$RC`, the earlier
candidate's checkpoints of sections 6, 7, 11, 12 and 13 (and its release hashes and environment file)
move to `$GD_LOCAL/.staging-deploy/superseded/<tag>/`. Until the upgrade has finished, every mode
except `--upgrade` and `--update-operator-ip` refuses the state, and a normal run or `--recheck 13`
with another `RC` than the state's is refused with the state's candidate named. The upgrade makes
all of these checks read-only, and refuses before it changes the runner's state or a host (it may
have started the VMs) when:

- the deployment is incomplete (a section from 3 to 20 has no checkpoint) or a drill marker remains
  (`--revoke-drill` first, which accepts the earlier candidate's state);
- the state's candidate is not a table entry at its pinned commit, or is not older than `$RC`;
- an input other than the candidate, the store and the host identity differs (a changed operator
  address: record it first with `--update-operator-ip`);
- a host's checkout is neither the earlier candidate's commit nor `$RC`'s, or is not clean;
- the host's encrypted store is not `HR_STAGING_STORE_FILE` (the store may have been rotated since
  the deployment; the upgrade then records the current one); for an upgrade that turns email on, the
  host's store may instead be that store without `resend-api-key`, with the same entry names and
  recipients and an older SOPS `lastmodified`, so a store not edited after the host's is refused;
  that it is the host's current store with only `resend-api-key` added is the operator's
  confirmation (the values cannot be compared encrypted);
- the host's `deploy/.env.prod` is not the file the deployment recorded. Two lines may differ, because a
  game day changes them for good: `HOOKRELAY_PG_VOLUME` (GD-4's restored volume, which must be on the
  data disk and carry `restore-host.sh`'s label) and `SIGNING_KEY_VERSION` (GD-6 and the cleanup under
  P11). The runner builds the recorded file with the host's two values, requires its SHA-256 to be the
  host file's, and records it once the operator has confirmed it. Reconcile any other difference first; on
  the workstation, this prints the names of the settings that differ:
  `diff <(ssh hr-staging 'sudo cat /opt/hookrelay/deploy/.env.prod') "$GD_LOCAL/.staging-deploy/staging.env" | sed -n 's/^[<>] \([A-Z0-9_]*\)=.*/\1/p' | sort -u`;
- the host is locked, or the dump fails or cannot be read off the host.

A host identity that was rotated since the deployment (the cleanup under P11) is accepted: the host's
store must be `HR_STAGING_STORE_FILE`, whose only recipients are the current host identity and the
maintainer. The operator confirms it together with the environment file, and the upgrade records it.

A reboot since the deployment is expected (auto-shutdown at 19:00 UTC): the upgrade guards the
boots of its own run only and leaves the deployment's boot record alone, so the next normal resume
still asks for `--recover-boot` and its re-key and acceptance replay. A stopped upgrade resumes with
`--upgrade` from the first section without a checkpoint. The runner never moves a state to an older
candidate; going back is the image rollback of
[deploy-rollback-rollforward.md](../runbooks/deploy-rollback-rollforward.md), by hand.

The v0.3.0 to v0.3.2 upgrade, on the workstation in bash with section 2's variables:

```bash
git fetch --tags origin && git checkout --detach origin/main     # the runner with the release table
git rev-parse 'v0.3.2^{commit}'                                   # the table's v0.3.2 entry
export RC=v0.3.2 N1=v0.3.1
export GD_LOCAL=<the directory the 2026-12-13 deployment used>   # holds .staging-deploy
scripts/deploy-staging.sh --status
scripts/deploy-staging.sh --upgrade
scripts/deploy-staging.sh --recheck 13
scripts/deploy-staging.sh --status
```

Expected: `071beb8c7df6e7165181af8d6c3092c452a06655`; `--status` names `Candidate: v0.3.0 (N-1
v0.2.1), manifest schema 2`; the upgrade asks to start the VMs (`YES`, then `KEEP`), to confirm the
upgrade (`YES`, with a second SSH session to `hr-staging` open for the firewall reload), prints
the unlock's and `deploy.sh`'s lines as in section 13, then
`SECTION 13: ALL PASS` with `prom-targets` listing four jobs, and `The deployment state is now v0.3.2
(N-1 v0.3.1)`; `--recheck 13` prints `SECTION 13: ALL PASS` again and `No checkpoint or deployment
state was changed`; the last `--status` names `Candidate: v0.3.2 (N-1 v0.3.1), manifest schema 3`
and `Superseded: v0.3.0`. Record both section 13 outputs in the deployment log draft.

The v0.3.2 to v0.4.1 upgrade of game day 3 (precondition 4 of
[staging-game-day.md](staging-game-day.md)), after E7 steps 1 to 3, with `resend-api-key` in the
store of `HR_STAGING_STORE_FILE` and `HR_EMAIL_REPLY_TO` set:

```bash
git fetch --tags origin && git checkout --detach origin/main     # the runner with v0.4.0 and v0.4.1 in its table
git rev-parse 'v0.4.0^{commit}' 'v0.4.1^{commit}'                 # the table's entries
export RC=v0.4.1 N1=v0.4.0
export GD_LOCAL=<the directory the game day 2 deployment used>   # holds .staging-deploy
scripts/deploy-staging.sh --status
scripts/deploy-staging.sh --upgrade
scripts/deploy-staging.sh --recheck 13
```

Expected: the two commits of the table; `--status` names `Candidate: v0.3.2 (N-1 v0.3.1), manifest
schema 3`; the upgrade asks to confirm E7 steps 1 to 3 (`YES`), then as above; section 13 prints
`encrypted store with resend-api-key installed and hash verified`, the unlock's
`render-secrets: rendered resend-api-key` (a name only), `deploy.sh`'s lines as in section 13,
`verify-egress: every expectation met`, `the backend reaches
api.resend.com:443: connected`, `SECTION 13: ALL PASS` and `The deployment state is now v0.4.1 (N-1
v0.4.0)`; `--recheck 13` prints `SECTION 13: ALL PASS`. Record the outputs and each step's UTC time in
the evidence file.

#### From v0.4.1 to v0.4.3

After game day 3 (v0.4.1). Staging never ran v0.4.2, so the steps of both releases apply:

| Step of the notes | Who |
|---|---|
| v0.4.2: a dump of the database `keycloak` before Keycloak 26.8.4 starts | the runner, on the host that the operator unlocked with v0.4.1 |
| v0.4.2: the staging receiver's Compose project | the runner, section 12 |
| v0.4.3: the Docker drop-in and `systemctl daemon-reload` before `deploy.sh` | the runner, section 13 |
| v0.4.3: one run of `configure-realm.sh` with a temporary administrator after `deploy.sh` | the operator, by hand (step 5): the runner never handles an administrator's password; `--recheck 13` checks the result |
| Caddy's CPU limits set by hand with `docker update` | no longer needed: both Compose projects set them; the runner checks both |

No setting, secret, `egress.conf` entry, firewall rule or migration of the application's database
changes, and both examples have v0.4.1's 45 settings. The upgrade deletes no volume and nothing under
`/var/lib/hookrelay/gameday`. It does replace the containers, and with them their Docker logs, and the
databases go on from game day 3's state.

1. **Workstation**, bash, section 2's variables. After game day 3's cleanup, `HR_STAGING_HOST_AGEKEY` and
   `HR_STAGING_HOST_RECIPIENT` are the rotated host identity's and `HR_STAGING_STORE_FILE` is the current
   store:

   ```bash
   git fetch --tags origin && git checkout --detach origin/main     # the runner with v0.4.2 and v0.4.3 in its table
   git rev-parse 'v0.4.2^{commit}' 'v0.4.3^{commit}'                 # the table's entries
   gh release view v0.4.3 --repo Lord-Lava/hookrelay --json isDraft,publishedAt
   export RC=v0.4.3 N1=v0.4.2
   export GD_LOCAL=<the directory of the v0.4.1 deployment's state>   # holds .staging-deploy
   scripts/deploy-staging.sh --status
   ```

   Expected: the table's two commits; the release published; `Candidate: v0.4.1 (N-1 v0.4.0), manifest
   schema 3`. If the operator's address changed, do
   [deploy/azure/README.md, "Your address changed"](../../deploy/azure/README.md) first, then
   `scripts/deploy-staging.sh --update-operator-ip`.

2. **Start the VMs** with section 4's commands, then keep the containers' logs of the game day (host,
   root; the containers are stopped, their logs are still there):

   ```bash
   out=/var/lib/hookrelay/gameday/container-logs-before-v0.4.3; install -d -m 0700 "$out"
   for c in $(docker ps --all --filter label=com.docker.compose.project=hookrelay-prod --format '{{.Names}}'); do (umask 077; docker logs --timestamps "$c" > "$out/$c.log" 2>&1); done
   ls -l "$out"
   ```

3. **Unlock with v0.4.1** (workstation). It starts v0.4.1 again and runs the overdue jobs:

   ```bash
   [ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] && echo "identity matches"
   ssh hr-staging 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < "$HR_STAGING_HOST_AGEKEY"
   ```

   Expected: `identity matches`; `deploy: deployed ...` with v0.4.1's image, `host-state: overdue jobs:
   ... succeeded` and `unlock: unlocked`. Exit 3 means that a job failed: fix it first.

4. **Upgrade** (workstation, a second SSH session to `hr-staging` open):

   ```bash
   scripts/deploy-staging.sh --upgrade
   ```

   It asks, in this order, to start the VMs (`YES`, then `KEEP` or `DISABLE`), to confirm game day 3's
   changes (`YES` only if it names the volume `hookrelay-prod_postgres_data-20261227T090556Z`, the key
   version `v3` and the rotated host identity, as
   [GAME_DAY_2026-12-26.md](../verification/GAME_DAY_2026-12-26.md) records them), and before section 13
   to deploy (`YES`). Expected, besides the lines above: `keycloak dump readable`, `pre-upgrade dump of
   Keycloak's database: keycloak-<UTC>.dump.age`, `Docker drop-in of the checkout installed and loaded;
   stop timeout 2min 30s; nothing restarted`, `SECTION 13: ALL PASS` (19 checks), `The deployment state is
   now v0.4.3 (N-1 v0.4.2)`.

   If `deploy.sh` gives up after 300 seconds, do not restart PostgreSQL: wait until it is `healthy`, then
   run `--upgrade` again. The recorded dump stays the way back to v0.4.1's Keycloak. Its local copy is
   deleted after 7 days, the uploaded one after 21.

5. **Keycloak, by hand** (`ssh -t hr-staging sudo -i`; nobody can sign in while Keycloak is stopped).
   Keycloak prompts for the password, a random one for this session only:

   ```bash
   cd /opt/hookrelay
   dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
   dc stop keycloak
   dc run --rm --no-deps keycloak --config-file=/run/secrets/keycloak.conf bootstrap-admin user --optimized --username tmp-admin
   dc start keycloak
   until [ "$(docker inspect --format '{{.State.Health.Status}}' "$(dc ps -q keycloak)")" = healthy ]; do sleep 5; done
   deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin
   curl -fsS http://172.30.0.30:8080/realms/master/.well-known/openid-configuration | python3 -c 'import json, sys; print(json.load(sys.stdin)["issuer"])'
   ```

   Expected: the lines of [keycloak-operations.md, "Verification"](../runbooks/keycloak-operations.md#verification),
   last `configure-realm: realm hookrelay configured`; then `http://localhost:8081/realms/master`. Game
   day 3's cleanup deleted `gd-owner` and `gd-member`: section 15 creates them again for the next run, and
   the same administrator can do it now. Then delete the administrator:

   ```bash
   dc exec keycloak /opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server http://localhost:8080 --realm master --user tmp-admin
   id=$(dc exec -T keycloak /opt/keycloak/bin/kcadm.sh get users -r master -q username=tmp-admin -q exact=true --fields id --format csv --noquotes --config /tmp/kcadm.config </dev/null | tr -d '\r')
   dc exec -T keycloak /opt/keycloak/bin/kcadm.sh delete "users/$id" -r master --config /tmp/kcadm.config </dev/null
   dc exec -T keycloak rm -f /tmp/kcadm.config </dev/null
   ```

6. **Check.** On the workstation `scripts/deploy-staging.sh --recheck 13`: `SECTION 13: ALL PASS` with 20
   checks, `keycloak-admin` last. On the host, with section 2's helpers, PostgreSQL's new settings:

   ```bash
   psql_app -c "SELECT name, setting, unit FROM pg_settings WHERE name IN ('checkpoint_timeout', 'max_wal_size', 'shared_buffers') ORDER BY name"
   df -h /srv/hookrelay-data
   ```

   Expected: `checkpoint_timeout|900|s`, `max_wal_size|4096|MB`, `shared_buffers|32768|8kB`. The write-ahead
   log can use up to 3 GB more than before, and GD-4's restore needs the backup's size plus 10 % and 5 GiB
   free.

Until the next deployment, `deploy.sh --rollback` goes back to v0.4.1's backend, the release that ran
before, and not to N-1 v0.4.2: the runner installs only v0.4.2's digest. GD-6 deploys N-1 by that digest
first, so its own `--rollback` is not affected. Record the outputs and each step's UTC time in the evidence
file.

Then came the test users and the tenants (sections 15 and 20) and the load trial of 2026-12-28.

#### From v0.4.3 to v0.4.4

**Done on staging on 2026-12-29** ([record](../verification/LOAD_TRIAL_2026-12-29.md#1-session)); not repeated for game day 4.

After the load trial of 2026-12-28 (v0.4.3). What the [release notes](../release-notes/v0.4.4.md) ask of a host on v0.4.3, and
what else changes:

| Item | Who |
|---|---|
| Mandatory steps of the notes | none for a host on v0.4.3 |
| RabbitMQ 4.4.2 | the runner, section 13: `deploy.sh` replaces the container, which keeps its data volume, and imports the policies again. The check `release-pins` compares the running image |
| Keycloak's two temporary directories (their owner and mode) | the runner, section 13: `deploy.sh` replaces the container, whose image also changes. Step 5 shows the result |
| `configure-realm.sh` with a temporary administrator | **not again.** The script and the realm files are the same in both releases, and the frontend URL that it set for realm `master` stays in Keycloak's database. `--recheck 13` checks it (`keycloak-admin`). Only if that check fails does step 5 of [the upgrade to v0.4.3](#from-v041-to-v043) apply |
| The dump of Keycloak's database | the runner, as before every upgrade. Keycloak's version is 26.8.4 in both releases, so going back does not need it |

No setting, secret, `egress.conf` entry, firewall rule or migration changes. The upgrade replaces the containers,
and with them their Docker logs. The databases go on from the load trial's state.

1. **Workstation**, bash, section 2's variables:

   ```bash
   git fetch --tags origin && git checkout --detach origin/main     # the runner with v0.4.4's commit in its table
   git rev-parse 'v0.4.3^{commit}' 'v0.4.4^{commit}'                 # the table's entries
   grep -E '^  v0\.4\.[34]=' scripts/deploy-staging.sh                # the runner's own entries
   gh release view v0.4.4 --repo Lord-Lava/hookrelay --json isDraft,publishedAt
   export RC=v0.4.4 N1=v0.4.3
   export GD_LOCAL=<the directory of the v0.4.3 deployment's state>   # holds .staging-deploy
   scripts/deploy-staging.sh --status
   ```

   Expected: the table's two commits, and the same two in the runner; the release published; `Candidate:
   v0.4.3 (N-1 v0.4.2), manifest schema 3`. If v0.4.4's entry is still a marker, stop: `--status` does not
   check it, and `--upgrade` refuses it. If the operator's address changed, do
   [deploy/azure/README.md, "Your address changed"](../../deploy/azure/README.md) first, then
   `scripts/deploy-staging.sh --update-operator-ip`.

2. **Start the VMs** with section 4's commands, then keep the containers' logs of the load trial (host,
   root; the containers are stopped, their logs are still there):

   ```bash
   out=/var/lib/hookrelay/gameday/container-logs-before-v0.4.4; install -d -m 0700 "$out"
   for c in $(docker ps --all --filter label=com.docker.compose.project=hookrelay-prod --format '{{.Names}}'); do (umask 077; docker logs --timestamps "$c" > "$out/$c.log" 2>&1); done
   ls -l "$out"
   ```

3. **Unlock with v0.4.3** (workstation). It starts v0.4.3 again and runs the overdue jobs:

   ```bash
   [ "$(age-keygen -y "$HR_STAGING_HOST_AGEKEY")" = "$HR_STAGING_HOST_RECIPIENT" ] && echo "identity matches"
   ssh hr-staging 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < "$HR_STAGING_HOST_AGEKEY"
   ```

   Expected: `identity matches`; `deploy: deployed ...` with v0.4.3's image, and `unlock: unlocked`. Exit 3
   means that a job failed: fix it first.

4. **Upgrade** (workstation, a second SSH session to `hr-staging` open):

   ```bash
   scripts/deploy-staging.sh --upgrade
   ```

   It asks to start the VMs (`YES`, then `KEEP` or `DISABLE`) and, before section 13, to deploy (`YES`). It
   does not ask `KEEP` or `DISABLE` when an earlier run with this state turned the auto-shutdown off, even if
   the schedule is on again: turn it off with section 4's commands if this session passes 19:00 UTC. It
   asks about a changed volume, key version or host identity only if one changed since the upgrade to v0.4.3;
   the load trial changed none, so such a question is a reason to stop and look. Expected: `keycloak dump
   readable`, `pre-upgrade dump of Keycloak's database: keycloak-<UTC>.dump.age`, `Docker drop-in of the
   checkout installed and loaded; stop timeout 2min 30s; nothing restarted`, `render-secrets: rendered
   resend-api-key` (a name only), `verify-egress: every expectation met`, `the backend reaches
   api.resend.com:443: connected`, `SECTION 13: ALL PASS` (19 checks) and `The deployment state is now v0.4.4 (N-1
   v0.4.3)`.

   While RabbitMQ is replaced, accepted events wait in the outbox. If `deploy.sh` gives up after 300 seconds,
   do not restart PostgreSQL: wait until it is `healthy`, then run `--upgrade` again.

5. **Check.** On the workstation `scripts/deploy-staging.sh --recheck 13`: `SECTION 13: ALL PASS` with 20
   checks, `keycloak-admin` last. On the host, with section 2's helpers:

   ```bash
   compose exec -T rabbitmq rabbitmqctl version </dev/null
   docker inspect --format '{{json .HostConfig.Tmpfs}}' "$(compose ps -q keycloak)"
   ```

   Expected: `4.4.2`; both directories under `/opt/keycloak/data` with `uid=1000,gid=0,mode=0700`.

No step by hand remains besides starting the VMs, the unlock and the runner's questions. `deploy.sh --rollback`
goes back to v0.4.3's backend, which is also N-1; RabbitMQ stays on 4.4.2. Record the outputs and each step's
UTC time in the evidence file.

Then come the re-keying of the existing tenants (section 20, "A later session"), the
[load trial](staging-load-trial.md) and the [game day](staging-game-day.md), in this order. The test users and
the tenants of the load trial are kept: create neither again.

## 14. Publicly trusted certificates

Caddy obtains Let's Encrypt certificates for the three names over HTTP-01 on port 80; the receiver's
Caddy for its own name. From the workstation:

```bash
for h in api.staging.hook-relay.dev auth.staging.hook-relay.dev app.staging.hook-relay.dev receiver.staging.hook-relay.dev; do
  echo "== $h"
  cert=$(openssl s_client -connect "$h:443" -servername "$h" -verify_return_error </dev/null 2>/dev/null | openssl x509 -noout -text)
  printf '%s\n' "$cert" | grep -E 'Issuer:|Subject:|DNS:|Not After'
  # OpenSSL 3 prints "O = Let's Encrypt", LibreSSL "O=Let's Encrypt"
  if printf '%s\n' "$cert" | grep -E 'Issuer:' | grep -qE "O ?= ?Let's Encrypt"; then echo "issuer ok"; else echo "ISSUER IS NOT LET'S ENCRYPT"; fi
done
curl -sS -o /dev/null -D - https://api.staging.hook-relay.dev/v1/endpoints | grep -i -E '^(HTTP|strict-transport-security)'
curl -sS -o /dev/null -w '%{http_code}\n' https://api.staging.hook-relay.dev/actuator/health
curl -fsS https://auth.staging.hook-relay.dev/realms/hookrelay/.well-known/openid-configuration \
  | python3 -c 'import json, sys; d = json.load(sys.stdin); print(d["issuer"], d["code_challenge_methods_supported"])'
curl -sS -o /dev/null -w '%{http_code}\n' https://auth.staging.hook-relay.dev/admin/
curl -sS -o /dev/null -w '%{http_code}\n' https://app.staging.hook-relay.dev/healthz
curl -sS -o /dev/null -w '%{http_code}\n' http://api.staging.hook-relay.dev/v1/endpoints
```

(`-text` and `grep` work with both OpenSSL and the LibreSSL of macOS, whose `x509` has no `-ext`
option.) Expected: for each name an issuer with `O=Let's Encrypt` (or `O = Let's Encrypt`) and
`issuer ok`, the name itself as the only DNS entry of
the subject alternative name, and an end date about 90 days ahead; `HTTP/2 401` (or `HTTP/1.1 401`)
with `strict-transport-security`; `404`; `https://auth.staging.hook-relay.dev/realms/hookrelay
with `S256` advertised (realm discovery may also list `plain`); `404`; `200`; `308`
(Caddy's redirect to HTTPS). Independently verify that the live `hookrelay-dashboard` client sets
`pkce.code.challenge.method=S256`; realm-wide discovery does not establish client enforcement. Keep the `caddy_data` volumes:
Let's Encrypt allows 5 duplicate certificates per week per name set
([certificate-acme-failure.md](../runbooks/certificate-acme-failure.md)).

## 15. Keycloak realm and clients

On the host, [deploy/README.md, Keycloak](../../deploy/README.md#keycloak-dashboard-identity-step-a1)
steps 4 to 6 with the runbook's commands ([keycloak-operations.md](../runbooks/keycloak-operations.md#bootstrap-administrator)),
in an SSH session with a terminal (`ssh -t hr-staging sudo -i`): Keycloak prompts for the temporary
administrator's password, which the operator chooses at random and keeps only for this session.

```bash
cd /opt/hookrelay
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml stop keycloak
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml run --rm --no-deps keycloak \
  --config-file=/run/secrets/keycloak.conf bootstrap-admin user --optimized --username tmp-admin
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml start keycloak
until [ "$(docker inspect --format '{{.State.Health.Status}}' "$(compose ps -q keycloak)")" = healthy ]; do sleep 5; done
deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin
```

Expected: `configure-realm.sh` names the two clients whose secrets it set, the two
service-account roles, `admin-cli` and the default roles, and SMTP cleared, and prints no value.

**Synthetic test accounts** (maintainer decision P7, 2026-12-12): with the same temporary
administrator, create `gd-owner` and `gd-member` directly with a verified address, the game day's
two accounts; SMTP stays off. Use the operator mailbox configured as `ACME_EMAIL` with
`+hookrelay-gd-owner` and `+hookrelay-gd-member` aliases (strip any existing plus suffix first).
The imported realm makes email the username; sign in with each full alias. Keycloak SMTP stays **disabled** on staging
(`KEYCLOAK_SMTP_ENABLED=false`) for the initial deployment and all of R9.2 (P7), although the store
holds `keycloak-smtp-password` (section 1.1). The Keycloak SMTP change (v0.4.0; AUTH_PLAN D-A19 to
D-A26) makes `deploy.sh` accept `KEYCLOAK_SMTP_ENABLED=true` on the beta and the staging host only and
refuse it in production, and staging's bounded SMTP verification window (evidence item E7 and
[keycloak-operations.md, SMTP settings](../runbooks/keycloak-operations.md#smtp-settings-resend-question-q-a03))
runs only after R9.2. kcadm's configuration goes to
`/tmp/kcadm.config`, as in the runbook: `/tmp` is a tmpfs that the container's user can always write to.
Do not use Keycloak's other tmpfs, `/opt/keycloak/data/tmp`: up to v0.4.3, after a
stop and start of the container, as in the block above, Docker mounts it owned by root with mode 0755, and
the sign-in fails (load trial, 2026-12-28).

```bash
dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
kc=/tmp/kcadm.config
dc exec keycloak /opt/keycloak/bin/kcadm.sh config credentials --config "$kc" --server http://localhost:8080 --realm master --user tmp-admin
for u in gd-owner gd-member; do
  read -r -p "address for $u: " address
  dc exec -T keycloak /opt/keycloak/bin/kcadm.sh create users -r hookrelay --config "$kc" \
    -s "username=$u" -s "email=$address" -s emailVerified=true -s enabled=true \
    -s firstName=Synthetic -s "lastName=$u" </dev/null
  dc exec keycloak /opt/keycloak/bin/kcadm.sh set-password -r hookrelay --username "$address" --config "$kc"
  dc exec -T keycloak /opt/keycloak/bin/kcadm.sh get users -r hookrelay -q email="$address" --fields username,firstName,lastName,emailVerified,requiredActions --config "$kc" </dev/null
done
dc exec -T keycloak rm -f "$kc" </dev/null
```

`set-password` without `--new-password` prompts for the password on the terminal (no argument, no
log); if the installed kcadm does not prompt, stop and record the deviation instead of putting a
password on a command line. Expected: `Created new user with id '...'` twice; the listing shows both
users with a `firstName`, a `lastName`, `"emailVerified" : true` and no required action. The names matter:
the realm file sets no user profile of its own, so Keycloak's default one applies, which requires both of
every user. Without them Keycloak asks for them at the first sign-in ("Update Account Information"), and
`requiredActions` does not show it. For a user created without them, with the ID of
`get users ... --fields id`: `dc exec -T keycloak /opt/keycloak/bin/kcadm.sh update users/<id> -r hookrelay
--config "$kc" -s firstName=Synthetic -s lastName=<user> </dev/null`. Record, as
[keycloak-operations.md](../runbooks/keycloak-operations.md#mark-a-known-users-email-as-verified-where-smtp-is-off)
requires for a verified address while SMTP is off: the user, the evidence (a synthetic address
on the operator's own mailbox, created by the operator), the operator, and the decision (P7,
2026-12-12; SMTP off for the game day, verified only in the bounded window after it, as above). The
accounts are deleted at the game day's cleanup. Then delete the temporary administrator with the
runbook's block (end of "Bootstrap administrator"). The dashboard needs no recreate: it read its
client-secret file at start, and `configure-realm.sh` has now set the same value in Keycloak. Check
the sign-in path:

```bash
curl -sS -o /dev/null -w '%{http_code} %{redirect_url}\n' https://app.staging.hook-relay.dev/
```

Expected: the dashboard's start page answers with its sign-in page or a redirect to
`https://auth.staging.hook-relay.dev/realms/hookrelay/...` (record which); a sign-in that ends on the
dashboard's error page with `token_exchange_failed` in its log means the client secret was not set
([deploy/README.md, step 7](../../deploy/README.md#provisioning-order)). Sign in once as each test
account at `https://app.staging.hook-relay.dev`: no email-verification page and no "Update Account
Information" page appears. This also
exercises G-A2 (the temporary administrator from the runbook alone) by the operator: record every
deviation.

## 16. Egress verification

On the host as root:

```bash
/opt/hookrelay/deploy/egress/verify-egress.sh | tee "$GD_DIR/verify-egress-provisioning.txt"
tail -n 1 "$GD_DIR/verify-egress-provisioning.txt"
grep -E 'NOT CONFIGURED|NOT VERIFIED|FAIL' "$GD_DIR/verify-egress-provisioning.txt"
```

Expected: the last line `verify-egress: every expectation met`; the only `[NOT CONFIGURED]` line is
the edge admission (decision D-07 has no provider for staging either); no `FAIL`; and no `NOT
VERIFIED` line (the dashboard, Keycloak and the monitoring stack are running) except, possibly, the
route check of the inbound probes below. "Blocked" means no answer before the timeout: a refused
connection means the packet got through and is a `FAIL`, never isolation. The monitoring probes
(ADR-040) pass from each service's own network namespace: Prometheus reaches only its scrape targets
and Alertmanager, Grafana only Prometheus, Alertmanager neither Prometheus nor any outside address
(private receivers: no `alert-egress` network on staging, so it has no route to `1.1.1.1:443` or the
SMTP ports, and the script prints no alert-email or dead-man's-switch line, which it prints only
when that network exists), and a throwaway container on `obs` none of the three; the counter
`obs_denied` grows. The inbound probes into `hr-obs` (Prometheus's `172.33.0.10:443` from the egress
and the restore networks) first check with `ip route get` that the host routes the address into
the bridge: without that route the script prints `[NOT VERIFIED] inconclusive: the host routes
172.33.0.10 elsewhere or not at all, not into hr-obs (ip route get), so ... is not probed` and skips
the probe, and a failure of `ip route get` itself is a `FAIL`. Docker gives an internal network's
bridge its gateway address, so the route is expected; this is its first check on a host
([deploy/README.md, What is verified](../../deploy/README.md#what-is-verified)): record the result,
and an `inconclusive` line as a finding (the isolation of `hr-obs` from that network is then not
verified). `alert_egress_denied` is the email mode's counter: on staging nothing reaches it (record
its value, unchanged). The restore network's probe (pull request #97) creates the network
`hookrelay-restore` (bridge `hr-restore`, `172.35.0.0/24`) for a moment and probes from
`172.35.0.99`: the metadata address, an RFC 1918 address, the platform address and a port other
than 443 are all blocked and the counter `restore_denied` grows by at least 4, and, with the route,
Prometheus's `172.33.0.10:443` is blocked as well (`obs_denied`) (chain `from_restore`, which admits only TCP 443 to public addresses, name resolution and
the containers of one restore among themselves; its chain `restore_targets` stays empty and jumps
to `restore_targets_only` only with pinned backup ranges, `HOOKRELAY_BACKUP_EGRESS_V4`, which
staging does not set). That probe reports `[NOT VERIFIED]` while the network exists (a restore or
drill runs, or a killed one left it: `docker network rm hookrelay-restore` once none runs), so run
this section with no restore or drill running. The probes and the SSH tunnel to `obs` have not run
on a host before this one: record their first result. If the first run fails during an image pull,
run it again unchanged (as on the beta host, deployment log 2026-12-06).

## 17. pgBackRest: stanza, schedules, first full backup

On the host as root ([backup-restore.md, First setup on the host](backup-restore.md#first-setup-on-the-host)
steps 3 and 4; [deploy/README.md, step 9](../../deploy/README.md#provisioning-order)):

```bash
/opt/hookrelay/scripts/backup/pgbackrest.sh stanza-create </dev/null
/opt/hookrelay/scripts/backup/pgbackrest.sh check </dev/null
install -m 0644 /opt/hookrelay/deploy/systemd/hookrelay-* /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now hookrelay-host-state.service
systemctl enable --now hookrelay-backup-full.timer hookrelay-backup-diff.timer hookrelay-backup-verify.timer \
  hookrelay-logical-dump.timer hookrelay-rabbitmq-export.timer hookrelay-storage-check.timer
/opt/hookrelay/deploy/bin/host-state.py run-overdue </dev/null; echo "exit=$?"
/opt/hookrelay/deploy/bin/host-state.py status
/opt/hookrelay/scripts/backup/pgbackrest.sh info </dev/null
compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT archived_count, failed_count, last_archived_time FROM pg_stat_archiver" </dev/null
compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT count(*) FROM pg_ls_archive_statusdir() WHERE name LIKE '%.ready'" </dev/null
systemctl list-timers --all 'hookrelay-*' --no-pager
```

Expected: `stanza-create` and `check` succeed (a certificate error is
[the CA bundle](backup-restore.md#tls-to-azure-blob-storage-the-ca-bundle-v011); a `403` means the
storage firewall does not admit the staging subnet, which the maintainer fixes in Azure); `exit=0`;
`host: unlocked` with a recent success for `backup-full`, `logical-dump`, `rabbitmq-export` and
`backup-verify` and nothing `OVERDUE`; `info` lists one full backup with `status: ok` and the
`aes-256-cbc` cipher; `failed_count` 0 and a recent `last_archived_time`; `0` `.ready` segments; six
timers. The live backup access (the `rwdl` SAS from the store) is now verified; record the backup
label (for example `20261213-...F`).

## 18. Encrypted logical backups

`host-state.py run-overdue` above ran the `logical-dump` job: `scripts/backup/pg-dump.sh` encrypted
the dumps to `HOOKRELAY_DUMP_RECIPIENT` and uploaded them under `logical/`. Check on the host that no
plaintext remains, then off the host that the uploaded files decrypt with the dump identity, which
never leaves the workstation:

```bash
# host, root
ls -l /var/backups/hookrelay/ | tail -n 8
find /var/backups/hookrelay -name '*.dump' -print
```

Expected: `hookrelay-<UTC>.dump.age`, `keycloak-<UTC>.dump.age`, the two manifests and the `.sha256`
of one stamp; `find` prints nothing (no unencrypted dump).

```bash
# workstation (the storage firewall admits the operator's address; --auth-mode key fetches the
# account key from the management plane and never prints it)
az storage blob list --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups \
  --prefix logical/ --auth-mode key --query "[].{name:name, size:properties.contentLength}" --output table
stamp=<the UTC stamp listed, for example 20261213T091502Z>
mkdir -p -m 0700 "$GD_LOCAL/dump-check" && cd "$GD_LOCAL/dump-check"
for f in "hookrelay-$stamp.dump.age" "keycloak-$stamp.dump.age" "hookrelay-$stamp.sha256" \
  "hookrelay-$stamp.manifest.json" "hookrelay-$stamp.manifest-after.json"; do
  az storage blob download --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups \
    --name "logical/$f" --file "$f" --auth-mode key --no-progress --output none
done
shasum -a 256 -c "hookrelay-$stamp.sha256"
pg_image=$(cat "$GD_LOCAL/release-$RC/postgres-image-digest.txt")
for db in hookrelay keycloak; do
  age -d -i "$HR_STAGING_DUMPS_AGEKEY" "$db-$stamp.dump.age" \
    | docker run --rm -i --network none --entrypoint pg_restore "$pg_image" --list >/dev/null && echo "$db dump readable"
done
cd "$GD_LOCAL" && rm -rf "$GD_LOCAL/dump-check"
```

Expected: the files of the stamp under `logical/`; every `shasum` line `OK`; `hookrelay dump
readable`, `keycloak dump readable`. The decrypted stream only passes through the pipe. A blob name
that differs (the path prefix inside the container) is read from the listing; `pg-dump.sh`
documents the naming.

## 19. Restore verification with a scoped drill credential

A repository drill only reads the repository, so it must not use the `rwdl` token of the store
([deploy/azure/README.md, step 10](../../deploy/azure/README.md#10-storage-for-off-host-backups-beta),
"Restore drills use their own, read-only credential"). **Staging has no drill credential yet.** What
is needed, and created here for the duration of the drill only: a second stored access policy on
container `hookrelay-backups` of the staging backup storage account with permissions `rl` (read and
list) and an expiry at most 24 hours ahead, a service SAS bound to it, and a drill-only directory
in tmpfs holding that token and a copy of `pgbackrest-repo1-cipher-pass`, nothing else. The
container then holds two of its five possible policies.

Before tenants exist the host is idle, so the drill is `--latest`
([backup-restore.md, Which repository drill](backup-restore.md#the-drill)). On the host as root:

```bash
compose exec -T postgres psql -U postgres -d hookrelay -At -c 'SELECT pg_switch_wal()' </dev/null
/opt/hookrelay/scripts/backup/pgbackrest.sh check </dev/null
compose exec -T postgres psql -U postgres -d hookrelay -At -f - < scripts/backup/manifest.sql > "$GD_DIR/expected.manifest.json"
```

On the workstation (the policy name is chosen here and kept in the private record only). The
`if` checks first that the account belongs to `hookrelay-staging`, so a wrong
`HR_STAGING_BACKUP_ACCOUNT` can never create or delete a policy elsewhere; the token goes from
`az` straight into the SSH session's standard input and lands only in the host's tmpfs (no file on
the workstation, nothing printed):

```bash
drill_policy="drill-$(date -u +%Y%m%d%H%M)"
drill_expiry=$(date -u -v+12H +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d '+12 hours' +%Y-%m-%dT%H:%M:%SZ)
if [ "$(az storage account show --name "$HR_STAGING_BACKUP_ACCOUNT" --query resourceGroup --output tsv)" = hookrelay-staging ]; then
  az storage container policy create --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups \
    --name "$drill_policy" --permissions rl --expiry "$drill_expiry" --auth-mode key
  az storage container generate-sas --account-name "$HR_STAGING_BACKUP_ACCOUNT" --name hookrelay-backups \
    --policy-name "$drill_policy" --https-only --auth-mode key --output tsv \
    | ssh hr-staging 'sudo install -d -m 0700 /run/hookrelay/drill-secrets && sudo tee /run/hookrelay/drill-secrets/pgbackrest-repo1-azure-key >/dev/null && sudo chmod 0400 /run/hookrelay/drill-secrets/pgbackrest-repo1-azure-key'
  az storage container policy list --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups --auth-mode key --output table
else
  echo "STOP: the account is not in hookrelay-staging"
fi
```

Expected: no `STOP`; two policies, `rwdl` (the store's) and `rl` (the drill's) with the intended
expiries. On the host as root:

```bash
install -m 0400 /run/hookrelay/secrets/pgbackrest-repo1-cipher-pass /run/hookrelay/drill-secrets/pgbackrest-repo1-cipher-pass
ls /run/hookrelay/drill-secrets
export HOOKRELAY_PGBACKREST_REPO_TYPE=azure
export HOOKRELAY_PGBACKREST_AZURE_ACCOUNT=$(sed -n 's/^HOOKRELAY_BACKUP_AZURE_ACCOUNT=//p' /opt/hookrelay/deploy/.env.prod)
export HOOKRELAY_PGBACKREST_REPO_PATH=$(sed -n 's/^HOOKRELAY_PGBACKREST_REPO_PATH=//p' /opt/hookrelay/deploy/.env.prod)
scripts/backup/restore-drill.sh --image "$(cat deploy/postgres-image-digest.txt)" --latest \
  --secrets-dir /run/hookrelay/drill-secrets --expected "$GD_DIR/expected.manifest.json" \
  --app-check "$(cat /var/lib/hookrelay/releases/image-digest.txt)" --expect-keycloak-realm \
  --report "$GD_DIR/drill-report-provisioning.json" --max-rto 7200 </dev/null; echo "exit=$?"
rm -rf /run/hookrelay/drill-secrets
unset HOOKRELAY_PGBACKREST_REPO_TYPE HOOKRELAY_PGBACKREST_AZURE_ACCOUNT HOOKRELAY_PGBACKREST_REPO_PATH
python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print(r["status"], r["mode"], r["rto_seconds"], r["flyway_version"], r["app_readiness_http_status"], r["keycloak_realm_rows"], r["problems"])' "$GD_DIR/drill-report-provisioning.json"
docker ps -a --filter name=hrdrill- --format '{{.Names}}'; docker volume ls --filter name=hrdrill- -q
docker network ls --filter name=hookrelay-restore -q; find /run/hookrelay -maxdepth 1 -name '.drill.*'
```

Expected: exactly the two files; `restore-drill: PASS (latest), rto_seconds=...`, `exit=0`; the
report line `PASS latest <seconds> <version> 200 1 []`; no `hrdrill-` container or volume left, no
network `hookrelay-restore` (the drill runs on it, filtered by chain `from_restore` of the host
firewall, and removes it; one drill or restore at a time) and no `.drill.*` directory (the drill's
copies of the secrets, next to `/run/hookrelay/drill-secrets` on tmpfs). Then
revoke the drill credential from the workstation and wait for revocation (at most 30 seconds):

```bash
if [ "$(az storage account show --name "$HR_STAGING_BACKUP_ACCOUNT" --query resourceGroup --output tsv)" = hookrelay-staging ]; then
  az storage container policy delete --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups \
    --name "$drill_policy" --auth-mode key
else
  echo "STOP: the account is not in hookrelay-staging"
fi
sleep 35
az storage container policy list --account-name "$HR_STAGING_BACKUP_ACCOUNT" --container-name hookrelay-backups --auth-mode key --output table
```

Expected: one policy left, the store's `rwdl`. If the runner's section 19 is interrupted, its
private drill-policy-name marker stays; once no drill or restore runs,
`scripts/deploy-staging.sh --revoke-drill` (with `GD_LOCAL` set to the deployment's directory)
deletes exactly that read-and-list policy, never the `rwdl` one, removes the host's drill credential
directory and the marker; when the `rwdl` policy is already the only one, it deletes nothing and
removes the marker. It refuses, naming what remains, while drill containers or volumes (`hrdrill-*`),
the network `hookrelay-restore` or a `/run/hookrelay/.drill.*` directory exist or a restore runs:
once no drill runs, remove what it names (`docker rm -f`, `docker volume rm`,
`docker network rm hookrelay-restore`, `rm -rf` of the directory) and run it again. The runner
revokes the policy itself after a drill that failed with a known outcome. This is the first host
drill of
[backup-restore.md](backup-restore.md#schedules-private-beta-host) ("monthly (first run: step R9.2)")
for staging. The drill restores into a throwaway volume and leaves the deployment untouched; the
game day's GD-4 then runs the real restore of the deployment (`restore-host.sh`) to a named restore
point under load. GD-4 is a disaster restore, not a drill: it uses the host's full secrets
directory, `HOOKRELAY_SECRETS_DIR`, and no drill credential (decision G4-2, maintainer,
2026-12-12).

## 20. Synthetic tenants and end-to-end delivery acceptance

The tenants are created the way a customer would create them: in the dashboard with the test
account `gd-owner` (section 15), organizations `gd-tenant-a`, `gd-tenant-b`, `gd-tenant-c` and
`gd-tenant-d` with one project each (`gd-a` to `gd-d`) and one API key per project
([README, Creating API keys](../../README.md#creating-api-keys)). Each key is shown once: paste it
straight into its file on the receiver host, in the root-owned tmpfs directory `/run/hr-gameday`, and
nowhere else (synthetic staging keys; the same handling as a real key). Every receiver command of the
game day runs as root (`ssh -t hr-staging-receiver sudo -i`): a directory under `/run` stays while the
VM runs, unlike a user's `XDG_RUNTIME_DIR`, which disappears with the user's last session, and it is
gone at every deallocation:

```bash
# receiver, as root
install -d -m 0700 /run/hr-gameday
for t in a b c d; do
  read -rs -p "paste the API key of tenant $t (not echoed), then Enter: " key; echo
  (umask 077; printf '%s\n' "$key" > "/run/hr-gameday/key-$t"; printf 'X-Api-Key: %s\n' "$key" > "/run/hr-gameday/hdr-$t")
done
unset key
wc -c /run/hr-gameday/key-?
```

Expected: four key files of 65 bytes (`hr_live_<12>_<43>` plus a newline); nothing echoed.
**A later session** after a deallocation finds `/run/hr-gameday` empty: the raw keys and the
endpoint secrets cannot be shown again. Re-key then: in the dashboard revoke each tenant's key and
create a new one (paste it as above), and rotate each endpoint's signing secret, saving the new one
(`POST /v1/endpoints/{id}/rotate-secret` returns it once; `endpoint-<name>` files are re-created from
`GET /v1/endpoints`). Record the re-keying in the evidence file.

**The state since 2026-12-28.** The database holds two sets of these four organizations: game day 3's, which are
deactivated, and the first load trial's, which are active, with their projects, keys and five endpoints. The load
trial of 2026-12-29 used the active set and game day 4 uses it too; each session only re-keys it. **Do not create a third set:** GD-4 step 0 of the
game day expects each name exactly twice. The endpoints exist too: of the endpoint block below run only its first
three lines (`cd`, `API`, `R`), never `create`, and then the acceptance check.

**Emails of a re-keying: 13.** Staging sends real notices: one for each revoked key (4), each new key (4) and each
rotated secret (5; a tenant with a second active key costs one more, staging-game-day.md, section 6), all to `gd-owner`, the only owner or admin of the four organizations (`SecurityMail`;
[EMAIL_PLAN.md](../EMAIL_PLAN.md), section 8.1). `HOOKRELAY_EMAIL_BUDGET_DAILY` allows 20 per UTC day, so **a second
re-keying on the same UTC day goes over the limit.** What is over it waits until 00:00 UTC, counts against the new
day's 20, and fails (`EXPIRED`) 23 hours after it was queued, for example while the VMs are deallocated. The
alert `HookRelayEmailQuotaOrBudgetExhausted` fires after 10 minutes with waiting emails and no budget left.
The count is read from the code, not measured.

`curl -H @file` reads the header from the file, so no key appears on a command line. Endpoints and
subscriptions (one per tenant for the game day, plus a dead-letter endpoint for tenant A), each
endpoint's signing secret saved once, in the same directory:

```bash
cd /run/hr-gameday
API=https://api.staging.hook-relay.dev
R=https://receiver.staging.hook-relay.dev
create() {  # create <tenant> <name> <path> <event type>
  curl -fsS -H @"hdr-$1" -H 'Content-Type: application/json' \
    --data "{\"url\":\"$R$3?ep=$2\",\"description\":\"game day $2\"}" "$API/v1/endpoints" \
    | python3 -c 'import json,sys,os; d=json.load(sys.stdin); n=sys.argv[1]; os.umask(0o077); open("secret-"+n,"w").write(d["signingSecret"]); open("endpoint-"+n,"w").write(d["id"]); print(n, d["id"], d["url"], d["enabled"])' "$2"
  curl -fsS -o /dev/null -w "subscription $2 %{http_code}\n" -X PUT -H @"hdr-$1" "$API/v1/endpoints/$(cat "endpoint-$2")/subscriptions/$4"
}
create a a1 /hook/ok gd.load
create b b1 /hook/ok gd.load
create a a-dlq /hook/gone gd.dlq
create c c1 /hook/ok gd.load
create d d1 /hook/ok gd.load
```

Expected: five lines `<name> <uuid> https://receiver.staging.hook-relay.dev/hook/...?ep=<name> True`
and five `subscription <name> 201`. Tenant D exists only for S-A5 of the game day, which deactivates
its organization; tenant C stays active for GD-6's stuck-lease injection. The query `?ep=<name>` keeps each endpoint's URL unique in its
project and names the endpoint in the receiver's ledger; the receiver routes on the path only.

The acceptance check of [deploy/staging-receiver/README.md](../../deploy/staging-receiver/README.md#acceptance-check-criterion-13-of-remediation-step-r83)
(R8.3 criterion 13), with the signature verified independently of the receiver:

```bash
event=$(curl -fsS -H @hdr-a -H 'Content-Type: application/json' -H "Idempotency-Key: gd-accept-$(date -u +%s)" \
  --data '{"eventType":"gd.load","data":{"acceptance":true}}' "$API/v1/events" | python3 -c 'import json,sys; print(json.load(sys.stdin)["eventId"])')
sleep 5
curl -fsS -H @hdr-a "$API/v1/events/$event/deliveries" | python3 -c 'import json,sys; d=json.load(sys.stdin)["deliveries"][0]; print(d["id"], d["status"]); open("acceptance-delivery","w").write(d["id"])'
curl -fsS -H @hdr-a "$API/v1/deliveries/$(cat acceptance-delivery)/attempts" | python3 -c 'import json,sys; a=json.load(sys.stdin)["attempts"]; print(len(a), [(x["outcome"], x.get("httpStatus")) for x in a])'
grep -c -F "\"webhook-id\":\"$(cat acceptance-delivery)\"" /srv/hookrelay-data/receiver-log/requests.jsonl
python3 - "$(cat acceptance-delivery)" "$PWD/secret-a1" <<'PY'
import base64, importlib.util, json, sys
spec = importlib.util.spec_from_file_location('vc', '/opt/hookrelay/scripts/verify-compose.py')
vc = importlib.util.module_from_spec(spec); spec.loader.exec_module(vc)
delivery, secret = sys.argv[1], open(sys.argv[2]).read().strip()
for line in open('/srv/hookrelay-data/receiver-log/requests.jsonl'):
    entry = json.loads(line)
    if entry['headers'].get('webhook-id') == delivery:
        body = base64.b64decode(entry['body_b64'])
        ok = vc.verify_webhook_signature(secret, entry['headers'], body, now=int(entry['headers']['webhook-timestamp']))
        print(entry['path'], 'signature', 'valid' if ok else 'INVALID')
PY
```

Expected: `<delivery id> DELIVERED`; `1 [('SUCCEEDED', 200)]`; `1` ledger line; `/hook/ok?ep=a1
signature valid`. (Field names follow [`docs/openapi.yaml`](../openapi.yaml); if a field differs in
the release, use the release's contract and record the difference.) The empty `JAVA_TOOL_OPTIONS`
of section 13 completes criterion 13; a `TLS_FAILURE` attempt fails it. Copy the delivery and
attempt JSON (no secret is in them) to the evidence file of the game day.

## 21. Host security, egress, resources and health

On the host as root (and after every later redeploy):

```bash
ss -lntup | grep -v -E '127\.0\.0\.(1|53|54)(%[a-z0-9]+)?:|\[::1\]|:68 ' | awk '{print $1, $5, $7}'
nft list table inet hookrelay_egress | grep -c counter
/opt/hookrelay/deploy/egress/load-egress-policy.sh --verify-loaded
/opt/hookrelay/deploy/bin/deploy.sh --check </dev/null
/opt/hookrelay/deploy/bin/host-state.py status
cat /run/hookrelay/state/hookrelay-host.prom | grep -E '^hookrelay_host_(unlocked|secret_storage_ok) '
docker inspect --format '{{.Name}} ro={{.HostConfig.ReadonlyRootfs}} caps={{.HostConfig.CapDrop}} user={{.Config.User}} restarts={{.RestartCount}}' $(compose ps -q)
compose ps --format 'table {{.Service}}\t{{.Status}}\t{{.Ports}}'
docker stats --no-stream --format 'table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}\t{{.MemPerc}}'
free -m; df -h / /srv/hookrelay-data
mgmt /actuator/health/readiness | head -n 1; mgmt /actuator/health/liveness | head -n 1
unattended-upgrade --dry-run 2>&1 | tail -n 2; apt-mark showhold
```

Expected: listening sockets only for SSH (22) and Caddy's `0.0.0.0:80`, `0.0.0.0:443` (TCP and UDP)
besides loopback (systemd-resolved's `127.0.0.53` and `127.0.0.54`) and the DHCP client's UDP 68; the counters present; `--verify-loaded` and `--check` pass; `host: unlocked`,
`hookrelay_host_unlocked 1`, `hookrelay_host_secret_storage_ok 1`; every container `ro=true`,
`caps=[ALL]` and a non-root user; only Caddy with ports; each container below its limit; at least
2 GiB `available` while idle; disks below 80 %; readiness and liveness `200`; the four Docker
packages held. From the workstation, the section 5 port check again (every line `closed`) and the CPU
credits of section 4.

## 22. Lock and deallocate

Lock the host before a deallocation that is not the end of the environment's life, so that no
rendered secret is in memory when the VM stops ([host-unlock.md, Rollback](../runbooks/host-unlock.md#rollback)).
The daily 19:00 UTC auto-shutdown does not lock first: section 4 says when to lock before it and what
it skips when it fires on an unlocked host.
On the host as root:

```bash
docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop
rm -rf /run/hookrelay/secrets /run/hookrelay/drill-secrets /run/hookrelay/gameday
find /run/hookrelay -maxdepth 1 \( -name '.unlock.*' -o -name '.render-secrets.*' -o -name '.restore.*' -o -name '.drill.*' \) -exec rm -rf -- {} +
/opt/hookrelay/deploy/bin/host-state.py lock
```

On the receiver as root: `rm -rf /run/hr-gameday` (or keep it until the evidence is
analysed; it is tmpfs and gone at the deallocation anyway), then the receiver project may keep
running until the deallocation. From the workstation:

```bash
for vm in hr-staging hr-staging-receiver; do az vm deallocate --resource-group "$HR_RG" --name "$vm"; done
for vm in hr-staging hr-staging-receiver; do
  az vm get-instance-view --resource-group "$HR_RG" --name "$vm" \
    --query "instanceView.statuses[?starts_with(code, 'PowerState/')].displayStatus" --output tsv
done
az vm auto-shutdown --resource-group "$HR_RG" --name hr-staging --time 1900 --email <operator mailbox>
az vm auto-shutdown --resource-group "$HR_RG" --name hr-staging-receiver --time 1900 --email <operator mailbox>
```

Expected: `VM deallocated` twice (`VM stopped` means it is still billed: deallocate again). Never
deallocate with `--hibernate true`: hibernation writes memory, and with it the rendered secrets, to
the OS disk. Record the session in the [deployment log](deployment-log.md) with the commands run
and their results, sanitized as that log's header says.
