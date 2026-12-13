# HookRelay Azure Deployment Log

> Sanitized operational log for public documentation; private host identifiers, operator allowlist IPv4 addresses, storage account names, billing details, and workstation paths are retained in the private operations repository.

## Infrastructure Configuration

- Date: 2026-12-05
- Region: centralindia (Availability zone 2)
- VM name: `hr-beta` (`Standard_B2s_v2`)
- DNS label / FQDN: `<redacted>`
- Admin allowlist IPv4: `<redacted>` (configured out-of-band in NSG and `egress.conf`)
- OS: Ubuntu 24.04 LTS (`Canonical:ubuntu-24_04-lts:server:24.04.202612030`)
- OS disk: 30 GiB
- Data disk: `hr-beta-data` (64 GiB, `StandardSSD_LRS`, zone 2)

## Network Configuration

- VNet: `hr-beta-vnet` (`10.42.0.0/24`)
- Subnet: `hr-beta-subnet` (`10.42.0.0/27`)
- NSG: `hr-beta-nsg` (firewall rules: all 5 verified)
- Public IP: `<redacted>` (static IPv4)
- Public domain: `hook-relay.dev` (`api.hook-relay.dev`, `auth.hook-relay.dev`, `app.hook-relay.dev` `A` records pointing to beta host static IPv4; `AAAA` empty on `api.hook-relay.dev`; TTL 300; DNS resolution verified)


## `v0.1.1` deployment — 2026-12-06, completed 14:47 UTC

- Authorized by maintainer request to deploy `v0.1.1`. Executed from local WSL through Azure CLI VM Run Command; no passwords, identities, or secret values were transferred or printed.
- VM: `hr-beta`, resource group `hookrelay-beta`; four application containers were stopped on `v0.1.0`. `/run/hookrelay` identity and rendered secrets were intact on tmpfs, no active swap.
- Release: `v0.1.1` at `934fdf0417435956a0da5f06edc18c964d279afa` (Release workflow run `47652678898` passed). Existing approved scan exceptions remain; no claim of zero vulnerabilities.
- Verified release assets (`gh release download v0.1.1 --repo Lord-Lava/hookrelay`): SHA-256 matched metadata, `cosign verify` passed for both images, and `cosign verify-attestation --type cyclonedx` passed for backend.
- Backend: `ghcr.io/lord-lava/hookrelay@sha256:84a32482ee76d9dfed577cc32ce47bc739d4cc3a4a044654f0781dc3e00b670c`.
- PostgreSQL: `ghcr.io/lord-lava/hookrelay-postgres@sha256:6b70d64d771e58dfb08cfefeabbbd7762c74d08422f26107692d9d5069c69e96`.
- Preserved root-only pre-upgrade configuration and volume metadata at `/var/lib/hookrelay/deployments/v0.1.1-20261206` before checking out detached `v0.1.1`.
- VM commands: `deploy/bin/deploy.sh --check` passed; `deploy/bin/deploy.sh` passed (`exit 0`). All four services running; backend, PostgreSQL, and RabbitMQ healthy; all restart counts `0`. `.last-good` contains `v0.1.1` backend; `.last-good.previous` preserves `v0.1.0` backend.
- Startup: no backend `ERROR` records, Hikari started, Flyway validated all 25 migrations (`V25`), PostgreSQL 18.7, backend startup reported 7.403 seconds.
- Public TLS checks: `/v1/endpoints` returned `401` with HSTS; `/actuator/health` returned `404`. External TCP probes could not reach `8080`, `9090`, `5432`, `5672`, or `15672`.
- `deploy/egress/verify-egress.sh`: initial invocation failed during first Docker image pull progress output; reran unchanged script after pull completed and all expectations passed (`D-07` edge admission explicitly not configured).
- `check-ca-bundle.sh` passed (148 certificates); OpenSSL handshake to Azure Blob storage verified certificate chain and hostname.
- Backup verification through `scripts/backup/pgbackrest.sh`: `stanza-create`, `check`, first `backup full` (`20261206-144654F`, `error=false`), `verify`, and `info` passed (`aes-256-cbc`; WAL `archived_count=8`, pending `.ready` segments `0`).
- Local non-secret verification artifacts archived off-repo under `<workstation-release-assets>/v0.1.1/`; remote evidence at `/var/lib/hookrelay/deployments/v0.1.1-20261206`.

## Off-Host Azure Restore Drill (`v0.1.1`, 2026-12-06)

- **Scope & isolation:** Executed off-host from WSL Docker Engine `29.9.2` (`linux/x86_64`) against `<backup-storage-account>` / `hookrelay-backups` using short-lived read-only stored access policy `hookrelay-drill-ro` (`rl`, expiry `2026-12-06T20:52:30Z`, deleted immediately after drill). `hookrelay-backup-rw`, timeline 1, and live `hr-beta` PostgreSQL remained untouched.
- **Images tested:** PostgreSQL `ghcr.io/lord-lava/hookrelay-postgres@sha256:6b70d64d771e58dfb08cfefeabbbd7762c74d08422f26107692d9d5069c69e96` (`HOOKRELAY_ARCHIVE=off`), Backend `ghcr.io/lord-lava/hookrelay@sha256:84a32482ee76d9dfed577cc32ce47bc739d4cc3a4a044654f0781dc3e00b670c`, RabbitMQ `4.4.1-management@sha256:d74949457982b2e9d353f8c983f6b490b3b19b83c75209761c338df4c886fc52`.
- **Live cluster observation before restore:** `manifest.sql` on `hr-beta` at `2026-12-06T16:53:14Z` showed Flyway `installed_rank=25`, `version=25`, `database_bytes=9156287`, and `0` rows across all 17 non-Flyway public tables; `pg_waldump` confirmed zero committed write transactions after `20261206-144654F`.
- **PITR (`--type=time`) findings:**
  1. `restore-drill.sh` on `v0.1.1` failed startup with missing `POSTGRES_PASSWORD_FILE` until a dummy file was provided (fixed in `v0.2.0` / `v0.2.1`).
  2. `restore-drill.sh --pitr "2026-12-06 14:47:02+00"` reached consistent recovery at `0/7000120` and exited because an idle database had no post-backup committed transaction (leading to `--latest` mode in PR #49).
- **Full + latest archived WAL restore + `--app-check` result (`PASS`):**
  - Replayed `20261206-144654F` plus WAL `000000010000000000000007`–`00000001000000000000000A`, promoted cleanly.
  - `verify-restore.sql`: `in_recovery=false`, `failed_migrations=0`, `flyway_max_rank=25`, `flyway_max_version="25"`.
  - `compare-manifest.py` against `expected-manifest.json`: `PASS` (18 public tables); backend startup + Flyway validation (`25 migrations`) + `/actuator/health/readiness` HTTP `200`.
  - **Measured recovery time (`rto_seconds`):** `33` seconds (`started_at=2026-12-06T16:56:46Z`, `restored_at=2026-12-06T16:57:19Z`, target RTO <= `7200` s).
- **Evidence saved off-repo (non-secret):** `<workstation-release-assets>/v0.1.1/` (`expected-manifest.json`, `hr-beta-readonly-inspect.json`, `drill-report-latest.json`).
- **Cleanup verified:** `hookrelay-drill-ro` deleted, temp secrets dir removed, zero `hrdrill-*` containers/volumes/networks left.

## Graceful Stack Stop & VM Deallocation (`2026-12-06`)

- **Graceful Compose stop (`17:11 UTC`):** `pg_ls_archive_statusdir()` showed `0` `.ready` segments. Stopped `caddy` (`exit 0`), `backend` (`exit 143`), `rabbitmq` (`exit 0`), and `postgres` (`exit 0`) cleanly; preserved volumes intact under `/srv/hookrelay-data/docker/volumes/`.
- **Azure VM deallocation:** `az vm deallocate --resource-group hookrelay-beta --name hr-beta` succeeded (`PowerState/deallocated`).

---

## `v0.1.1` → `v0.2.1` Upgrade, Tmpfs Migration Verification, Keycloak Rollout, and Full Secret Rotation (`2026-12-09`)

### Release & Checkpoints

- **Date:** `2026-12-09` UTC (`hr-beta`, `RG hookrelay-beta`).
- **Previous HEAD:** `v0.1.1` (`934fdf0417435956a0da5f06edc18c964d279afa`), recorded in `/opt/hookrelay/deploy/.last-good.previous` as `ghcr.io/lord-lava/hookrelay@sha256:84a32482ee76d9dfed577cc32ce47bc739d4cc3a4a044654f0781dc3e00b670c`.
- **Upgraded HEAD:** `v0.2.1` (`23cb75eba44e1845f7fdc5d245c6425401218bd2`), recorded in `/opt/hookrelay/deploy/.last-good`.
- **Verified Pinned Digests** (all passed `scripts/check-image-pins.py`, `cosign verify` against release workflow OIDC identity at `refs/tags/v0.2.1`, plus `cosign verify-attestation --type cyclonedx` on backend; non-secret release assets archived off-repo in `<workstation-release-assets>/v0.2.1/`):
  - Backend: `ghcr.io/lord-lava/hookrelay@sha256:499ce585ea39cc223a48c6f10604b0fe92bd1fe769e007f154335d64c2f7abf1`
  - PostgreSQL: `ghcr.io/lord-lava/hookrelay-postgres@sha256:9b1f7398b136ce37b96fa70f560fe9109154ca65e8feb57651bdb7a01a0b4f83`
  - Keycloak: `ghcr.io/lord-lava/hookrelay-keycloak@sha256:9dfc9f1d8de5bc21a06e4720c47c12ad54d17db2ba0da2764ce2b33e9920ab1e`
- **Operations Repo (`Lord-Lava/hookrelay-ops`):** Commits `a3adae3`, `fa29fc9`, `ae5b9c5`, `00fd083`, `c7ff8eb`, `fea89fe`, `1517ff8`, `ae20961`, and `9f9ff9a` pushed to `main` (encrypted SOPS stores plus private unredacted deployment log; zero private keys or plaintexts committed).

### Host Deviations & Findings Recorded

1. **Secrets storage baseline on `hr-beta`:** No `/etc/hookrelay/secrets` directory or `/etc/hookrelay/age.key` existed on OS disk (`HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets` on `tmpfs` was already set in `.env.prod`; `/run/hookrelay` was absent post-deallocation; `/var/lib/containerd/.../snapshots/{56,58}/fs/run/secrets/...` matched only 0-byte bind-mount stubs). For pre-upgrade Section `0.4` / `0.5` on `v0.1.1`, `/run/hookrelay/secrets` was populated transiently in `tmpfs` memory via SOPS decryption streamed over SSH stdin (never writing keys or maintainer age identity to OS disk), `postgres` alone started to verify `flyway_schema_history` (`V25`), capture `pgbackrest` full backup `20261209-085545F`, and upload encrypted dump `hookrelay-20261209T085554Z.dump.age` (`64,653` bytes) to `logical/`, then stopped cleanly before checking out `v0.2.1`.
2. **Classic X25519 keys for host compatibility:** Local `age` (`v1.4.0`) defaults to post-quantum keys (`age1pq1...`), whereas `hr-beta` runs `/usr/bin/age 1.1.1` and `deploy/bin/deploy.sh` validates `HOOKRELAY_DUMP_RECIPIENT` against `^(age1[02-9ac-hj-np-z]{58})?$`. Both off-host keys (`hr-beta-dumps.age.key`, prefix `age1hzquapn0...`, and `hr-beta-host.agekey`, prefix `age1vfp9tv0n...`) were generated with `age-keygen -pq=false` and kept strictly off-host (`0400`).
3. **Release digest file location (`Step 2.5`):** `deploy/bin/deploy.sh` checks `$deploy_dir/postgres-image-digest.txt` and `$deploy_dir/keycloak-image-digest.txt` under `/opt/hookrelay/deploy/`, so the pinned `.txt` files were installed both in `/etc/hookrelay/release/` and in `/opt/hookrelay/deploy/` (`0644`, `root:root`).

### Upgrade, Migrations, Keycloak & Verification Summary

- **DNS & Azure Baseline:** `api.hook-relay.dev`, `auth.hook-relay.dev`, and `app.hook-relay.dev` resolved `A -> <beta-host-static-ipv4>` (`AAAA` empty on `api.hook-relay.dev`). Subscription-wide `az snapshot list` (`0`), `az image list` (`0`), `az backup vault list` (`[]`), and `hookrelay-beta` `az restore-point collection list` (`[]`) confirmed zero legacy snapshots, images, vaults, or restore points; `az disk list` showed only active `hr-beta-data` and the VM OS disk.
- **Host Firewall & Systemd Units:** Loaded `v0.2.1` `deploy/egress/hookrelay-egress.nft` (`sha256:f991b0db8f4cb4b8ac23e5f1009b548227a7aa9a2c1593af7ced376a40eb3a6e`), installed `hookrelay-host-state.service`, `hookrelay-job@.service`, `hookrelay-storage-check.service`, and all 6 `hookrelay-*.timer` units (`backup-full`, `backup-diff`, `backup-verify`, `logical-dump`, `rabbitmq-export`, `storage-check`).
- **Deployment & Flyway:** `unlock.sh < hr-beta-host.agekey` deployed all 5 containers (`postgres`, `rabbitmq`, `keycloak`, `backend`, `caddy`), applied Flyway migrations `V26` through `V35` (`installed_rank 35`, `success=t`, `0` restarts), imported realm `hookrelay`, and ran overdue jobs cleanly.
- **Keycloak Realm Configuration:** Bootstrapped temporary master admin `tmp-admin` and ran `/opt/hookrelay/deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin` twice idempotently. Verified directly in PostgreSQL `keycloak` DB: `hookrelay-dashboard` & `hookrelay-backend-admin` enabled with `direct_access_grants_enabled=f` and non-empty secrets, `admin-cli` `direct_access_grants_enabled=f`, `service-account-hookrelay-backend-admin` holding only `default-roles-hookrelay`, `manage-users`, `view-users`, `smtp_rows=0`, and `master` realm `user_entity` count `0`.
- **Locked-Boot & Availability Check (`Steps 4.4 & 5`):** `sudo systemctl reboot` confirmed `/run/hookrelay/secrets` absent on `tmpfs`, `host: LOCKED`, Caddy `Up`, 4 secret-mounting containers `Exited (127)`, HTTPS `/v1/endpoints` answering `503` and Auth discovery answering `502`. Re-unlocking via `unlock.sh < hr-beta-host.agekey` restored `HTTP 401` and healthy stack. Configured `BETA_API_HOST=api.hook-relay.dev` and verified `beta-host-check.yml` (`48267702155` and post-maintenance `48269570941` -> `answered HTTP 401`).

### Secret Rotations & New Backup Repository (`/hookrelay-202612`)

Every OS-disk-era secret from `v0.1.1` was rotated after re-keying `hookrelay.prod.enc.yaml` (`SOPS` recipients updated to new `hr-beta-host.agekey` + `maintainer.age.key`):

- **PostgreSQL roles (`spring.datasource.password`, `postgres-superuser-password`):** Rotated via SOPS (`ae5b9c5`), `unlock.sh --render-only`, `ALTER ROLE` with `log_statement = 'none'`, `deploy.sh --recreate-backend`, and `deploy.sh --recreate-postgres`.
- **RabbitMQ application user (`spring.rabbitmq.password`):** Rotated via SOPS (`00fd083`), `unlock.sh --render-only`, `rabbitmqctl change_password hookrelay` + `close_all_user_connections`, recreated `rabbitmq` container, and `deploy.sh --recreate-backend`.
- **Azure Backup SAS (`pgbackrest-repo1-azure-key`):** Created stored access policy `hookrelay-backup-rw-202612` (`rwdl`, expiry `2027-03-09T09:12:20Z`), rotated SAS (`c7ff8eb`), recreated `postgres`, deleted legacy policy `hookrelay-backup-rw`, and verified `pgbackrest.sh check` after 35s propagation wait.
- **Signing Master Key (`hookrelay.signing.encryption-key`):** Verified `endpoints` held `0` rows (`active=0`, `deleted=0`), rotated `SIGNING_KEY_VERSION` `v1 -> v2` via key ring (`fea89fe`), escrowed `hookrelay.signing.decryption-keys.v1` in maintainer-only `hookrelay.escrow.enc.yaml`, ran `SIGNING_REENCRYPT_ON_STARTUP=true` & `SIGNING_VERIFY_ON_STARTUP=true` (`scanned=0, reencrypted=0, undecryptable=0`), then retired `v1` from live store (`1517ff8`) and verified empty key ring (`undecryptable=0`).
- **pgBackRest Cipher Passphrase (`pgbackrest-repo1-cipher-pass` → `/hookrelay-202612`):** Escrowed legacy `/hookrelay` passphrase in `hookrelay.escrow.enc.yaml` as `pgbackrest-repo1-cipher-pass.hookrelay` (`ae20961`), updated `HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612`, locked jobs and stopped `backend` + `keycloak`, rotated passphrase and recreated `postgres`, ran `stanza-create`, `check`, `backup full` (`20261209-091728F`), and `verify`. Flushed WAL (`pg_switch_wal()`), captured `expected.manifest.json`, and executed `scripts/backup/restore-drill.sh --latest` using short-lived `hookrelay-drill-ro` (`rl`, deleted after) + `tmpfs` `/run/hookrelay/drill-secrets` (deleted after): **`PASS`** (`rto_seconds: 14`, `flyway_version: "35"`, `keycloak_realm_rows: 1`, `problems: []`). Brought stack back cleanly, confirmed `beta-host-check.yml` `401`, verified via `--dryrun` that all `4,988` matches lay strictly under `hookrelay/` (`archive`, `backup`), and deleted `hookrelay/*` (post-delete container state: `hookrelay`: `0`, `hookrelay-202612`: `2,218`, `logical`: `9`, `total`: `2,227`).
- **Post-Rotation Final Checks (`09:27 UTC`):** `pgbackrest.sh check` ok on `/hookrelay-202612`, `verify-egress.sh` all expectations met (`HOOKRELAY_EDGE_SOURCES_V4` empty noted), `/run/hookrelay/secrets` on `tmpfs`, `hookrelay-storage-check.service` (`hookrelay_host_secret_storage_ok 1`), `hookrelay_host_unlocked 1`, `0` failed systemd units, `/v1/endpoints` `401`, `/v1/console/me` `404`, `/admin/` `404`, `/realms/master/` `404`, OIDC discovery `200` (`['plain', 'S256']`).

### Scheduled Follow-Ups (Open)

- **On or after `2026-12-23` UTC (`Section 6.1 Step 9`):** Azure blob soft delete on `<backup-storage-account>` is enabled for `7` days (`allowPermanentDelete: false`), so deleted `hookrelay/*` blobs expire on `2026-12-16` UTC; 7 days after expiry, delete `pgbackrest-repo1-cipher-pass.hookrelay` from `hookrelay.escrow.enc.yaml` in `hookrelay-ops`.
- **On or after `2027-01-23` UTC:** Remove `hookrelay.signing.decryption-keys.v1` from `hookrelay.escrow.enc.yaml` once no pre-`v2` logical/physical backups remain (`0` endpoint rows existed at rotation).
- **Next beta upgrade that includes the Keycloak SMTP change (v0.4.0, `docs/release-notes/v0.4.0.md`; `docs/AUTH_PLAN.md` D-A19 to D-A26, 2026-12-12):** `systemctl reload hookrelay-egress` before `deploy.sh` (the host policy changed: Keycloak's egress is TCP 465 only); until the operator enables SMTP on the beta (allowed since 2026-12-12, the abuse risk Accepted (maintainer, 2026-12-12); runbook `keycloak-operations.md`, SMTP settings), the next `configure-realm.sh` run turns the realm's "Forgot password" off (D-A20), and with it the self-service reset of a lost password or authenticator; it also sets the email resend cooldown to 120 s (D-A26). **Release-note line for the beta users:** "Forgot password" disappears from the sign-in page until email is enabled; contact support to reset a password or authenticator. Until SMTP reaches the beta, a locked-out user is helped with `docs/identity-operations.md`, "Resetting a user's password or authenticator". Verification and reset links, where SMTP is on, last 300 s (Keycloak's default).
- **VM Shutdown Note:** `hr-beta` daily auto-shutdown remains configured at `19:00 UTC`; every reboot/start leaves secrets locked in `tmpfs` and requires `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < <off-host-secrets>/hr-beta-host.agekey`.

### Post-Upgrade Graceful Shutdown & Manual Deallocation (`2026-12-09 09:38 UTC`)

- **Application stack stopped:** Stopped all 5 `v0.2.1` Compose services via `docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop` (`caddy`, `postgres`, `rabbitmq` exited `0`; `backend`, `keycloak` exited `143`), leaving data volumes intact under `/srv/hookrelay-data/docker/volumes/`.
- **Azure VM deallocated:** `az vm deallocate --resource-group hookrelay-beta --name hr-beta` completed; verified `VM deallocated` (`PowerState/deallocated`), and closed ephemeral `ssh-agent`.
- **Next startup:** Run `az vm start -g hookrelay-beta -n hr-beta` and unlock tmpfs secrets via `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < <off-host-secrets>/hr-beta-host.agekey`.

---

## Staging environment provisioning (`hookrelay-staging`, maintainer-verified `2026-12-11`)

Provisioned by the maintainer for the R9.2 game day (ruling X-20) with
[deploy/azure/README.md](../../deploy/azure/README.md) steps 1 to 10 and the receiver variant;
recorded here from the maintainer's verification report, not re-run. The readiness record, the
deployment procedure and what is still pending are in
[staging-deployment.md](staging-deployment.md#1-readiness-record). Sanitized as this log's header
says; in addition, unlike some beta entries above, the staging backup credential's stored access
policy, its expiry and the operations repository's commits are kept in the private record only.

- **Region and quota:** `centralindia`, availability zone 2, resource group `hookrelay-staging`. Regional vCPUs `6/6` in use (beta 2, staging 2, receiver 2), Bsv2 family `6/10`; no increase possible, and deallocation does not free quota.
- **Application VM:** `hr-staging` (`Standard_B2s_v2`, 2 vCPU, 8 GiB), static public IPv4 `<redacted>`, VNet `hr-staging-vnet`, subnet `hr-staging-subnet`, NSG `hr-staging-nsg`, OS disk 30 GiB, data disk `hr-staging-data-z2` (64 GiB, LUN 0, delete option Detach).
- **Receiver VM:** `hr-staging-receiver` (`Standard_B2ts_v2`, 2 vCPU, 1 GiB: about 835 MiB usable, about 502 MiB free after provisioning), public IPv4 `<redacted>`, VNet `hr-staging-receiver-vnet`, subnet `hr-staging-receiver-subnet`, NSG `hr-staging-receiver-nsg`, data disk `hr-staging-receiver-data` (16 GiB).
- **Both VMs:** Ubuntu `Canonical:ubuntu-24_04-lts:server:24.04.202612030`, Trusted Launch with Secure Boot and vTPM; SSH key only from the operator's address (`<redacted>`); inbound otherwise 80/tcp, 443/tcp, 443/udp only; `deploy/azure/cloud-init.yaml` with 0 errors; Docker `29.10.1`, Compose `5.8.1`, data root `/srv/hookrelay-data/docker` on the ext4 data disk; auto-shutdown `19:00 UTC`; both deallocated. Verified on `hr-staging`: SSH hardening and the Docker package holds; on `hr-staging-receiver`: cloud-init, Docker and the data-disk mount.
- **DNS (checked through `1.1.1.1`):** `api.staging.hook-relay.dev`, `app.staging.hook-relay.dev`, `auth.staging.hook-relay.dev` `A -> <staging-host-static-ipv4>`; `receiver.staging.hook-relay.dev` `A -> <staging-receiver-ipv4>`. No certificate issued yet.
- **Backup storage:** `<staging-backup-storage-account>`, StorageV2, Standard LRS, Hot, TLS 1.2 minimum, HTTPS only, anonymous access off; default action deny, bypass none, network rules for `hr-staging-subnet` and the operator's address; container `hookrelay-backups`; blob and container soft delete 7 days; lifecycle rule `hookrelay-backups/logical/` deleted after 21 days. Credential: a container SAS (`rwdl`, HTTPS only) under a stored access policy whose name and expiry are in the private record (rotate it before the expiry: deploy/azure/README.md step 10), stored only encrypted in SOPS. pgBackRest initialisation, backup and restore: not done yet.
- **Secrets:** `hookrelay.staging.enc.yaml` in the private operations repository (branch `main`) with nine secrets at provisioning (2026-12-11; eleven since 2026-12-13, when `grafana-admin-password` and `keycloak-smtp-password` were added: [staging-deployment.md, section 1.1](staging-deployment.md#11-provisioned-and-verified-by-the-maintainer-2026-12-11)); Keycloak SMTP disabled; beta and escrow stores unchanged. Classic X25519 identities off the VMs: staging host (recipient `age1p9w06d2x...`) and staging logical dumps (recipient `age1rpzdpked...`). Isolation `9/9` passed (maintainer decrypts all three stores; the beta host identity only beta; the staging host identity only staging). **The offline backup of the new staging identities is not confirmed** (2026-12-11). *Closed on 2026-12-13 by a maintainer-approved deviation:* the three identities (the staging host and logical-dump age identities and the staging SSH key) were verified and copied to a protected local laptop backup; the maintainer accepted the residual risk.
- **Not yet done:** everything of [staging-deployment.md](staging-deployment.md) sections 3 to 22, and the game day.

---

## Staging `v0.3.0` deployment (`hookrelay-staging`, `2026-12-13`)

Sections 3 to 21 of [staging-deployment.md](staging-deployment.md) on `hr-staging` and
`hr-staging-receiver`, run with the guided runner `scripts/deploy-staging.sh` from the operator
workstation. The full record is [staging-deployment-report-2026-12-13.md](staging-deployment-report-2026-12-13.md).
Sanitized as this log's header says; the staging backup account, the drill's stored access policy,
its expiry and the operator's address stay in the private record. Beta and production were not
changed.

- **Release:** `v0.3.0` at `262fa2f66f80b7d87f049a013078b8dd7308f18c` checked out on both hosts; the release image digests, their signatures and the applicable SBOM attestations verified; the `v0.2.1` rollback image's signature and SBOM attestation verified.
- **Edge and identity:** Let's Encrypt certificates for the four names; API `401` with HSTS, public actuator `404`, OIDC discovery advertising `S256` with the dashboard client requiring it. Realm configured, `gd-owner` and `gd-member` created with verified synthetic aliases, temporary administrator removed, Keycloak SMTP off (delegated: done by the assistant on the maintainer's behalf).
- **Backups and restore:** first encrypted pgBackRest full backup; WAL archiving recovered from startup retries with no segment queued; HookRelay and Keycloak logical dumps verified off-host by checksum and a streamed `pg_restore --list` without a plaintext file; isolated `--latest` restore drill `PASS` in 30 seconds (readiness `200`, Keycloak realm present), its read-and-list credential revoked afterwards.
- **Delivery acceptance:** one synthetic event gave exactly one successful attempt (HTTP `200`) and one receiver ledger entry; the signature verified independently (delegated).
- **Final audit:** nine application containers hardened and healthy; all 20 internal-port probes from outside closed or filtered; 5,803 MiB available; root and data disks at 28 % and 1 %.
- **Left as:** both VMs running and `hr-staging` unlocked at the end of the run, with the 19:00 UTC auto-shutdown kept; section 22 not run. Whether the schedule then deallocated the unlocked host is not recorded in the report (staging-deployment.md, section 4, explains what that skips).
- **Correction (`2026-12-14`):** the runner's own section 13 assertions did not run (a `docker compose exec -T` inside `deploy.sh --check` read the rest of the check script from standard input), while `deploy.sh`'s deployment smoke did. Section 13 is pending re-verification with `scripts/deploy-staging.sh --recheck 13` ([report, correction](staging-deployment-report-2026-12-13.md#correction-2026-12-14)).
