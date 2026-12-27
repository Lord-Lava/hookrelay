# Backups and restore drill

Remediation step R8.5 (audit section H, "no backup, restore or point-in-time procedure"; AGENTS.md
section 13). This page is the contract for backing up and restoring HookRelay's PostgreSQL. The
step-by-step incident runbook is [restore-from-backup.md](../runbooks/restore-from-backup.md)
(completed by step R8.6); the secret handling is [secrets.md](../secrets.md).

## What is protected

PostgreSQL is the source of truth: events and outbox rows with customer payloads, fan-out bodies, the
delivery state and attempt history, and the endpoints' AES-GCM encrypted signing secrets. RabbitMQ holds
only transient notifications; the application redeclares its topology at start-up. **The signing master
key is not in the database**: a restored database cannot sign or decrypt anything without the key and
the retired keys of its era (escrow in [secrets.md](../secrets.md), ADR-025 and ADR-010).

**Keycloak's database** (step A.1 of [AUTH_PLAN.md](../AUTH_PLAN.md), ADR-028) lives in the same
cluster: database `keycloak`, owned by role `keycloak`, holds the dashboard users, their credential
hashes, sessions and the realm's signing keys. pgBackRest backs it up with the cluster (a
point-in-time restore restores both databases together); `pg-dump.sh` writes
`keycloak-<UTC>.dump(.age)` next to the application dump whenever the database exists, with the same
encryption, and lists it in the same `hookrelay-<UTC>.sha256`. A dump of it is as sensitive as the
application dump: with it, an attacker can attempt offline guessing of user passwords and can sign
tokens with the realm's keys. The realm's configuration is also code (`deploy/keycloak/realm/`), but
users and keys exist only in the database. Restoring it alone is in
[keycloak-outage.md](../runbooks/keycloak-outage.md#actions).

**The two logical dumps are two snapshots.** `pg-dump.sh` dumps `hookrelay` and then `keycloak`
with two separate `pg_dump` runs. Each dump is consistent in itself, but the `keycloak` snapshot is
taken after the `hookrelay` dump has finished, so a sign-up, an email change or an account deletion
(step A.7 deletes the Keycloak user, then anonymises the `users` row) in between is in one dump and
not in the other. Restoring a pair of different `<UTC>` stamps, or `keycloak` alone, widens the gap:
it can bring back a Keycloak account that an account deletion had removed. When both databases
must agree, restore from the repository (point in time or latest): pgBackRest restores the whole
cluster, both databases at one point. After a restore from dumps, restore both files of the same
stamp and run the [identity reconciliation](#identity-reconciliation-after-a-logical-restore).

## Tooling

| Layer | Tool | Why |
|---|---|---|
| Physical backups and WAL archiving (point in time) | pgBackRest 2.60.1 inside the database container (`deploy/postgres/Dockerfile`) | `archive_command` must run next to PostgreSQL; verification, retention expiry, parallelism, encryption and PITR are tested features, not bespoke scripts on the recovery path |
| Logical second copy | `pg_dump -Fc` (`scripts/backup/pg-dump.sh`), encrypted with age | independent of PostgreSQL's binary layout, restores into any 18.x, and it is the artefact the nightly drill exercises |
| Repository | Azure Blob Storage, container `hookrelay-backups` (pgBackRest `repo1-type=azure`; the dumps under `logical/`) | off host; created in [deploy/azure/README.md](../../deploy/azure/README.md) step 10 |
| CI and local drills | the same image with a `posix` repository (no TLS; the Azure TLS path is covered by `scripts/verify-postgres-image.py`) | `scripts/backup/drill-ci.sh` |

The repository is always encrypted (`repo1-cipher-type=aes-256-cbc`); the image refuses to start with
archiving on and no passphrase. Dumps are age-encrypted before they leave the host; `pg-dump.sh`
refuses `--upload` without `--recipient` and writes no unencrypted dump without
`--plaintext-local-only` (tests: `scripts/test_pg_dump_script.py`).

Fallback that was not chosen: `archive_command` copy, weekly `pg_basebackup` and rclone (no new
dependency, but verification, retention and encryption become untested scripts).

### TLS to Azure Blob Storage: the CA bundle (v0.1.1)

pgBackRest always verifies the TLS certificate of Azure Blob Storage: `render-pgbackrest.sh` writes
`repo1-storage-verify-tls=y` and `repo1-storage-ca-file=/etc/ssl/certs/ca-certificates.crt`, the
Mozilla CA bundle of Debian's `ca-certificates` package, installed and pinned in
`deploy/postgres/Dockerfile` ([record](../dependency-review.md#ca-certificates-20250419deb13u1-added-in-v011)).
Without the setting pgBackRest uses OpenSSL's default locations (`SSL_CTX_set_default_verify_paths`
in pgBackRest 2.60.1, `src/common/io/tls/client.c`), which point at the same file; naming it keeps the
environment (`SSL_CERT_FILE`) out of the trust decision. Never set `repo1-storage-verify-tls=n` and
never add a private CA to make a failing connection work.

- **v0.1.0 had no CA bundle.** The official `postgres:18.7` base installs none, pgBackRest does not
  depend on one and the image was built with `--no-install-recommends`, so every `archive-push`,
  `check` and backup to Azure failed with
  `unable to verify certificate presented by '<account>.blob.core.windows.net:443 (...)': [20] unable to get local issuer certificate`.
  The CI and local drills use a `posix` repository, which has no TLS, so they did not notice.
- **The image refuses to start** with an Azure repository when the bundle is missing, empty,
  unreadable for uid 999 or not parseable by OpenSSL (`check-ca-bundle.sh`, called by
  `render-pgbackrest.sh`): with archiving on, every `archive-push` would fail and unarchived WAL
  would fill the volume. The build runs the same check before and after the clean-up and as the
  runtime user, and CI runs `scripts/verify-postgres-image.py` on the final image. Its offline checks
  gate every run: the committed Azure Blob Storage chain verifies against the bundle at a fixed time,
  and pgBackRest refuses a self-signed server. Its live checks (`--live-tls`, optional) contact a
  public Azure Blob Storage account; pgBackRest getting an HTTP answer proves a verified handshake.
  When Azure cannot be reached or does not answer in time they print `[SKIP]` and the run still
  passes, so a green CI run alone does not prove a live handshake: look for `[PASS]
  live-tls-openssl` and `[PASS] live-tls-pgbackrest` in the log of the step "Verify the PostgreSQL
  image's CA bundle and pgBackRest TLS verification" (job `image-topology` of `verify.yml`). On the host,
  `pgbackrest.sh check` is the proof.
- **The fixture** `scripts/fixtures/azure-blob-storage/` holds public certificates only, as presented
  by `azureopendatastorage.blob.core.windows.net` on 2026-12-06: the leaf `*.blob.core.windows.net`
  (SHA-256 `9DD8F9AF…C9F4AAF0`, valid to 2027-02-14), `Microsoft TLS G2 RSA CA OCSP 02`
  (`EA7A2525…A71F3D08`) and `Microsoft TLS RSA Root G2` cross-signed by `DigiCert Global Root G2`
  (`DDCD1E8A…5732BDC2`). The two CA certificates are byte-identical to Microsoft's AIA downloads
  (`http://www.microsoft.com/pkiops/certs/Microsoft%20TLS%20G2%20RSA%20CA%20OCSP%2002.crt` and
  `.../Microsoft%20TLS%20RSA%20Root%20G2%20-%20xsign.crt`). The verification uses `-attime 1796083200`
  (2026-12-01), so it does not expire; the full fingerprints are pinned in the script. When Azure
  moves to another root, replace the fixture from a live handshake and re-pin it.

Verify TLS from the running container on the host, as root (`<account>` is
`HOOKRELAY_BACKUP_AZURE_ACCOUNT`):

```shell
compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
compose exec -T postgres check-ca-bundle.sh
compose exec -T postgres openssl s_client -brief -connect <account>.blob.core.windows.net:443 \
  -servername <account>.blob.core.windows.net -verify_hostname <account>.blob.core.windows.net \
  -verify_return_error -CAfile /etc/ssl/certs/ca-certificates.crt </dev/null   # Verification: OK
/opt/hookrelay/scripts/backup/pgbackrest.sh check
```

`[20] unable to get local issuer certificate` from pgBackRest means the image has no usable bundle
(v0.1.0: upgrade the image) or something between the host and Azure re-signs TLS (the beta topology
has no proxy: check the host's egress for one). `[19]`/`[21]` and `hostname mismatch` point the same
way. After a period of failed archiving, clear the backlog before trusting the RPO again
([After a period of failed archiving](#after-a-period-of-failed-archiving-for-example-v010-on-azure)).

### Alpine to Debian: never reuse a volume

The image is Debian (glibc), not the earlier `postgres:18.7-alpine` (musl): Debian packages pgBackRest.
The two C libraries order text differently, so an Alpine data directory started under the Debian image
can have silently wrong text indexes. **A database that already lives on an Alpine volume moves by
dump and restore, never by reusing the volume**: `pg_dump -Fc` on the old container, a new volume and
the new image, `pg_restore --no-owner --no-acl --role=hookrelay`, then the verification below. Do this
before any customer data exists on the beta host; local development (`docker-compose.yml`) stays on
Alpine and is unaffected.

## Schedules (private beta host)

| What | When (UTC) | Command (from the repository on the host, `HOOKRELAY_COMPOSE` as default) |
|---|---|---|
| WAL archiving | continuous; `archive_timeout=60s` bounds an idle gap | `archive_command` of the image |
| Full backup (`backup-full`) | weekly, Sunday 01:30 | `scripts/backup/pgbackrest.sh backup full` |
| Differential backup (`backup-diff`) | daily except Sunday, 01:30 | `scripts/backup/pgbackrest.sh backup diff` |
| Repository verification (`backup-verify`) | weekly, Sunday 03:30 | `scripts/backup/pgbackrest.sh verify` (also `check` after every deployment) |
| Encrypted logical dump (`logical-dump`) | nightly 02:15 | `scripts/backup/pg-dump.sh --recipient $HOOKRELAY_DUMP_RECIPIENT --upload --out-dir /var/backups/hookrelay` |
| RabbitMQ definitions, informational (`rabbitmq-export`) | nightly 02:45 | `scripts/backup/rabbitmq-export-definitions.sh --out-dir /var/backups/hookrelay` |
| Restore drill on the host | monthly (first run: step R9.2) | `scripts/backup/restore-drill.sh --pitr ...` below |
| Real restore | on an incident only ([restore-from-backup.md](../runbooks/restore-from-backup.md)); rehearsed destructively on staging (R9.2, GD-4) | `scripts/backup/restore-host.sh` below |
| Restore drill in CI | nightly (`.github/workflows/nightly.yml`, job `restore-drill`) | `scripts/backup/drill-ci.sh` |

The schedule is code (remediation step R8.4b): `deploy/systemd` holds one timer per job (the
names in brackets above, `OnCalendar` in UTC, `Persistent=true`) and one service template,
`hookrelay-job@.service`, which first refuses while the host is locked (`ExecStartPre=
deploy/bin/host-state.py require-unlocked %i`) and then runs `deploy/bin/host-state.py run
--if-overdue %i`: the job runs only if it is still overdue once it holds the job lock, which is what
stops a second run of the same job (an extra run by hand: `host-state.py run <job>`). `host-state.py` holds the
same table, and `scripts/test_host_state.py` compares the two. The job runs the script of the table
from the release checkout with only `PATH`, `HOME`, `LANG`, `HOOKRELAY_SECRETS_DIR`,
`HOOKRELAY_BACKUP_AZURE_ACCOUNT` (the dump upload) and `HOOKRELAY_JOB_DEADLINE` in its environment, and records its success in
`/var/lib/hookrelay/jobs/<job>.last-success`. Its settings come from the environment file of this
boot's deployment: `deploy.sh` passes its file (`HOOKRELAY_ENV_FILE`, default `deploy/.env.prod`)
to `host-state.py mark-unlocked`, which records it in `/run/hookrelay/state`; a job reads that file
(it must be root-owned and not writable by group or others), and `lock` or a reboot forgets it. `rabbitmq-export-definitions.sh` and `pg-dump.sh`
delete their files after `--keep-days`, default 7. Installation: [deploy/README.md](../../deploy/README.md#provisioning-order), step 9.

**Locked host.** The secrets live in tmpfs (ADR-025), so after every boot the host is locked until
the operator unlocks it ([host-unlock.md](../runbooks/host-unlock.md)). While it is locked the
precondition of `hookrelay-job@.service` (`host-state.py require-unlocked <job>`) refuses every job:
the unit fails, the journal names the reason, and `hookrelay_host_task_refusals_total` counts it.
`Persistent=true` triggers a run that was missed while the VM was off at the next boot, but it
records the trigger, not the result: the catch-up is refused (the host is locked at boot) and is then
lost to systemd (verified with systemd 255). The unlock therefore runs, after a successful
`deploy.sh`, every job that is **overdue**: its last success (a differential backup also counts a
later full backup) is older than its most recent scheduled time. It starts each through its unit,
one after another and waiting for each (`host-state.py run-overdue`: `systemctl start
hookrelay-job@<job>.service`), so the jobs are journaled and a dropped SSH session does not stop the
one in progress. The unit runs `host-state.py run --if-overdue <job>`, which decides under the job
lock: a start that waited for another run of the same job (its timer's) and finds it succeeded
does nothing, and a timer's start at the scheduled time is always overdue. Each overdue job runs
once; a second unlock the same day runs nothing.

**Job lock and deadlines.** The jobs share one lock, so on a Sunday the verification can wait for the
full backup, the dump and the export. A job's own budget (6 hours for a full backup or verify, 3 for
a differential backup or the dump, 15 minutes for the export) counts from the moment it holds the
lock and ends at its deadline (`HOOKRELAY_JOB_DEADLINE`). The job scripts run their command inside
the container under `timeout -k 60` to that deadline (`scripts/backup/deadline.sh`), because killing
the `docker compose exec` client on the host leaves the process in the container running (a
pgBackRest backup would keep its stanza lock); 90 seconds after the deadline `host-state.py` stops
the job's whole process group (TERM, KILL 30 seconds later). The wait for the lock is bounded by
those limits of all the other jobs plus 15 minutes; a job whose wait runs out fails without starting
(no success record: it runs at its next timer or unlock). The unit's `TimeoutStartSec=19h` covers
the longest wait plus run (18 h 40 min), so systemd never stops a job inside its own budget.

**Auto-shutdown and the RPO (APPROVED 2026-12-08).** Keep the daily 19:00
UTC auto-shutdown of the beta VM ([deploy/azure/README.md](../../deploy/azure/README.md#7-auto-shutdown-and-budget)
step 7), and let each day's first unlock run that day's backups. With it:

- WAL archiving is continuous while the host runs (`archive_timeout=60s`), so a point-in-time or
  latest restore from pgBackRest loses at most the archive delay, as before: RPO <= 15 minutes for
  what the host accepted. Nothing is accepted while the host is off or locked, so nothing is at risk
  then; the last minute before a shutdown is archived after the next start.
- The base backup (differential, Sunday's full), the logical dump and the RabbitMQ export run at the
  first unlock of each day instead of 01:30–02:45 UTC, while traffic flows (pgBackRest backs up
  online); verification at the first unlock on or after Sunday 03:30. A day on which the host is not
  started has no backups, and no data to back up either.
- A restore from the logical dump alone (the independent second copy) loses everything since the
  last unlock that ran it: up to one day of the host's running time.
- Every evening is an outage until the next unlock, and `HookRelayHostLocked` would page every
  morning start that is not unlocked within 15 minutes.

The alternative, not chosen, is `az vm auto-shutdown ... --off`: the timers run at their scheduled times (outside
traffic hours), only unplanned reboots lock the host, and the jobs they miss run at that unlock.
`pgbackrest` uploads require `postgres` to reach Azure Blob Storage over the isolated `backup`
network (`hr-backup`, TCP 443; optionally pinned via `HOOKRELAY_BACKUP_EGRESS_V4` in
`/etc/hookrelay/egress.conf`). A failing job must page the operator once alerting runs on the host
([observability.md, Host lock state](../observability.md#host-lock-state): today only the scheduled
beta host check pages, and it does not see a failed job); a
failed nightly drill is a release blocker for the beta host until explained, because it means
restores cannot be trusted.

### First setup on the host

1. Storage and credentials: [deploy/azure/README.md](../../deploy/azure/README.md) step 10 (container,
   stored access policy, service SAS). Put `pgbackrest-repo1-azure-key` and a new
   `pgbackrest-repo1-cipher-pass` (`openssl rand -base64 48`) into the secret store (both files are
   required since compose mounts them).
2. `deploy/.env.prod`: `HOOKRELAY_POSTGRES_IMAGE` (release asset `postgres-image-digest.txt`),
   `HOOKRELAY_BACKUP_AZURE_ACCOUNT` and `HOOKRELAY_DUMP_RECIPIENT`, the recipient of a classic
   X25519 dump key created off the host, where it is kept (step 5):
   `(umask 077 && age-keygen -pq=false -o hr-beta-dumps.age.key)`, then `age-keygen -y hr-beta-dumps.age.key`,
   which must print a recipient that starts with `age1` and not with `age1pq1`. The host's age
   1.1.1 cannot encrypt to the post-quantum default of age-keygen 1.4.0 and later, and `deploy.sh`
   refuses it; leave out `-pq=false` on age-keygen older than 1.3.0, which has no such flag
   ([secrets.md, Key type](../secrets.md#the-secret-store-sops-with-age-private-beta)). `HOOKRELAY_PGBACKREST_REPO_PATH`
   stays empty (the repository `/hookrelay`) unless a passphrase rotation chose a new path. Then unlock, which renders and
   deploys ([secrets.md, Rendering](../secrets.md#the-secret-store-sops-with-age-private-beta)):
   - a new host, before the stanza and the job units exist: `unlock.sh --defer-overdue` (starts no
     job; a plain unlock would start every job, none having a success record, and end with exit 3);
   - a locked host (after a boot, the stack stopped): the plain `unlock.sh`, which starts every
     container with the new files. `--recreate-postgres` starts only PostgreSQL (`--no-deps`) and then
     needs RabbitMQ and the backend, so it fails on a stopped stack;
   - a running, unlocked host whose backup secrets changed: `unlock.sh --recreate-postgres`.
3. Once, after the first start of a new data directory: `scripts/backup/pgbackrest.sh stanza-create`,
   then `check`. WAL archiving fails (and is retried) until the stanza exists; do not run customer
   traffic before `check` succeeds. A certificate error (`[20] unable to get local issuer
   certificate`) is [the CA bundle](#tls-to-azure-blob-storage-the-ca-bundle-v011).
4. Install the schedules (`deploy/systemd`, [deploy/README.md](../../deploy/README.md#provisioning-order)
   step 9), then run the jobs the first unlock deferred, through their units, so that each success is
   recorded: `deploy/bin/host-state.py run-overdue` (the first full backup, the dump, the export and
   the verification; exit 0 when all succeeded). Later unlocks run the overdue jobs themselves. Keep
   `RETENTION_ENABLED=false` until the first full backup and the first host drill have succeeded.
5. Store the age **private** key of the dumps off the host (escrow, separate from the signing master
   key, from the pgBackRest passphrase and from the host's unlock identity: a backup and the means to
   open it must not sit in one place). For a restore on the host it goes into tmpfs only
   (`/run/hookrelay/restore`, [keycloak-outage.md](../runbooks/keycloak-outage.md#actions)).

### After a period of failed archiving (for example v0.1.0 on Azure)

PostgreSQL keeps every WAL segment that `archive_command` has not archived in `pg_wal` (16 MiB each,
never recycled), so the data volume grows and the RPO does not hold. With `archive_timeout=60s` a
server that writes any WAL each minute switches segments every minute. Before and after the fix,
as root:

```shell
compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
df -h /srv/hookrelay-data /                 # data disk (Docker data root, volumes) and OS disk (containerd's image store); past 80 %: docs/runbooks/disk-full.md first
compose exec -T postgres psql -U postgres -d hookrelay -c \
  "SELECT archived_count, last_archived_wal, last_archived_time, failed_count, last_failed_wal, last_failed_time FROM pg_stat_archiver"
compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT count(*) FROM pg_ls_archive_statusdir() WHERE name LIKE '%.ready'"   # segments waiting
compose exec -T postgres psql -U postgres -d hookrelay -At -c \
  "SELECT count(*), pg_size_pretty(sum(size)) FROM pg_ls_waldir()"           # pg_wal size
```

Then `/opt/hookrelay/scripts/backup/pgbackrest.sh stanza-create` (it never succeeded while TLS
failed; archiving cannot succeed without the stanza). The backlog is archived when the `.ready` count
is 0 and `last_archived_time` is set, and either `last_failed_time` is NULL or `last_archived_time` is
later than it. The `.ready` count is what counts. `pg_stat_archiver` is cumulative only until it is
reset: PostgreSQL 18 discards all statistics when it starts after an unclean shutdown (an
immediate shutdown, a crash, a stop that outlived `stop_grace_period`), and
`pg_stat_reset_shared('archiver')` resets it on purpose; after a reset `failed_count` is 0 and
`last_failed_time` NULL even though archiving failed before. Then run `check` and the first
`backup full`. `check` waits up to 60 s for the segment it switches to, so it can time out
while a long backlog is still being archived: run it again once the backlog is gone. Never delete
files in `pg_wal` by hand.

## Memory and checkpoint settings

Since v0.4.3 `deploy/compose.prod.yml` sets three of PostgreSQL's parameters (accepted by the maintainer
on 2026-12-27, decision 530; the reasons and the arithmetic are in the
[ADR-024 amendment](../architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)):

| Setting | Until v0.4.2 (PostgreSQL's own value) | Since v0.4.3 |
|---|---|---|
| `shared_buffers` | 128 MB | 256 MB |
| `checkpoint_timeout` | 5 min | 15 min |
| `max_wal_size` | 1 GB | 4 GB |

They should lower the writes of data pages on the data disk. That is an estimate until a trial on
staging has measured it. What an operator notices:

- **The RPO is unchanged.** `archive_timeout=60s` bounds archiving, not the checkpoints, and a commit is
  as durable as before.
- **Recovery after a crash takes longer** (a killed container, a VM that lost power): PostgreSQL replays
  up to 4 GB of WAL instead of 1 GB and refuses connections until it is done. Minutes are possible; it
  was not measured. The log shows the progress every 10 seconds (`redo in progress, elapsed time: ...`).
  Leave it alone: a restart begins again. The container is `starting`, not `unhealthy`, for the first
  300 seconds. If `deploy.sh` or the unlock gives up after its 300 seconds, wait for `healthy` and run it
  again.
- **A clean stop may take up to about a minute more**, because the last checkpoint can write 256 MB.
  Docker waits 120 seconds. At a shutdown of the host this holds only once the Docker drop-in of v0.4.3
  is installed (`TimeoutStopSec=150`, [deploy/README.md, Upgrades](../../deploy/README.md#upgrades));
  before, systemd ends Docker after 90 seconds by default. If the server is killed all the same, the next
  start is a crash recovery, and no committed data is lost.
- **`pg_wal` may hold about 4 GB** on the data disk without anything being wrong. More than that is a
  failing `archive_command` ([above](#after-a-period-of-failed-archiving-for-example-v010-on-azure)).
- **A restore needs 5 GiB of room** beyond the backup's size plus 10 %. The rest of the restore is
  unchanged: its recovery server uses PostgreSQL's own values, which is allowed, because none of the
  three has to match the old primary's.

To go back, remove the three settings from `compose.prod.yml` and `compose.smoke.yml` (and the rule
`postgres-settings`) in a reviewed change and deploy: PostgreSQL restarts once, and nothing is converted.

## Targets per environment

| Environment | Mechanism | RPO | RTO | Drill |
|---|---|---|---|---|
| Local development | nothing required (`pg-dump.sh --plaintext-local-only` works against `docker-compose.yml`) | none | none | none |
| Internal test (CI) | JUnit dump/restore on every PR (`BackupRestoreDrillIntegrationTest`) plus the nightly `drill-ci.sh` with a posix repository | n/a | CI limit 600 s, measured in `drill-report.json` | every PR; nightly |
| Private beta (one Azure VM) | pgBackRest to Azure Blob (weekly full, daily differential, continuous WAL, weekly `verify`) plus the nightly encrypted dump; with the daily auto-shutdown (APPROVED 2026-12-08) the base backups and dumps run at each day's first unlock ([Schedules](#schedules-private-beta-host)) | <= 15 min (the archive delay bound, `archive_timeout` 60 s, plus the upload time of a segment), for what the host accepted while it ran | <= 2 h, plus the unlock | monthly on the host (first: R9.2) |
| Paid production | managed PostgreSQL automated backups with PITR, plus logical dumps to a second account or provider | <= 5 min | <= 1 h | quarterly, from a provider snapshot, `restore-drill.sh --app-check` |
| Business-critical | cross-region streaming replica, object-lock (immutable) backups | <= 1 min | <= 15 min | semi-annual full DR exercise |

The beta RPO assumes the Azure storage firewall admits the VM (a blocked archive stops the RPO from
holding; `pgbackrest check` and an alert on `pg_stat_archiver.failed_count` catch it). The measured
RTO of the CI drill covers container start, restore, WAL replay, verification and application readiness
on a small data set; the host drill measures the real number including the download.

## Retention and encryption rules

- **Retention rule:** backup retention never exceeds the published data retention of the payload tables
  ([configuration](../configuration.md), `hookrelay.retention.event-retention`, default 30 days, R5.2).
  pgBackRest uses `repo1-retention-full-type=time` with `repo1-retention-full=21`: it keeps the
  newest full backup that is at least 21 days old, so with weekly fulls the oldest full (and its WAL
  and differentials) is under 28 days old. Differentials: `repo1-retention-diff=7` keeps the last 7
  (a count, not days). Logical dumps: 7 days on the host (`pg-dump.sh --keep-days`), 21 days in the
  container (the lifecycle rule on the `logical/` prefix, step 10 of the Azure guide). Blob soft delete
  keeps every deleted file 7 more days. **Maximum backup lifetime: 35 days** after a backup is taken
  (under 28 days of retention plus 7 days of soft delete); every other rule here derives from this
  number. Raising `event-retention` or the audit ages does not raise these; lowering
  `event-retention` below 28 days requires lowering them too. Residual: an event purged from the
  database at day 30 can still sit in a backup for up to 35 more days; the public statement of the
  retention promise must say that backups expire within 35 days after the data is purged.
- **While the backup jobs run.** The 35 days hold while the weekly full backup runs. pgBackRest
  expires only after a successful backup (`expire-auto`), and with time-based retention it removes
  a full backup only once a newer one is at least 21 days old (pgBackRest configuration reference,
  `repo-retention-full-type`). A full backup therefore lives for the days until the next full plus
  21, plus 7 days of soft delete: 35 with weekly fulls, and one more for every day a locked or
  switched-off host postpones the next full (the unlock runs it as overdue). A switched-off VM had
  the same gap before the tmpfs secrets. While locked or off the host accepts nothing and the
  retention job does not run either, so the database too keeps rows past `event-retention` until the
  unlock, and the residual above grows by that time. The logical dumps in the container are
  unaffected (the lifecycle rule runs without the host); the host's own dumps wait for the next
  dump job.
- **After a host was locked or off for more than about 3 weeks** (with the daily
  shutdown, a host not started for that long), restore the bound manually once it is unlocked and
  the overdue full backup has succeeded (`host-state.py status`): list the backups, then expire each
  backup set whose full backup is older than 28 days by its label, as root on the host:

  ```shell
  compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
  /opt/hookrelay/scripts/backup/pgbackrest.sh info
  # DANGEROUS: deletes backups; the label is an example (the oldest full of `info`)
  compose exec -T postgres pgbackrest --stanza=hookrelay expire --set=20261101-013000F
  ```

  pgBackRest removes that set with its differentials and the WAL no remaining backup needs, and
  always keeps at least one full backup; a point-in-time restore to before the oldest remaining full
  is no longer possible. Record it in the deployment log. There is no expiry while the host stays
  locked: pgBackRest would keep the newest full backup anyway, its configuration (the cipher
  passphrase, the read-write SAS) exists only on an unlocked host, and an Azure lifecycle rule on
  pgBackRest's prefixes would delete files by age behind its manifests (`backup.info`,
  `archive.info`), the newest full backup and the WAL a restore needs included, so none is set.
- **Encryption:** repository AES-256-CBC (pgBackRest) with the passphrase `pgbackrest-repo1-cipher-pass`;
  dumps age-encrypted to a recipient public key; Azure encrypts at rest and the SAS is HTTPS-only.
  Neither the passphrase nor the age key is in the repository or the image. Drill reports hold counts
  only, never payloads.
- **Credential scope:** one service SAS of the backup container (read, write, delete, list; pgBackRest
  needs delete to expire its backups), bound to a stored access policy that expires within 90 days.
  Restore drills must not use it: give `--secrets-dir` a drill-only directory with a second token from
  a stored access policy that allows read and list only and expires within a day (Azure guide step 10,
  "Restore drills use their own, read-only credential"). On the host that directory lives in tmpfs
  like every rendered secret (`/run/hookrelay/drill-secrets`, ADR-025) and is deleted after the drill.
  Rotation and compromise: [secrets.md](../secrets.md), compromise case 8. A new cipher passphrase
  starts a new repository at a new path, `HOOKRELAY_PGBACKREST_REPO_PATH` of `deploy/.env.prod`
  (empty: `/hookrelay`, which pgBackRest renders as `repo1-path`), in the same container: stanza,
  full backup, verification and a passing drill of the new repository first, then the old
  repository's blobs and its escrowed passphrase are deleted
  ([secrets.md, Rotating the backup cipher passphrase](../secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository)). pgBackRest does not expire a
  repository the host no longer writes to, so the old one must be deleted before its oldest full
  backup is 28 days old, or the 35 days above do not hold.

## Restore semantics

After a restore to time T:

- Events accepted after T are lost; clients re-submit, and idempotency keys make that safe.
- Deliveries completed after T reappear as due and are sent again: **duplicate webhooks** are expected
  (at-least-once, guarantees G1 and G2); receivers dedupe by `webhook-id`
  ([receiving-webhooks.md](../receiving-webhooks.md)).
- Outbox rows that were `PENDING` or `IN_FLIGHT` at T are published again; fan-out is idempotent
  (`event_fanouts`), so a notification that is both still queued and re-published fans out once.
- Deliveries that were `IN_PROGRESS` at T keep their lease columns; they are recovered by lease expiry
  (set-based `recoverExpiredLeases`, R3.3, reason `LEASE_EXPIRED`) once the application runs.
  `verify-restore.sql` reports their number; it is information, not an error.
- Email messages (`email_messages`, [EMAIL_PLAN.md](../EMAIL_PLAN.md) Section 7.4) that were waiting
  at T are sent after the restore, together with those sent after T: a duplicate **mail** is possible,
  because the provider recognises a repeated idempotency key for 24 hours only. Their stored content
  is encrypted under the master key of its era, so the retired-key rule below applies to it too. Mail
  whose deadline (23 hours after it was first due) has passed fails `EXPIRED` instead of being sent.
- RabbitMQ contents are not restored. If the broker volume is lost too, re-publish the `PUBLISHED`
  outbox rows that have no fan-out marker (the SQL is in
  [restore-from-backup.md](../runbooks/restore-from-backup.md) step 4, completed by R8.6).
- The restored database is useless for delivery without the signing master key of its era
  (`hookrelay.signing.encryption-key` and the retired keys of the key ring). A retired key must outlive
  every backup that holds ciphertext under it: keep it in escrow for the maximum backup lifetime plus a
  10-day margin, **45 days after the last rotation**
  ([signing-master-key-rotation.md](../runbooks/signing-master-key-rotation.md)).

### Post-restore checklist

1. `flyway_schema_history` max version equals the migrations of the deployed image (the drill's
   `flyway_version`; the application's start-up validation enforces it).
2. Start the backend; `/actuator/health/readiness` returns 200.
3. `recoverExpiredLeases` activity in the logs or metrics; the number of `IN_PROGRESS` deliveries falls
   to zero within the lease time.
4. Send a smoke event and watch it delivered.
5. With archiving on, run `pgbackrest check` and take a new full backup before customer traffic (a
   restore starts a new timeline; `restore-host.sh` does both, see "Real restore on the host").
6. Tell affected customers about the RPO window (events after T) and the possible duplicates.

## The drill

`scripts/backup/restore-drill.sh` starts a fresh container of the same image on the network
`hookrelay-restore` (bridge `hr-restore`, `172.35.0.0/24`, as the real restore below) and a new volume,
restores, compares and tears everything down; the restored server runs with archiving off so it can
never write into the real repository. Contract (`drill-report.json`, counts only):
`status` PASS only if `manifest.sql` counts equal the expected manifest (`compare-manifest.py`), the
Flyway installed rank and version match, no migration failed, the server is out of recovery and (with
`--app-check <backend image>`) the application, started with the `prod` profile with fan-out, the
dispatcher and the console off against the restored database, answers readiness 200 (this proves Flyway
validate-on-migrate accepts the restored schema); `rto_seconds` is the time from the start of the
drill to the end of those checks, and `--max-rto` makes a slower drill fail. With
`--keycloak-dump keycloak-<UTC>.dump(.age)` (dump drills) the Keycloak dump is restored into the
fresh server's database `keycloak` as role `keycloak`, and `--expect-keycloak-realm` fails the drill
unless realm `hookrelay` is present after the restore (`keycloak_realm_rows` = 1 in the report; a
PITR drill restores database `keycloak` with the cluster).

**Check the free space first.** `restore-drill.sh` does not: unlike `restore-host.sh` it starts whatever
the room. On a host, `df -h /srv/hookrelay-data` must show at least the backup's size (`database size` in
`scripts/backup/pgbackrest.sh info`) plus 10 % and 5 GiB, because the drill's volume lies on the disk of
the running database, and a full disk stops it ([disk-full.md](../runbooks/disk-full.md)).

```shell
# dump drill (the dump must be decrypted; an .age file is decrypted with --identity)
scripts/backup/restore-drill.sh --image "$HOOKRELAY_POSTGRES_IMAGE" --dump hookrelay-<UTC>.dump \
  --lower hookrelay-<UTC>.manifest.json --upper hookrelay-<UTC>.manifest-after.json \
  --app-check "$HOOKRELAY_IMAGE" --report drill-report.json --max-rto 7200

# point-in-time drill on the host (reads the Azure repository the host writes to: account and path come
# from deploy/.env.prod, and an empty path is /hookrelay, as for postgres in compose.prod.yml;
# --secrets-dir is a drill-only directory with the read-and-list token, never $HOOKRELAY_SECRETS_DIR,
# see "Credential scope")
export HOOKRELAY_PGBACKREST_REPO_TYPE=azure
export HOOKRELAY_PGBACKREST_AZURE_ACCOUNT=$(sed -n 's/^HOOKRELAY_BACKUP_AZURE_ACCOUNT=//p' /opt/hookrelay/deploy/.env.prod)
export HOOKRELAY_PGBACKREST_REPO_PATH=$(sed -n 's/^HOOKRELAY_PGBACKREST_REPO_PATH=//p' /opt/hookrelay/deploy/.env.prod)
scripts/backup/restore-drill.sh --image "$HOOKRELAY_POSTGRES_IMAGE" --pitr "2026-12-04 10:15:00+00" \
  --secrets-dir "$HOOKRELAY_DRILL_SECRETS_DIR" --lower <manifest at the earlier state> --upper <manifest now> \
  --report drill-report.json --max-rto 7200

# latest drill: the newest backup plus every archived WAL segment (pgBackRest --type=default), with
# the same three settings. Capture expected.manifest.json on an idle host or with writers (`backend`)
# stopped so the archive does not advance during the drill:
compose() { docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml "$@"; }
compose exec -T postgres psql -U postgres -d hookrelay -At -c 'SELECT pg_switch_wal()'
/opt/hookrelay/scripts/backup/pgbackrest.sh check
compose exec -T postgres psql -U postgres -d hookrelay -At -f - < scripts/backup/manifest.sql > expected.manifest.json
scripts/backup/restore-drill.sh --image "$HOOKRELAY_POSTGRES_IMAGE" --latest \
  --secrets-dir "$HOOKRELAY_DRILL_SECRETS_DIR" --expected expected.manifest.json \
  --report drill-report.json --max-rto 7200
```

**Which repository drill.** `--pitr` needs a transaction that committed after its target: PostgreSQL
stops at the first commit past the target, and when the archive ends before one it fails with
"recovery ended before configured recovery target was reached". On an idle host (no write after the
last backup, as on the beta host before customers) or during maintenance with `backend` stopped, use
`--latest`: flush and verify WAL (`pg_switch_wal()` and `pgbackrest.sh check`) and dump
`expected.manifest.json` with `scripts/backup/manifest.sql` (`--expected expected.manifest.json`).
Because `--latest` replays the whole archive and promotes at its end, `--expected` assumes no
concurrent writes archive while the drill runs; once live traffic is running without stopping
`backend`, wait for a transaction to archive past a UTC timestamp and drill `--pitr` with
`--lower` and `--upper` from `manifest.sql`. The report's `recovery_target` is the timestamp, `latest`,
or null for a dump drill.

**Secrets.** A repository drill (`--pitr`, `--latest`) restores the cluster with its own roles and
passwords, so its drill-only `--secrets-dir` needs only `pgbackrest-repo1-cipher-pass` and
`pgbackrest-repo1-azure-key` (the read-and-list token), also for `--app-check`: the drill never
copies a password into its containers. For `--app-check` it sets a throwaway password on the
restored application role `hookrelay` as the superuser, the way `10-application-role.sh` does (psql
reads it from a mounted file, so it is on no command line, and the session turns statement logging
off first), and gives that password to the backend; the disposable cluster is deleted at the end. A
dump drill initialises a fresh server with the passwords `--secrets-dir` holds and generates
throwaway ones for the rest; it needs no repository file. The drill copies the files it mounts into
a 0700 directory `.drill.XXXXXXXX` next to `--secrets-dir`, on the host the tmpfs of the rendered
secrets (ADR-025), never into its work directory under `/tmp`, which is on disk on Ubuntu 24.04, and
removes them at the end. Follow-up: a dump drill still decrypts the dump into that work directory,
so the customer data of an `.age` dump lies on disk while the drill runs.

A dump taken while the system runs cannot equal a manifest taken before it, so `pg-dump.sh` writes the
manifest before and after the dump and the drill requires the restored counts to lie between them (a
quiet system makes the bounds equal). A PITR drill uses the manifest of the earlier state as the lower
bound and `--exact-tables` for the tables that must equal it. pgBackRest compares the target with a
backup's stop time in whole seconds, so a target must lie more than a second after the backup it is
meant to start from.

`scripts/backup/drill-ci.sh` is the end-to-end version on disposable containers: seed batch 1 through
`POST /v1/events`, full backup, `T1` from the database clock, seed batch 2, then the dump drill with
application readiness (expects both batches) and the PITR drill to `T1` (expects batch 1 only), then
stops the backend, archives the last WAL segment and runs the latest drill with application readiness
and a drill-only secrets directory holding only the cipher passphrase (expects exactly that final state,
and proves the throwaway application password); all three must report PASS with `rto_seconds` <= 600.
It then runs the real restore of [Real restore on the host](#real-restore-on-the-host) against its own
volume, to a restore point taken under load.
With `--keycloak-image <hookrelay-keycloak image>` (the nightly workflow passes it) a Keycloak of that
image imports the local realm into the cluster before batch 1, and every drill must restore realm
`hookrelay`. Locally on 2026-12-06 (UTC) all three drills passed with 40 events per batch: dump 80/80
events and deliveries with readiness 200, point in time 40/40, latest 80/80 with readiness 200, and
`keycloak_realm_rows` 1 in all three. The JUnit class `BackupRestoreDrillIntegrationTest` runs on
every PR: a seeded schema is dumped with `pg_dump -Fc` and restored with `pg_restore` into a second
fresh server; row counts of every table, the Flyway head, Flyway validation, the lease columns of an
`IN_PROGRESS` delivery and the schema scope of the dump are checked. Its e2e-tagged test
`givenBackupWithKeycloakDatabase_whenRestored_thenHookrelayRealmPresent` dumps the database of a
real Keycloak (`KeycloakTestContainer`) and restores it into a new database: realm `hookrelay`, its
key components and client `hookrelay-dashboard` are present.

## Real restore on the host

`scripts/backup/restore-host.sh` restores the deployment's own PostgreSQL from the pgBackRest
repository; [restore-from-backup.md](../runbooks/restore-from-backup.md) is the step-by-step
procedure around it. It is the same restore as the repository drill, then a switch of the
deployment onto the result. It never changes a volume that holds data: the restore goes into a new
volume, and the deployment's previous volume stays untouched as the rollback copy.

```shell
scripts/backup/restore-host.sh (--latest | --target-time '2026-12-12 10:15:00+00' | --target-name gd4-tb) \
  [--set 20261212-013000F] [--target-timeline 1|current|latest] \
  [--expected manifest.json | --lower l.json --upper u.json [--exact-tables a,b]] \
  [--confirm-host hr-beta] [--stop-services] [--no-start] [--start-with deploy|compose] \
  [--env-file deploy/.env.prod] [--secrets-dir /run/hookrelay/secrets] [--report restore-report.json] \
  [--recovery-timeout 7200] [--ready-timeout 600]
```

Exit status: `0` PASS, `1` FAIL (a step failed; a line says which volume holds what), `2` usage error,
`3` refused by a guard (nothing was stopped or changed).

- **The volume.** `deploy/compose.prod.yml` mounts PostgreSQL's data directory as the external
  volume that `HOOKRELAY_PG_VOLUME` of `deploy/.env.prod` names (Accepted (maintainer, 2026-12-12);
  existing hosts: [deploy/README.md, Mandatory upgrade](../../deploy/README.md#mandatory-upgrade-hookrelay_pg_volume)).
  Compose neither creates nor deletes that volume. The restore fills a new volume
  `<volume>-<UTC>` (a `-<UTC>` suffix of the current name is replaced, so names do not grow) and,
  once every check passed, rewrites the one line `HOOKRELAY_PG_VOLUME=` atomically: a temporary
  file in the same directory with the same owner and mode, `fsync`, `rename(2)`, `fsync` of the
  directory. The file names the previous complete volume or the new one, never neither. Nothing is
  copied, renamed or deleted; going back is setting the line back (the runbook's Rollback).
- **Targets.** `--latest` is pgBackRest's `--type=default`: the newest backup plus every archived WAL
  segment, promoted at the end of the archive. `--target-time` is `--type=time` with
  `--target-action=promote`; a time after the last commit in the archive does not promote
  (PostgreSQL stops with "recovery ended before configured recovery target was reached", and the
  script fails before it changes the deployment), so on an idle host use `--latest`.
  `--target-name` is `--type=name` with `--target-action=promote`, for a point made by
  `restore-point.sh` (below). `--set` chooses the backup to start from. Recovery follows
  `recovery_target_timeline=latest` (the PostgreSQL 12+ default): after an earlier restore it
  follows the newest timeline in the repository, so returning to a state on an older timeline
  needs `--target-timeline <n>`, and after going back to a previous volume every later restore
  needs `--target-timeline current` (the restored timelines are in the report's `timeline`, and
  the `0000000N.history` files of the repository list them all).
- **Guards** (exit `3`): `DOCKER_HOST` and `DOCKER_CONTEXT` are unset; for the deployment itself
  (no `HOOKRELAY_COMPOSE`, or the file `deploy/.env.prod`) the caller is root; the environment
  file is owned by the caller and not writable by group or others, its `HOOKRELAY_HOST_NAME`
  equals `uname -n`, it sets `HOOKRELAY_PG_VOLUME` exactly once, and Compose resolves the postgres
  volume as that external volume; the operator confirms the host name (`--confirm-host`, or the
  phrase `restore <host name>` typed at the prompt after the printed plan); with
  `FANOUT_ENABLED=true` it needs `--no-start`, because the outbox reconciliation of the runbook
  must come before the backend starts; Caddy, the dashboard, the backend and Keycloak are stopped,
  or `--stop-services` stops them in that order; no deployment, unlock or scheduled job runs (the
  deployment lock `/run/lock/hookrelay-deploy.lock` and the jobs lock
  `/run/hookrelay/state/jobs.lock` are held until the end; `deploy.sh` takes the first over); the
  backup secrets are rendered (an unlocked host, or `unlock.sh --render-only` after a boot) and,
  for the deployment, the work directory for their copies passes `check-secret-storage.py`; the
  network `hookrelay-restore` does not exist (one restore or drill at a time); the repository
  answers with at least one backup; and the file system of the new volume has room for the
  backup's size plus 10 % and 5 GiB, because the previous volume is kept (5 GiB: 1 GiB of room and up to
  4 GB of WAL, `max_wal_size`; [below](#memory-and-checkpoint-settings)).
- **Restore and checks, with archiving off.** It stops the services and, when PostgreSQL still
  answers, switches and archives its current WAL segment first, then stops it. pgBackRest restores
  into the new volume in a container of the deployment's PostgreSQL image; a second container
  starts that data directory. Both are on the network `hookrelay-restore`
  (`scripts/backup/restore-network.sh`: bridge `hr-restore`, subnet `172.35.0.0/24`). It is **not**
  internal, because recovery fetches WAL with `archive-get` from the repository (never
  `--network none` for a step that reads WAL), and the host firewall filters it like PostgreSQL's
  backup network: chain `from_restore` admits TCP 443 to public addresses (or, with
  `HOOKRELAY_BACKUP_EGRESS_V4`, the pinned backup targets), name resolution and the restore's own
  containers, and drops everything else (counter `restore_denied`, pinned targets included,
  [deploy/README.md, Host firewall](../../deploy/README.md#host-firewall)). The subnet is public
  address space (inside `172.32.0.0/11`, outside RFC 1918's `172.16.0.0/12`): while the network
  exists, the host routes `172.35.0.0/24` into it, so neither the host nor its containers can reach
  public addresses in that range during a restore or drill.
  After an upgrade, reload the firewall before a restore: with an older policy the catch-all for
  `hr-*` bridges drops the network and the pre-flight's `pgbackrest info` fails (exit `3`). After
  promotion (bounded by `--recovery-timeout`) it runs `manifest.sql` and `verify-restore.sql`,
  compares the counts with `--expected` (exactly) or `--lower` and `--upper`
  (`compare-manifest.py`), shuts the server down cleanly, runs `pgbackrest verify` and records the
  SHA-256 of the restored set's `backup.manifest` as stored in the repository (`repo-get --raw`, so
  the encrypted object: it identifies the set, and no decrypted manifest, which holds the set's
  key, is written anywhere). It reads the timeline the server was promoted to (the name of the WAL
  file it writes) and lists the repository's WAL archive (`pgbackrest repo-ls`): a segment or a
  history file of that timeline already there means another history used the number (for example a
  restore whose history file never reached the repository), and the restore fails before the
  switch. Any failure up to here leaves the environment file and every volume of the deployment
  untouched and removes the new volume.
- **The switch.** Only then it rewrites `HOOKRELAY_PG_VOLUME` (above) and checks that Compose now
  resolves the new volume. The new file is written through a buffered file object and read back
  before the rename; HUP, INT and TERM are ignored from the rewrite until the script has read the
  state back from the file, so the teardown never removes the volume the file names; a failure to
  sync the directory after the rename is a warning (the rename is in place and becomes durable at
  the next sync). The previous volume carries no label and is never touched; the new one
  has the labels `com.hookrelay.restore.created-by=restore-host.sh`, `com.hookrelay.restore.at=<UTC>`
  and `com.hookrelay.restore.previous=<previous volume>` (or `none`). The previous volume stays until
  the maintainer confirms the restore and an operator removes it; `docker volume prune` would delete
  it while no container uses it, so never prune on the host.
- **Back under the deployment, archiving on.** PostgreSQL starts under the production project
  (`HOOKRELAY_ARCHIVE` is never set there), the passwords of the application role and the
  superuser are set from the current secret files (a restored cluster has the passwords of its
  backup; psql reads the files in the container with statement logging off). The promotion
  happened with archiving off, so PostgreSQL never queued the new timeline's history file
  `0000000N.history` for the archive; the script pushes every `*.history` file of `pg_wal` with
  `pgbackrest archive-push` and reads the new timeline's file back from the repository
  (`archive-get`, compared byte for byte), and fails if it is not there. Without it a later restore
  would choose the same timeline number again, and its WAL would collide with this timeline's in
  the repository (archive-push refuses a segment that exists with other content, so archiving and
  the next backup would stop). Then `pgbackrest.sh check`. Because check looks only for the switched
  segment's name in the repository, which a segment of another history with that timeline number
  also satisfies, the script then waits (at most 60 s) until PostgreSQL's own archiver has archived
  a segment of the new timeline (`pg_stat_archiver`; archiving is synchronous), and fails otherwise.
  Only then `pgbackrest.sh backup full`. WAL
  segments that the verifying server completed with archiving off are not in the repository, so
  treat the new full backup as the first recoverable point of the new timeline: a time target
  between the promotion and that backup may not be restorable.
- **Start.** Unless `--no-start` (the runbook uses it when the outbox must be reconciled first), it
  starts the stack with `deploy/bin/deploy.sh` (or `docker compose up --wait` with
  `--start-with compose`, for a disposable project) and waits, bounded by `--ready-timeout`, until
  the backend's readiness answers 200 and its log since the start shows Flyway's
  `Successfully validated`.
- **Report** (`--report`, counts only), with the keys of `drill-report.json` where they mean the
  same: `status` (PASS, FAIL or REFUSED), `mode` (latest, time, name), `recovery_target`, `set`,
  `backup_label`, `backup_manifest_sha256`, `repository_verified`, `volume` (the new volume),
  `previous_volume` (null when the volume was lost), `timeline`, `history_archived`, `started_at`,
  `restored_at`, `finished_at`, `rto_seconds` and `rto_ends_at`, `flyway_version`, `counts`,
  `comparison`, `keycloak_realm_rows`, `app_readiness_http_status`, `flyway_validated`, `started`,
  `state` and `problems`.
- **RTO.** `rto_seconds` runs from the first stop to the backend's readiness (`rto_ends_at`
  `readiness`). With `--no-start` it stops at the full backup (`rto_ends_at` `full_backup`): the
  outbox reconciliation and the `deploy.sh` that follow are not in it, so record the time of the
  backend's readiness after `deploy.sh` as the incident's RTO.
- **Secrets** (ADR-025): it reads only `pgbackrest-repo1-cipher-pass` and
  `pgbackrest-repo1-azure-key` of `--secrets-dir` (default `HOOKRELAY_SECRETS_DIR`; a drill-only
  directory with the read-and-list token works the same), copies them into a 0700 directory
  `.restore.XXXXXXXX` next to it on the same tmpfs, and deletes the copies on every exit; a work
  directory that a killed run left behind is deleted at the next start, under the deployment lock.
  Tracing is off and no value is printed.

**Restore points.** `scripts/backup/restore-point.sh --name <name> --manifest <file> [--timeout
<seconds>] [--lock-wait <ms>]` makes a target whose counts are known exactly, also while the
application writes. The counting takes seconds on a real database, so it must not happen under locks
that writers wait for; and a snapshot alone is not enough, because PostgreSQL makes a commit visible
only after its WAL record is flushed: a commit can be before the restore point in the WAL and still be
missing from a snapshot taken at the same moment. The script therefore holds SHARE locks on every table
of schema `public` for that moment only. In one `REPEATABLE READ` transaction of the superuser:

1. `SAVEPOINT`, then `LOCK TABLE ... IN SHARE MODE`. Once it is granted, no transaction that wrote to
   these tables is still running (a commit releases its locks last, after its WAL record and its
   visibility), and none can start to write.
2. `pg_create_restore_point()`. It is the transaction's first query, so it also freezes the snapshot:
   the snapshot holds every commit before the point and none after it. The function does not wait for a
   flush.
3. `ROLLBACK TO SAVEPOINT` releases the locks. The three statements are one query string, so no client
   round trip happens under the locks. The WAL record and the snapshot stay.
4. The counts of `manifest.sql` are read in that snapshot, for as long as they take, with ACCESS SHARE
   locks only: writers do not wait. DDL and `TRUNCATE` do, so do not run it during a deployment.

*What writers notice.* While the script waits for its locks, later writers queue behind it. One attempt
may take `--lock-wait` (default 250 ms, at most 900 ms) over all tables together; then the locks are
given up, the writers go on, and the next attempt follows after a second, for `--timeout` seconds in all
(default 60). A deadlock with a transaction that takes the tables in another order also only ends the
attempt: the bound is below PostgreSQL's `deadlock_timeout` of 1 s, so a transaction that starts to wait
during the attempt is not the deadlock's victim. In a rare case an application transaction still can be:
a session that had already waited for another transaction's row for most of that second when the attempt
began reaches its own check first, and PostgreSQL rolls its transaction back. (Until v0.4.2 the script counted
under the locks for up to 5 s. In game day 3, on 1.9 GB at 20 events per second, it failed five times of
five and writers were answered 503, defect R9.2-GD3-GD4-RP-TIMEOUT.)

*When it fails.* `no restore point was created` means that no attempt got its locks: transactions keep
them longer than `--lock-wait`, for example because commits are slow. Nothing was created and the same
name can be used again: run it when there is less load, with `--lock-wait 900`, or with the writers
stopped (`docker compose stop caddy frontend backend`), when only an operator's own session can still
hold a lock; the point then lies after the stop, so nothing written before it is lost in a rehearsal's
RPO. After any other failure choose a new name, because the point may exist. Go on with a
procedure only after exit status 0.

Then it switches the WAL segment, runs `pgbackrest.sh check` and reads the segment that holds the point
back from the repository (`archive-get`). `restore-host.sh --target-name <name> --expected <file>` must
match the manifest exactly. The point must lie after the end of the backup the restore starts from, and a
name must be new: recovery stops at the first point of that name. It uses the deployment's Compose
command and superuser as `restore-host.sh` does (`--env-file`, default `deploy/.env.prod`).

**From a dump.** The script restores from the repository only. A dump is the second copy for a lost
repository: first verify it, `cd <dump directory> && sha256sum -c hookrelay-<UTC>.sha256`
(`shasum -a 256 -c` on macOS) checks the `.age` file and the manifests, and `restore-drill.sh` does
the same for its `--dump` file whenever the `.sha256` sits next to it. Then decrypt with
`age -d -i <identity>` and run `pg_restore --no-owner --no-acl --role=hookrelay` into a new database
of the same image. Restore `keycloak-<UTC>` of the same stamp with it (the two dumps are separate
snapshots), and run the [identity reconciliation](#identity-reconciliation-after-a-logical-restore)
once the backend and Keycloak run.

**Tested.** `scripts/test_restore_point_postgres.py` (nightly, a real PostgreSQL and pgBackRest) forces
each order that matters for a restore point: writes between the point and the count, a commit whose WAL
record is written but not visible, a commit while the locks are awaited, a deadlock, a transaction that
never ends; two of them end with a real restore to the point whose counts must equal the manifest.
`scripts/test_restore_host.py` and `scripts/test_restore_point.py` (fake Docker: every
guard, the target options, the switch of `HOOKRELAY_PG_VOLUME` with the previous volume untouched,
the switch step failing after the rename, a TERM during the switch, a directory that cannot be
synced and a short write, the archive that already holds the new timeline, the history push, the
failures before and after the switch, a TERM during the restore, the typed phrase on a terminal);
`scripts/test_verify_compose_prod.py` (the restore network's firewall chain, the order of the
inbound drops of the bridges outside the special-purpose ranges, and the external volume). `drill-ci.sh` (nightly) ends with two real restores of its own project's
external volume: batch 3, then batch 4 in the background while `restore-point.sh` creates a point,
then batch 5, then `restore-host.sh --target-name --expected --stop-services --start-with compose`,
which must report PASS with exactly the point's counts on timeline 2 with its history archived, the
previous volume untouched, readiness 200 and Flyway validated; then the same point again from the
first backup with `--target-timeline 1`, which must promote to timeline 3 (with the first restore's
history file missing it would choose timeline 2 again and fail). Locally on 2026-12-12 (UTC), with
Keycloak, both restores matched the point exactly (129 of 200 events, realm `hookrelay` present) on
timelines 2 and 3, with `rto_seconds` 21 and 22; without Keycloak 130 of 200, 18 s each. With the
history push removed, the second restore reused timeline 2, archive-push refused its first segment
("already exists in the repo1 archive with a different checksum") while `pgbackrest check` still
passed, and `restore-host.sh` failed at the archiver check.

## Identity reconciliation after a logical restore

Needed after any restore of `hookrelay` or `keycloak` from a logical dump (both, or one alone, as in
[keycloak-outage.md](../runbooks/keycloak-outage.md#actions)); not after a repository restore, which
restores both databases at one point. Run it with Keycloak running, before users are told the
console is back. The `subject` of a `users` row is its Keycloak user ID, and an anonymised
`DELETED` row keeps it. Never delete or edit a `users` row by hand: the audit log references it.

1. **`DELETION_PENDING` rows.** Start the backend with the console enabled. `UserOffboardingJob`
   retries every pending deletion each `hookrelay.console.offboarding.retry-interval` (5 minutes):
   it deletes the Keycloak user (Keycloak's `404` counts as deleted) and anonymises the row to
   `DELETED`. After two retry intervals the pending count of
   [Stuck offboarding](../runbooks/keycloak-operations.md#stuck-offboarding) must be 0; otherwise
   follow that procedure.
2. **`DELETED` rows whose Keycloak user came back.** The job never reads `DELETED` rows, so delete
   these users in Keycloak by hand. The console already refuses them (a non-`ACTIVE` row answers
   401), but Keycloak still holds the erased person's address and password hash. List the deleted
   subjects and realm `hookrelay`'s user IDs (read-only), and keep those in both lists:

   ```shell
   dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
   dc exec -T postgres psql -U postgres -d hookrelay -At -v ON_ERROR_STOP=1 \
     -c "SELECT subject FROM users WHERE identity_provider = 'keycloak' AND status = 'DELETED'" | sort >/tmp/deleted-subjects
   dc exec -T postgres psql -U postgres -d keycloak -At -v ON_ERROR_STOP=1 \
     -c "SELECT u.id FROM user_entity u JOIN realm r ON r.id = u.realm_id WHERE r.name = 'hookrelay'" | sort >/tmp/keycloak-users
   comm -12 /tmp/deleted-subjects /tmp/keycloak-users
   ```

   For each listed ID, with a temporary administrator as in
   [keycloak-operations.md](../runbooks/keycloak-operations.md#bootstrap-administrator):
   `dc exec -T keycloak /opt/keycloak/bin/kcadm.sh delete users/<id> -r hookrelay --config /tmp/kcadm.config`
   (DANGEROUS: mutates state). Running the `comm` line again must print nothing.
3. **`ACTIVE` rows whose Keycloak user is gone.** Write the `ACTIVE` subjects to
   `/tmp/active-subjects` (the first query with `status = 'ACTIVE'`); `comm -23
   /tmp/active-subjects /tmp/keycloak-users` lists those rows: the person deleted the
   account between the two snapshots, an operator deleted the user in Keycloak, or `keycloak` was
   restored from an older dump than `hookrelay` (then the account itself was lost). Such a user
   cannot sign in. Escalate each to the maintainer; where the person confirms the deletion request
   out of band, complete it with
   [Deleting the account of a data subject who cannot sign in](../identity-operations.md#deleting-the-account-of-a-data-subject-who-cannot-sign-in)
   (Keycloak has no such user: `keycloak_email` `''`, `keycloak_email_verified` `false`).
4. Remove the lists: `rm -f /tmp/deleted-subjects /tmp/active-subjects /tmp/keycloak-users`.

A Keycloak user without a `users` row needs nothing: the row is created on the user's next console
request.

## Not covered here

Retention and purge jobs (R5.2), the broker-loss and incident runbook texts (R8.6), replica or HA
topology, application-level export APIs. The first host drill and the first successful dispatch of the
nightly workflow are recorded as open items of step R8.5 until they have run.
