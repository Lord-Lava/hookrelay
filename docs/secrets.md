# Secrets: inventory, store, injection and rotation

Remediation steps R8.4 and R8.4b (audit findings M-21 and L-19, plan decision D-13, rulings X-10 and
X-19, [ADR-025](architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred)).
This document names every secret HookRelay needs in production, where each one lives per
environment, how it reaches the application, how it is rotated and what a leak exposes. The
procedures are the runbooks
[signing-master-key-rotation.md](runbooks/signing-master-key-rotation.md) and
[secret-compromise.md](runbooks/secret-compromise.md).

Rules that hold everywhere (AGENTS.md sections 7.4, 7.5 and 13):

- No secret value is committed, logged, echoed by a script, put on a command line or shown in an
  error message. The repository holds placeholders only (`.env.example`,
  `deploy/.env.prod.example`); `scripts/scan-containers.sh` runs Trivy's secret scanner over the
  repository in CI.
- Outside local development a secret is a **file**, never an environment variable: environment
  variables are visible in `docker inspect`, `/proc/<pid>/environ` and crash dumps.
  `scripts/verify-compose-prod.py` (rule `secret-in-environment`) refuses a secret-like variable
  and every relaxed binding of `hookrelay.signing.*` (any `HOOKRELAY_SIGNING_*` name) in
  `deploy/compose.prod.yml`, and its `--live` smoke refuses both in the running backend.
- One script turns the secret store into files: `deploy/bin/render-secrets.sh`. It is the only
  extension point for another store (a vendor secret manager at paid production).
- On the beta host the rendered files and the host's age identity live in memory only: the files in
  the tmpfs directory `/run/hookrelay/secrets`, the identity on no disk of the VM. After every boot
  the operator unlocks the host with `deploy/bin/unlock.sh`
  ([Where the files live](#where-the-files-live-tmpfs-and-the-unlock), step R8.4b).

## Inventory

| Secret | Lives in (private beta) | Owner | Rotation trigger and cadence | Blast radius of a leak | Procedure |
|---|---|---|---|---|---|
| Signing master key `hookrelay.signing.encryption-key` (standard base64 of 32 random bytes) and its label `SIGNING_KEY_VERSION` | the store; rendered to `HOOKRELAY_SECRETS_DIR/hookrelay.signing.encryption-key`; the label (not secret) in `deploy/.env.prod` | maintainer | before the first paying customer, on every trigger of the rotation runbook (suspected exposure, operator with store access leaves, L-19 hygiene, retiring format-1 ciphertexts); paid production: yearly | alone: nothing until combined with the database or a backup; with either: every endpoint signing secret, so webhooks to every customer can be forged | [rotation runbook](runbooks/signing-master-key-rotation.md); [compromise](runbooks/secret-compromise.md) cases 1 and 2 |
| Retired master keys `hookrelay.signing.decryption-keys.<version>` | the store only during a rotation (runbook steps 1 to 5); then the escrow store until every backup holding their ciphertexts has expired (R8.5 retention), then destroyed | maintainer | follows the master key | as the master key, for rows and backups under that version | rotation runbook steps 5 to 7 |
| Endpoint signing secrets (per endpoint, `whsec_` and 32 random bytes) | PostgreSQL `endpoints.signing_secret_ciphertext`, AES-256-GCM under the master key, bound to `(project_id, endpoint_id)` (format 2, ADR-010); the raw value is returned once by creation and rotation | the customer's project | on the customer's request (`POST /v1/endpoints/{id}/rotate-secret`); forced after case 2 | webhooks to that endpoint's receiver can be forged | [signing-secret-rotation.md](runbooks/signing-secret-rotation.md); compromise case 2 |
| API keys (`hr_live_<prefix>_<secret>`) | PostgreSQL `api_keys.key_hash` (SHA-256 only; no raw key at rest) | the customer's project; issued by the operator (no management API yet) | on a leak: revoke (`revoked_at`) and issue a new key | one project: send events, manage its endpoints, read its deliveries | [api-key-compromise.md](runbooks/api-key-compromise.md); compromise case 6 |
| PostgreSQL application password `spring.datasource.password` | the store; rendered file read by the backend, and by PostgreSQL's init script once, for a new data directory | operator | on a trigger; paid production: every 90 days | read and write of every tenant's data, from the internal data network only (5432 is never published) | compromise case 3 |
| PostgreSQL superuser password `postgres-superuser-password` | the store; rendered file read by PostgreSQL once, for a new data directory | operator | as the application password | everything in the database, roles included | compromise case 3 |
| RabbitMQ application password `spring.rabbitmq.password` (and the derived `rabbitmq-application-password.conf`) | the store; rendered files read by the backend and, for a new broker volume, by RabbitMQ | operator | as the database passwords | publish to and consume from `hookrelay.*` on the data network: a forged notification is rejected unless it names an existing outbox row, and fan-out deduplicates by event; a consumed one delays fan-out until the outbox row is published again; notifications carry identifiers only | compromise case 4 |
| Backup credential `pgbackrest-repo1-azure-key` (step R8.5): a service SAS of the `hookrelay-backups` container, bound to a stored access policy | the store; rendered file, mounted into the `postgres` container as a Compose file secret (step R8.5; required) | operator | before the policy expires (at most 90 days), and at once on suspicion | read, overwrite and delete the backups (soft delete keeps deleted blobs 7 days); backups are encrypted with the cipher passphrase | [deploy/azure/README.md](../deploy/azure/README.md#10-storage-for-off-host-backups-beta) step 10; compromise case 8 |
| Backup cipher passphrase `pgbackrest-repo1-cipher-pass` (step R8.5) | the store; rendered file, mounted into the `postgres` container as a Compose file secret (step R8.5; required) | operator | on exposure: a new passphrase goes with a new pgBackRest repository at a new path (`HOOKRELAY_PGBACKREST_REPO_PATH`) | with the SAS: every backup, so the database contents and, with a master key, the endpoint secrets | [Rotating the backup cipher passphrase](#rotating-the-backup-cipher-passphrase-a-new-repository); compromise case 8 |
| Retired backup cipher passphrase `pgbackrest-repo1-cipher-pass.<old path>` (for example `pgbackrest-repo1-cipher-pass.hookrelay`) | the escrow store only, never rendered, while the old repository it opens still exists (including the 7 days of soft delete), then destroyed | maintainer | follows the passphrase | with a read credential of the container, every backup of the old repository | [Rotating the backup cipher passphrase](#rotating-the-backup-cipher-passphrase-a-new-repository) steps 2 and 9 |
| Keycloak database password `keycloak-db-password` (step A.1; 32 or more of `[A-Za-z0-9]`) and the derived `keycloak.conf` | the store; rendered file read by PostgreSQL's init script once and by `ensure-keycloak-database.sh` on every deployment (`ALTER ROLE keycloak ... PASSWORD`); `keycloak.conf` (`db-password=`, derived by `render-secrets.sh`, refused in the store) read by Keycloak at start | operator | on a trigger; paid production: every 90 days | read and write of database `keycloak` only (accounts, credential hashes, sessions, the realm's signing keys), from the data network only | [keycloak-operations.md](runbooks/keycloak-operations.md#actions) (database password rotation); compromise case 3 |
| Keycloak client secret `keycloak-dashboard-client-secret` (step A.1; 43 or more base64url characters) | the store; rendered file applied to client `hookrelay-dashboard` by `configure-realm.sh`; read by the dashboard (service `frontend`, step F.3) at start | operator | on a trigger; paid production: every 90 days | with a user's authorization code: that user's tokens (PKCE S256 and the exact redirect URI still apply); no access to other users | [keycloak-operations.md](runbooks/keycloak-operations.md#actions) (client-secret rotation) |
| Keycloak client secret `hookrelay.console.keycloak-admin.client-secret` (step A.1; 43 or more base64url characters) | the store; rendered file applied to client `hookrelay-backend-admin` by `configure-realm.sh`; mounted into the backend since step A.7 (`KeycloakAdminClient`: account deletion and the live claim lookup) | operator | on a trigger; paid production: every 90 days | Keycloak's Admin API for realm `hookrelay` users only (`manage-users`, `view-users`): create, change, disable or delete accounts and reset their credentials; no client, realm or master-realm access | [keycloak-operations.md](runbooks/keycloak-operations.md#actions) (client-secret rotation); [keycloak-outage.md](runbooks/keycloak-outage.md) |
| Keycloak SMTP password `keycloak-smtp-password` (optional; Keycloak's own Resend API key, question Q-A03; one Resend team for all environments, SMTP on the beta and staging only, D-A19 and D-A24) | the store when SMTP is enabled; rendered into the tmpfs secrets directory and mounted by `deploy/compose.smtp.yml` as Keycloak's vault file `/run/secrets/keycloak-vault/hookrelay_smtp-password` (AUTH_PLAN D-A22): the realm stores only the reference `${vault.smtp-password}`, so the key is in neither Keycloak's database nor `pg_dump`/pgBackRest backups | operator | on a trigger and with the provider's policy | sending email as the configured sender | [keycloak-operations.md](runbooks/keycloak-operations.md#actions) (SMTP settings) |
| Alertmanager SMTP password `alertmanager-smtp-password` (ADR-040; required on the beta host and in production, absent on the staging host): a Resend API key created for Alertmanager only (sending access, restricted to the notify domain) | the store; rendered file, mounted into the `alertmanager` container as a Compose file secret and read through `smtp_auth_password_file` | operator | on a trigger and with the provider's policy; revoke it in Resend on exposure (Keycloak's and the backend's keys are separate). Rotation: update the store, then `unlock.sh` (or `render-secrets.sh` and `deploy.sh`); `deploy.sh` recreates Alertmanager when its mounted file differs from the rendered one, in every mode (a `--recreate-*` one included), because a bind-mounted file secret keeps the old file; revoke the old key after the deployment | sending email as the notify domain through Resend; no read access to anything on the host | [deploy/README.md, Monitoring](../deploy/README.md#monitoring-adr-040) (Alertmanager secret rotation) |
| Dead man's switch ping URL `alertmanager-heartbeat-url` (ADR-040; required on the beta host and in production, absent on the staging host): the ping URL of the host's own Healthchecks.io check, whose path is the check's secret UUID (one line, `https://`, port 443, no credentials or query; the ping URL itself, not one of its signal URLs: no trailing `/`, `/fail`, `/start`, `/log` or exit status), and the derived `alertmanager-heartbeat-fail-url` (decision 47: the same URL with `/fail`, written by `render-secrets.sh`, refused in the store) | the store; rendered files, mounted into the `alertmanager` container as Compose file secrets and read at send time through `url_file` of the receivers `heartbeat` and `heartbeat-fail` (never in the rendered configuration; Alertmanager redacts the URL in its errors) | operator | on a trigger: create a new check or regenerate its URL in Healthchecks.io on exposure, update the store, render and redeploy (`render-secrets.sh` derives the `/fail` URL again; `deploy.sh` recreates Alertmanager when a mounted file differs, in every mode) | sending pings and failure signals to that one check, so a leaked URL can only hide an outage of this host's alert path (pings would keep it "up") or raise a false alarm; no access to anything on the host | [deploy/README.md, Dead man's switch](../deploy/README.md#dead-mans-switch-healthchecksio); [incident-response.md](runbooks/incident-response.md#dead-mans-switch-healthchecksio) |
| Grafana administrator password `grafana-admin-password` (ADR-040; required, 32 or more of `[A-Za-z0-9]`, different from every other password) | the store; rendered file, mounted into the `grafana` container (`GF_SECURITY_ADMIN_PASSWORD__FILE`), read when Grafana creates its database | operator | on a trigger: a recreate alone does not change it (Grafana applies the file only when it creates its database), and without a recreate the container still mounts the old file, so after rendering recreate Grafana, then run `grafana cli admin reset-admin-password --password-from-stdin` with the mounted file as standard input | read the metrics dashboards and change Grafana's own settings, reachable only through the SSH tunnel; no product data, no write access to Prometheus | [deploy/README.md, Monitoring](../deploy/README.md#monitoring-adr-040) (Grafana password rotation) |
| Backend Resend API key `resend-api-key` (optional; transactional email, [EMAIL_PLAN.md](EMAIL_PLAN.md); `re_` and 20 or more of `[A-Za-z0-9_]`) | the store when email is enabled (staging: `hookrelay.staging.enc.yaml`); rendered file mounted into the backend by `deploy/compose.email.yml` as `/run/secrets/hookrelay.notification.email.resend.api-key` | operator | on a trigger (suspected exposure, operator departure) and yearly; one key per environment, created with sending access restricted to the sending domain, never the key of Keycloak's or Alertmanager's SMTP password (`render-secrets.sh` and `deploy.sh` refuse either) | sending email as the sending domain (phishing in the product's name) and using up the Resend team's quota, which holds every environment's mail; no access to HookRelay data | [EMAIL_PLAN.md](EMAIL_PLAN.md) Sections 9.6 and 13.4 |
| Keycloak temporary administrator (master realm) | none at rest outside Keycloak's database: created for one procedure with `bootstrap-admin user` and deleted at its end | operator | every procedure | full control of Keycloak while it exists (reachable only through the SSH tunnel) | [keycloak-operations.md](runbooks/keycloak-operations.md#bootstrap-administrator) |
| Caddy ACME account key and certificate keys | the `caddy_data` volume on the host (`/data/caddy`) | operator | Caddy renews certificates by itself; account key only on exposure | revocation of the API's certificates (an outage), never issuance for a name the attacker cannot validate | compromise case 7 |
| Host age identity (an `AGE-SECRET-KEY-1...` identity file) | on no disk of the VM (ADR-025): created off the host and kept by the operator (password manager, or a file on an encrypted workstation disk); at each unlock it travels over SSH on standard input into a private 0600 tmpfs file, which `unlock.sh` deletes after the render | operator | on exposure, operator departure, and whenever it was found on a disk of the host | with the encrypted store (on the host and in the operations repository, history included): every secret in it | compromise case 5; loss: [host-unlock.md](runbooks/host-unlock.md) Action 4 |
| Maintainer age identity | the maintainer's password manager | maintainer | as the host identity | the live and the escrow store | compromise case 5 |
| CI: `NVD_API_KEY` | GitHub Actions secret | maintainer | on exposure (regenerate at nvd.nist.gov) | NVD API quota only | GitHub settings |
| CI: `GITHUB_TOKEN`; cosign keyless signing | issued per job by GitHub Actions, scoped by each workflow's `permissions` | GitHub | per job, nothing to rotate | the job's own permissions for the job's lifetime | not applicable |
| Local only: `.env` values (`SIGNING_ENCRYPTION_KEY`, `local_only_change_me` passwords including `KEYCLOAK_LOCAL_DB_PASSWORD`, the development API key, the Grafana admin password) | the developer's git-ignored `.env` | developer | whenever; never reused anywhere else | a laptop's synthetic data | [README.md](../README.md) local setup |

L-19 history: two intermediate commits of PR #16 (`aa3947e`, `30873a7`, reverted before merge)
logged the raw `X-Api-Key` of failed authentications. API keys used in any environment that ran
those builds are treated as exposed; the checklist is in
[secret-compromise.md](runbooks/secret-compromise.md#actions) (case 9).

## Environment matrix

| Environment | Store | Reaches the application as | Rotation | Key management |
|---|---|---|---|---|
| Local | the developer's `.env` (git-ignored) | environment variables of `docker-compose.yml`; a retired key as `HOOKRELAY_SIGNING_DECRYPTIONKEYS_<VERSION>` in an override file, or `SPRING_APPLICATION_JSON`; transactional email uses the capture provider, so no Resend key exists locally | whenever | none |
| Internal test | generated per run and discarded: the synthetic key of `application-test.yml`, random values in `verify-compose.py`; `verify-compose-prod.py --live` renders its random secrets with `render-secrets.sh --provider file` | Testcontainers properties, environment variables, or files as on the beta host | every run | none |
| Private beta | SOPS file encrypted with age, in the private operations repository (never this one) | after every boot `unlock.sh` (identity on standard input, `render-secrets.sh --provider sops`) renders the files into the tmpfs `HOOKRELAY_SECRETS_DIR`; Compose file secrets, `/run/secrets/<property>`, the `prod` profile's configuration tree | master key before the first paying customer and on every trigger; passwords on a trigger; backup SAS within 90 days; the rotation drill again in R9.2 | the master key is a file (ADR-025: KMS deferred, risk accepted) |
| Paid production | a vendor secret manager (on Azure: Key Vault), through a new `render-secrets.sh` provider using the vendor CLI | as the beta | database and broker passwords every 90 days, master or wrapping key yearly and on every incident | KMS envelope encryption of the endpoint secrets (ADR-025 target design) |
| Business-critical | as paid production | as paid production | as paid production, plus a quarterly rotation drill | HSM-backed KMS keys (Key Vault Managed HSM), two-person control of the KMS administrator role, audited key access |

## Injection contract (private beta)

```text
operations repository                       beta host (after every boot)                  backend container
hookrelay.prod.enc.yaml  --copy-->  /etc/hookrelay/hookrelay.prod.enc.yaml (ciphertext, OS disk)
(SOPS, age recipients)              unlock.sh, host identity on standard input over SSH
                                      -> /run/hookrelay/.unlock.XXXXXXXX/age.key (tmpfs, 0600, deleted after the render)
                                    render-secrets.sh --provider sops --age-key <that file>
                                    /run/hookrelay/secrets/ (HOOKRELAY_SECRETS_DIR, tmpfs, 0700)  --Compose secrets-->  /run/secrets/<name>
                                    deploy.sh (checks, then up)                           prod profile: optional:configtree:/run/secrets/
```

During a real restore, `scripts/backup/restore-host.sh` copies the two pgBackRest files of its
`--secrets-dir` (by default this directory) into `/run/hookrelay/.restore.XXXXXXXX/secrets` (the same
tmpfs, 0700 above 0755 with 0444 files for the uid-999 container) and deletes them on every exit; it
stores nothing else ([restore-from-backup.md](runbooks/restore-from-backup.md)). Before it copies
anything, `deploy/bin/check-secret-storage.py --path` must accept that work directory (tmpfs, no
unencrypted swap), and a work directory that a killed run left behind (SIGKILL, the OOM killer) is
deleted at the next start, under the deployment lock.

The files of `HOOKRELAY_SECRETS_DIR` are exactly the `secrets:` block of `deploy/compose.prod.yml`
(`scripts/test_render_secrets.py` compares them), plus the optional files that an overlay mounts
(`resend-api-key`, `deploy/compose.email.yml`) or a host script reads:

| File | Read by | Bound as | Mode |
|---|---|---|---|
| `hookrelay.signing.encryption-key` | backend | `hookrelay.signing.encryption-key` | 0444 |
| `hookrelay.signing.decryption-keys/` (directory, one file per retired version, usually empty) | backend | `hookrelay.signing.decryption-keys.<file name>` | directory 0555, files 0444 |
| `spring.datasource.password` | backend; PostgreSQL's init script, once | `spring.datasource.password` | 0444 |
| `spring.rabbitmq.password` | backend | `spring.rabbitmq.password` | 0444 |
| `postgres-superuser-password` | PostgreSQL (`POSTGRES_PASSWORD_FILE`), once | not a property | 0444 |
| `rabbitmq-application-password.conf` | RabbitMQ `conf.d`, once (derived: `default_pass = <spring.rabbitmq.password>`) | not a property | 0444 |
| `pgbackrest-repo1-azure-key`, `pgbackrest-repo1-cipher-pass` | pgBackRest in the `postgres` container (`deploy/postgres/render-pgbackrest.sh` writes its configuration to a tmpfs); `scripts/backup/pg-dump.sh --upload` reads the SAS | not properties | 0444 |
| `keycloak-db-password` | PostgreSQL's init script (`HOOKRELAY_KEYCLOAK_DB_PASSWORD_FILE`), once; `ensure-keycloak-database.sh` through `psql` in the `postgres` container | not a property | 0444 |
| `keycloak.conf` | Keycloak (`--config-file`; derived: `db-password=<keycloak-db-password>`) | not a property | 0444 |
| `keycloak-dashboard-client-secret` | the dashboard (service `frontend`, step F.3; `HOOKRELAY_OIDC_CLIENT_SECRET_FILE=/run/secrets/keycloak-dashboard-client-secret`, read once at start); `configure-realm.sh` on the host (piped to `kcadm.sh` on standard input) | not a property (the dashboard is not Spring) | 0444 |
| `hookrelay.console.keycloak-admin.client-secret` | backend (step A.7); `configure-realm.sh` on the host (piped to `kcadm.sh` on standard input) | `hookrelay.console.keycloak-admin.client-secret` | 0444 |
| `keycloak-smtp-password` (optional) | Keycloak's file vault through `deploy/compose.smtp.yml` when `KEYCLOAK_SMTP_ENABLED=true` (`configure-realm.sh` only checks that it exists) | not a property | 0444 |
| `alertmanager-smtp-password` (email mode only) | Alertmanager (`smtp_auth_password_file: /run/secrets/alertmanager-smtp-password`, ADR-040) | not a property | 0444 |
| `alertmanager-heartbeat-url` (email mode only) | Alertmanager (`url_file: /run/secrets/alertmanager-heartbeat-url` of the receiver `heartbeat`, ADR-040) | not a property | 0444 |
| `alertmanager-heartbeat-fail-url` (email mode only; derived: `<alertmanager-heartbeat-url>/fail`) | Alertmanager (`url_file: /run/secrets/alertmanager-heartbeat-fail-url` of the receiver `heartbeat-fail`, decision 47 of ADR-040) | not a property | 0444 |
| `grafana-admin-password` | Grafana (`GF_SECURITY_ADMIN_PASSWORD__FILE`), when it creates its database | not a property | 0444 |
| `resend-api-key` (optional) | backend, when `HOOKRELAY_EMAIL_ENABLED=true` (`deploy/compose.email.yml` mounts it; `deploy.sh` then requires it) | `hookrelay.notification.email.resend.api-key` | 0444 |

Every file is owned by root (render as root); `deploy/bin/deploy.sh` refuses anything else. The
files are 0444 inside the root-owned 0700 directory because Compose bind-mounts each into a
container that runs as its own non-root user (backend 10001, PostgreSQL 70, RabbitMQ 999, Keycloak 1000, Alertmanager 65534, Grafana 472) and
ignores `uid`, `gid` and `mode` of file secrets; one file, `spring.datasource.password`, has two
readers. The 0700 directory keeps every other host user out; inside a container only the files
mounted into it exist.

The signing key version is not a secret and not a file: it is `SIGNING_KEY_VERSION` in
`deploy/.env.prod`. A `hookrelay.signing.key-version` file would silently override it (precedence
below), so `render-secrets.sh` refuses one in the store. Keep the key and its label in step: a new
key always gets a new label, and `deploy.sh` refuses a label that is also a retired version.

### What the binding tests prove

`backend/src/test/java/com/hookrelay/security/SigningPropertiesBindingTest.java` starts a real
`SpringApplication` with the packaged `application.yml` and a replaced operating-system
environment, and establishes:

| Fact | Test |
|---|---|
| Files named `hookrelay.signing.encryption-key`, `hookrelay.signing.key-version` and `hookrelay.signing.decryption-keys.v1` in an imported configuration tree bind all three properties | `givenConfigTreeSecretFiles_whenEnvironmentLoads_thenSigningPropertiesBound` |
| A directory `hookrelay.signing.decryption-keys/` binds each file as a retired version, the name as written (`v0_legacy` included); one trailing newline is removed (`openssl rand -base64 32 > file` is fine); the service decrypts a ciphertext of the retired key | `givenConfigTreeKeyringDirectory_whenServiceStarts_thenEveryFileIsARetiredVersion` |
| A key-ring file name keeps its case, digits, dashes and underscores (`V2`, `Prod-2026`, `v0_legacy`, `1`, `_lead`), but a leading dash is dropped: the file `-lead` binds as version `lead`. `render-secrets.sh` and `deploy.sh` therefore require a version (and `SIGNING_KEY_VERSION`, which becomes a file name at the next rotation) to start with a letter or digit | `givenKeyringFileName_whenBoundFromConfigTree_thenOnlyALeadingDashIsDropped` |
| The environment-variable spelling of a retired key is `HOOKRELAY_SIGNING_DECRYPTIONKEYS_<VERSION>`: dots become underscores, the dash of `decryption-keys` is removed, upper case. `HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1` binds version `v1` | `givenEnvironmentVariableForDecryptionKey_whenEnvironmentLoads_thenKeyringContainsVersion` |
| Limitation: a variable lower-cases the version and reads every underscore as a level separator. `HOOKRELAY_SIGNING_DECRYPTIONKEYS_V0_LEGACY` binds the key `v0.legacy`, not `v0_legacy`, and the service then refuses to start (`Invalid or duplicate signing key version`, no key in the message). Versions injected through variables must be lower-case letters and digits; files only lose a leading dash (row above) | `givenUnderscoreVersionViaEnvironmentVariable_whenEnvironmentLoads_thenVersionNotBoundAsWritten`, `givenUnderscoreVersionViaEnvironmentVariable_whenServiceStarts_thenStartupFailsWithoutKeys` |
| Precedence: a relaxed environment variable (`HOOKRELAY_SIGNING_ENCRYPTIONKEY`, `HOOKRELAY_SIGNING_DECRYPTIONKEYS_V1`) outranks a configuration-tree file for the same property; map entries from both sources are merged | `givenConfigTreeAndEnvironmentBothPresent_whenEnvironmentLoads_thenEnvironmentVariableWins` |
| Precedence: a configuration-tree file outranks `application.yml`, and with it the placeholder variables `SIGNING_ENCRYPTION_KEY` and `SIGNING_KEY_VERSION` that only fill `application.yml`'s values | `givenConfigTreeFileAndApplicationYamlPlaceholderVariable_whenEnvironmentLoads_thenFileWins` |

Both precedence tests run twice: with the import as a default property and declared in a
profile-specific document, as `application-prod.yml` declares `optional:configtree:/run/secrets/`;
the order is the same. Operational consequences: on the beta host no `HOOKRELAY_SIGNING_*`
variable may exist (it would replace the rendered file without a trace, or override
`SIGNING_KEY_VERSION` and the `SIGNING_*_ON_STARTUP` switches), so rule `secret-in-environment`
refuses every such name in `deploy/compose.prod.yml` and in the running backend of the `--live`
smoke; and `SIGNING_KEY_VERSION` works because no version file exists. The YAML-map and `SPRING_APPLICATION_JSON` forms of ADR-010
remain proven by the same class.

## The secret store: SOPS with age (private beta)

- **Files.** The live store `hookrelay.prod.enc.yaml` and the escrow store
  `hookrelay.escrow.enc.yaml` live in a private operations repository, never in this one. Both are
  one flat YAML map whose keys are the store names of the inventory (the file names above, a
  retired key as `hookrelay.signing.decryption-keys.<version>`); SOPS encrypts every value and
  leaves the names readable. `rabbitmq-application-password.conf`, `keycloak.conf` and
  `alertmanager-heartbeat-fail-url` are not in the store: `render-secrets.sh` derives them (and
  refuses them in the store).
- **Recipients.** The live store is encrypted to two age recipients: the host identity (created off
  the host as a classic X25519 key, "Key type" below; kept by the operator, supplied only at an
  unlock; never stored on a disk of the VM) and the maintainer identity (in the maintainer's
  password manager, used on the maintainer's machine to edit the store). The
  escrow store is encrypted to the maintainer identity only, so a host compromise never exposes a
  retired key. Each is a separate key, so one can be revoked without the other
  (compromise case 5). A `.sops.yaml` in the operations repository fixes the recipients:

  ```yaml
  creation_rules:
    - path_regex: hookrelay\.prod\.enc\.yaml$
      age: <host-recipient>,<maintainer-recipient>
    - path_regex: hookrelay\.escrow\.enc\.yaml$
      age: <maintainer-recipient>
  ```

- **Key type: classic X25519.** The host identity and the identity of the encrypted dumps
  ([backup-restore.md](operations/backup-restore.md#first-setup-on-the-host), step 2) must be
  classic X25519 keys: an identity `AGE-SECRET-KEY-1...` and a recipient `age1` followed by 58
  characters. `unlock.sh` accepts only such an identity; the host's age 1.1.1, which encrypts the
  dumps, has no post-quantum recipient type (it takes `age1pq1...` for the recipient of a plugin
  `age-plugin-pq`, which HookRelay does not install); and `deploy.sh` accepts only such a dump
  recipient. age-keygen 1.4.0 and later create a post-quantum key (`AGE-SECRET-KEY-PQ-1...`,
  recipient `age1pq1...`) by default; `-pq=false` (age 1.3.0 and later) creates a classic one.
  Create each key off the host, on the machine that keeps it, on an encrypted disk:

  ```bash
  (umask 077 && age-keygen -pq=false -o hr-beta-host.agekey)   # or hr-beta-dumps.age.key
  age-keygen -y hr-beta-host.agekey                            # must start with age1, not age1pq1
  ```

  An age-keygen older than 1.3.0 has no `-pq` flag: it stops with `flag provided but not defined:
  -pq` and writes no file, so run it again without `-pq=false` (it creates a classic key). Check
  the result: `age-keygen -y` must print one recipient that starts with `age1` and not with
  `age1pq1` (a classic recipient has 62 characters, a post-quantum one about 1960); otherwise
  delete the file and create the key again. The age command 1.4.0 and later warns whenever it uses
  a classic key (for example when a dump is decrypted off the host); that is expected, see the
  limitation below. SOPS 3.13.3 itself would accept either type.

  **Known limitation (follow-up for the maintainer, not decided here).** Classic X25519 keys do
  not resist "harvest now, decrypt later": a copy of an encrypted dump or of a SOPS store
  (including every revision in the operations repository) taken today could be decrypted once a
  cryptographically relevant quantum computer exists. Moving to post-quantum keys needs age 1.3.0
  or later on the host (Ubuntu 24.04 ships 1.1.1) for the dumps, SOPS support (present since SOPS
  3.12.0, so in 3.13.3), and changes to the key-type checks: `deploy.sh`'s dump-recipient
  pattern and `unlock.sh`'s identity pattern, which both refuse post-quantum keys today
  (`check-secret-storage.py` already finds either identity type on a disk). Files encrypted before
  the move stay encrypted to the classic keys.

- **Editing.** On the maintainer's machine: `sops edit hookrelay.prod.enc.yaml` (the decrypted
  text exists only in SOPS's private temporary file and the editor). Generate values inside the
  editor (for example with vim's `:r !openssl rand -base64 32`); never echo them, paste them into a
  terminal or copy them through the clipboard. Commit the encrypted file, then copy it to the host:
  `install -m 0600 hookrelay.prod.enc.yaml /etc/hookrelay/hookrelay.prod.enc.yaml` (as root over
  SSH). The git history of the operations repository keeps every earlier revision, readable by any
  identity that was a recipient then: a key is destroyed only once it is removed from the stores
  and the recipients that could read those revisions are retired (rotation runbook step 7).
- **Tools on the host** (none is needed to build HookRelay):
  - `age` from Ubuntu 24.04 (`apt-get install age`, 1.1.1-1ubuntu0.24.04.3 from noble-security
    on 2026-12-04), for the encrypted logical dump (`scripts/backup/pg-dump.sh`) and restore drills.
    SOPS decrypts age by itself. The host identity is never generated on the host: create it on the
    workstation that will keep it, as a classic X25519 key ("Key type" above), and give the
    maintainer its recipient, `age-keygen -y hr-beta-host.agekey`.
  - SOPS 3.13.3 (2026-07-23), the static release binary, verified before installing:

    ```bash
    curl -fsSLO https://github.com/getsops/sops/releases/download/v3.13.3/sops-v3.13.3.linux.amd64 && \
      echo 'e5bec3346a873ae91d871550f3e698c1aad962aff462a080e40f25fde17fef6b  sops-v3.13.3.linux.amd64' | sha256sum --check && \
      install -m 0755 sops-v3.13.3.linux.amd64 /usr/local/bin/sops && \
      rm sops-v3.13.3.linux.amd64
    ```

    The checksum is the release's `sops-v3.13.3.checksums.txt`, whose Sigstore bundle was verified
    with cosign 3.1.6 against the identity
    `https://github.com/getsops/sops/.github/workflows/release.yml@refs/tags/v3.13.3` (issuer
    `https://token.actions.githubusercontent.com`) on 2026-12-04. The admission record, including
    the MPL-2.0 licence flag, is in
    [dependency-review.md](dependency-review.md#secret-store-tooling--2026-12-04-remediation-step-r84).
- **Rendering** always goes through `deploy/bin/unlock.sh`, the only path by which the host identity
  reaches the host: after every boot, and after every change of the store (run from the workstation
  that holds the identity; `hr-beta` is the beta host's SSH alias):

  ```bash
  # After a boot: render, deploy.sh, then every overdue scheduled job (docs/runbooks/host-unlock.md).
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hr-beta-host.agekey
  # The first deployment of a new host, before the backup stanza and the job units exist: start no job
  # yet; run host-state.py run-overdue once they do (deploy/README.md, Provisioning order, steps 5 and 9).
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --defer-overdue' < hr-beta-host.agekey
  # The --recreate-* forms are for a running, unlocked stack only: they start one service with --no-deps
  # and then need RabbitMQ and the backend. On a locked host (after a boot) the plain unlock above
  # starts every container with the new files.
  # After changing backend secrets (signing key, spring.datasource.password, spring.rabbitmq.password):
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --recreate-backend' < hr-beta-host.agekey
  # After changing PostgreSQL or backup secrets (pgbackrest-repo1-azure-key, pgbackrest-repo1-cipher-pass):
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --recreate-postgres' < hr-beta-host.agekey
  # After changing keycloak-db-password (step A.1; updates role keycloak's password, then recreates Keycloak):
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --recreate-keycloak' < hr-beta-host.agekey
  # When a runbook step must run between the render and the recreate (a new spring.rabbitmq.password
  # needs rabbitmqctl change_password first, runbooks/secret-compromise.md; RabbitMQ reads default_pass
  # only for a new volume): render only, then the runbook's steps and its deploy.sh --recreate-... on the host.
  ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey
  # After changing a Keycloak client secret or the SMTP password: render, then configure-realm.sh with a
  # temporary administrator (docs/runbooks/keycloak-operations.md), then redeploy the client that uses it.
  ```

  `unlock.sh` hands the identity file to `render-secrets.sh --provider sops`, which has no default
  identity: `--age-key` is required.

  The script checks everything before it writes: required names present, keys standard base64 of
  32 bytes, passwords of at least 32 letters or digits and the database passwords (application,
  superuser, Keycloak) different from each other, Keycloak client secrets of at least 43 base64url
  characters and different from each other, an SMTP password of at least 8 printable characters,
  retired versions of 1 to 32 of `[A-Za-z0-9_-]` starting with a letter or digit and not equal to
  the current key, a backup SAS scoped to one container with an expiry or policy, no unknown name,
  the source owned by root and closed to others (the SOPS file not writable by others, the age
  identity not readable by them), and a target outside any Git work tree. SOPS runs with an empty environment and home directory, so
  only the given age identity decrypts and no token or cloud credential of the operator's shell is
  visible to it (advisory GHSA-jgf3-f6rg-8x3h). The target is then updated in place, each file
  replaced atomically, and the directories keep their identity, which Docker's bind mounts need.
  It prints names only. `deploy.sh` checks the rendered files again before any container changes.
- **Where the files live**: in memory only (next section). The files never go into a backup that
  outlives the retired-key escrow (ADR-010); tmpfs is in no backup.
- **The `file` provider** reads a plain directory with one file per store name (owned by the caller,
  no group or other permission bits). It serves the tests (`scripts/test_render_secrets.py`, the
  `--live` smoke) and is the hand-off point for a vendor CLI that writes such a directory into a
  private tmpfs.

## Where the files live: tmpfs and the unlock

Decided by the maintainer on 2026-12-05 (ADR-025) and implemented by remediation step R8.4b: the
rendered secrets live in memory only, and the host's age identity on no disk of the VM. The encrypted
store stays on the OS disk; it is ciphertext, also encrypted to the maintainer's identity.

### The rules and their checks

`deploy/bin/check-secret-storage.py` enforces them twice: `unlock.sh` runs it before it reads the
identity (nothing is read or written when it refuses), and `deploy.sh` before any container changes
(`deploy.sh --check` included). It names each reason and never a value. Between deployments
`hookrelay-storage-check.timer` runs it every 15 minutes (`host-state.py check-storage`), so swap
turned on after the unlock is reported as `hookrelay_host_secret_storage_ok 0` and alert
`HookRelayHostSecretStorageUnsafe` (warning), not only at the next deployment; it reports, it does
not stop the stack. Pages swapped out before the check noticed stay a residual risk.

| Rule | How it is checked |
|---|---|
| `HOOKRELAY_SECRETS_DIR` is on tmpfs (the beta uses `/run/hookrelay/secrets`, on systemd's tmpfs `/run`; a boot empties it) | the path is resolved, symbolic links followed (a dangling one to where it points); a directory not created yet is judged by its nearest existing parent. Its mount is found as `findmnt --target` finds it: the device of the filesystem that holds the path (`st_dev` of `os.stat`) against the `major:minor` field of `/proc/self/mountinfo`, so a later mount over a parent directory, which hides a mount below it, is the one that counts; a device the table does not list is refused. Its filesystem type must be `tmpfs` |
| no unencrypted swap is active (tmpfs pages can be swapped out, which would put secrets and the identity on a disk) | every area of `/proc/swaps` must be zram (compressed RAM) without a writeback device (a partition entry `/dev/zramN` whose device number resolves through `/sys/dev/block` to that `zramN`, and whose `/sys/block/zramN` exists with `backing_dev` absent or `none`; a backing device receives idle and incompressible pages; the name alone, a swap file named so, or a missing sysfs directory is refused), or a swap partition or swap file whose block device is dm-crypt in an encrypting mode: the device-mapper UUID in `/sys/dev/block/<major>:<minor>/dm/uuid` starts with `CRYPT-LUKS1-`, `CRYPT-LUKS2-`, `CRYPT-PLAIN-`, `CRYPT-TCRYPT-` or `CRYPT-BITLK-` (cryptsetup's names), directly or below LVM, where every lower device must be encrypted, and whose table (`dmsetup table`, which prints no key) has only `crypt` segments with a real cipher: a `CRYPT-` UUID alone is no proof, because cryptsetup accepts `cipher_null` and a LUKS2 online reencryption maps part of the device as plaintext (`linear`) under the same UUID; a table that cannot be read is refused. Not accepted: `CRYPT-SUBDEV-` (the dm-integrity device below a LUKS2 device with integrity, which authenticates and does not encrypt), `CRYPT-VERITY-` and `CRYPT-INTEGRITY-`. A swap file is judged by the device of its filesystem (`st_dev`). Anything else, and a device that cannot be resolved, is refused. Azure's Ubuntu 24.04 image configures no swap, and `deploy/azure/cloud-init.yaml` cannot add one (`scripts/check-azure-host.py` admits only the reviewed top-level keys, neither `swap` nor `mounts`) |
| no age identity on a disk of the host | refused: a file at a path that earlier procedures documented or SOPS uses by default, `/etc/hookrelay/age.key` (R8.4), `/root/hookrelay-backup.age.key` (the dump-restore example of `keycloak-outage.md` before R8.4b) and SOPS's default `~/.config/sops/age/keys.txt` of root and of the operator account `deploy`; and any regular file under `/etc/hookrelay` that holds an age secret key (`AGE-SECRET-KEY-`, classic `AGE-SECRET-KEY-1...` and post-quantum `AGE-SECRET-KEY-PQ-1...`) |
| `render-secrets.sh --provider sops` has no default identity | `--age-key` is required; rule `secret-storage` of `scripts/verify-compose-prod.py` refuses a default, a secrets directory outside `/run/` in `deploy/.env.prod.example`, and the R8.4 disk paths anywhere under `deploy/` |

Rules for the operator that no script can check: never hibernate the VM (Azure's hibernation writes
the memory, and with it tmpfs, to the OS disk); keep kernel crash dumps off (`kdump-tools` is not
installed by `cloud-init.yaml`; do not install it); keep sudo's I/O logging off (`log_input`, and
session recording through `log_output` or a `sudo_logsrvd` server): with `log_input` sudo records
the standard input of `sudo unlock.sh`, the identity, under `/var/log/sudo-io` on the OS disk.
Ubuntu's sudoers enables neither. `check-secret-storage.py` looks for the logging of standard input
in `/etc/sudoers` and `/etc/sudoers.d`: `log_input` or `log_stdin` in a `Defaults` line (`log_stdin`
logs standard input when it is not a terminal, which is the unlock's case), and the `LOG_INPUT:` tag
of a user specification, continued lines joined (a heuristic, not a sudoers parser: an `@include`
of another file is not followed). Run by `deploy.sh` it warns. Run by `unlock.sh` it refuses: sudo
logs standard input as it relays it, so by then this unlock's identity is in the I/O log already;
the message says to turn the logging off, delete the I/O logs and replace the identity
([secret-compromise.md](runbooks/secret-compromise.md), case 5). Never copy the identity to the host by another way than `unlock.sh` (no `scp`, no
paste into a file); keep the workstation copy on an encrypted disk or in the password manager.

### The unlock

After every boot, from the workstation that holds the identity ([host-unlock.md](runbooks/host-unlock.md)):

```bash
ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hr-beta-host.agekey
```

`deploy/bin/unlock.sh` refuses a terminal on standard input (a typed identity would be echoed),
requires the caller to own `deploy/.env.prod` (root), runs the storage check on
`HOOKRELAY_SECRETS_DIR` before it creates or reads anything, takes the unlock lock
(`/run/hookrelay/unlock.lock`: one unlock at a time; a second one is refused until the first has
rendered) and then `deploy.sh`'s deployment lock (`/run/lock/hookrelay-deploy.lock`, refused while
a deployment runs, held until the render ended; `deploy.sh` takes it again for the deployment): a
render never replaces the files while a deployment starts containers that read them, and no
deployment starts while a render replaces them, which would leave containers on two generations
of the files. Between the render and the deployment another unlock may run whole; each deployment
still reads one complete render. It removes the identity and render directories that an unlock killed by SIGKILL or the OOM
killer left next to it (`.unlock.*`, `.render-secrets.*`), creates a private directory (0700) there
and checks that one too, copies standard input (at most 16 KiB) into a 0600 file there and checks
that it holds an age identity without printing it, renders with
`render-secrets.sh --provider sops --age-key <that file>`, deletes the file and releases the locks.
The rest no longer depends on the SSH session: `deploy/bin/unlock-deploy.sh` runs as the transient
unit `hookrelay-unlock-deploy.service` (`systemd-run`; `unlock.sh` follows its journal and waits for
it, and returns its result), so a session that drops in the middle of `compose up` does not leave
some services recreated and others not. It runs `deploy.sh`, which records the unlock
(`deploy/bin/host-state.py mark-unlocked`), and finally starts every scheduled job that is overdue
through its unit, one after another, waiting for each (`systemctl start hookrelay-job@<job>.service`;
[backup-restore.md](operations/backup-restore.md#schedules-private-beta-host)): all of it is in the
journal (`journalctl --unit hookrelay-unlock-deploy.service`), and a closed SSH session stops none
of it. Without systemd (tests) the phase runs in the session. A trap deletes the identity on
every exit, failures, interrupts and a closed SSH session (SIGHUP) included; only SIGKILL or a power
loss during the render leaves it, in tmpfs, until the next unlock removes it or the next boot.
The identity is never in a shell variable, an argument list, an environment or the output (it goes
from standard input to the file with `head`; sops gets only its path), tracing is off and core dumps
are disabled for the unlock and its children. Running it again on an unlocked host renders in place
and redeploys. `--recreate-backend`, `--recreate-postgres` and `--recreate-keycloak` pass through to
`deploy.sh` (on a running stack only; a locked host gets the plain unlock); `--render-only` stops
after the render for runbook steps that run before a recreate; `--defer-overdue` deploys but starts
no overdue job (the first deployment of a new host).

### After every boot the host is locked

Observed in step R8.4b on Docker Engine 29.10.1 with Compose 5.8.0 (Docker-in-Docker), with the
beta topology (`compose.prod.yml` with the smoke edge) started from secrets that `unlock.sh` had
rendered with the real SOPS 3.13.3 into a tmpfs, then "rebooted" by stopping Docker, dropping the
tmpfs and starting Docker again, once with the directory missing and once with it present but empty:

| Component | While the host is locked | Second layer: started without its files, outside Compose |
|---|---|---|
| Docker | Compose file secrets are bind mounts (`HostConfig.Mounts`, type `bind`). At daemon start the restart policy tries each container once; a container whose bind source is missing fails with `no such file or directory` and stays `Exited` (restart count 0, no retry within 90 s). Docker creates nothing under `/run/hookrelay`. `docker compose up` refuses at once: `bind source path does not exist` | not applicable |
| backend | not started | the production configuration guard refuses to start: `CFG-02 hookrelay.signing.encryption-key must be set; CFG-08 spring.datasource.password must be set; CFG-08 spring.rabbitmq.password must be set` |
| PostgreSQL | not started | archiving on (the beta's setting): `render-pgbackrest: missing secret file pgbackrest-repo1-cipher-pass`, exit before the server starts; archiving off: the official entrypoint fails reading `POSTGRES_PASSWORD_FILE` |
| RabbitMQ | not started | no check of its own: on a new volume it creates user `hookrelay` with RabbitMQ's default password `guest` (verified with 4.4.1). The file secret is therefore its guard, and rule `secret-files` of `scripts/verify-compose-prod.py` now requires the mount at `conf.d/30-hookrelay-application-password.conf`; on an existing volume the user already has its password |
| Keycloak | not started | `File specified via '--config-file' or '-cf' option does not exist` |
| Caddy | mounts no secret: starts, keeps its certificates, answers 503 without a body for the API (no ready backend) and 502 for the sign-in host; neither response carries the HSTS header | not applicable |
| scheduled jobs | refused by the precondition of `hookrelay-job@.service`: failed unit, a journal line naming the reason, `hookrelay_host_task_refusals_total` | not applicable |

No service starts with an empty or a default secret. The host counts as unlocked once a
`deploy.sh` of this boot succeeded with the files rendered; `host-state.py` keeps that state in
`/run/hookrelay/state` (gone at the next boot) and publishes it as `hookrelay_host_unlocked`
([observability.md](observability.md#host-lock-state); alert `HookRelayHostLocked`).

### Residual risks and alternatives

- While the host is unlocked, whoever controls it (root, the `docker` group, a container escape)
  reads the secrets in memory: ADR-025's residual risk is unchanged. What the decision removes is
  the copy in every snapshot and image of the OS disk.
- A memory image (hibernation, a crash dump, a hypervisor-level capture) holds the rendered
  secrets, and during a render the identity; the rules above keep the first two off.
- An unlock killed during the render (SIGKILL, the OOM killer) leaves at most the identity file and
  the decrypted work directory of `render-secrets.sh` in tmpfs, until the next unlock removes them
  under its lock or the next boot (or the Rollback of [host-unlock.md](runbooks/host-unlock.md#rollback));
  with bash 5.2 (Ubuntu 24.04) both are removed on SIGHUP, SIGINT and SIGTERM (`scripts/test_unlock.py`).
- Every boot is an outage until the unlock, and with the daily auto-shutdown (APPROVED 2026-12-08)
  every evening is one ([backup-restore.md](operations/backup-restore.md#schedules-private-beta-host)).
- Alternatives considered (step R8.4b E): systemd-creds or a secret sealed to the VM's vTPM (the VM
  is created with Trusted Launch) would unlock without the operator, which ADR-025 rejected: it
  protects against a copied disk, not against whoever can boot the VM. The identity in Azure Key
  Vault, read at boot through the VM's managed identity, needs Azure resources this step does not
  create and is ADR-025's paid-production target.

## Migrating a host deployed with the R8.4 procedure

A host set up with the R8.4 procedure has `/etc/hookrelay/secrets` and `/etc/hookrelay/age.key` on
its OS disk, so every snapshot or image of that disk taken since is secret material (ADR-025). The
migration is a maintainer procedure; step R8.4b documented it and did not run it (the beta VM was not
touched). It moves the storage first and rotates afterwards, so that each rotation follows its own
runbook with the new unlock path.

1. **Off the host** (maintainer's machine): create the new host identity where it will be kept,
   `(umask 077 && age-keygen -pq=false -o hr-beta-host.agekey)` (a classic X25519 key; leave out
   `-pq=false` on age older than 1.3.0, [Key type](#the-secret-store-sops-with-age-private-beta));
   in the operations repository replace the old host recipient in `.sops.yaml` with `age-keygen -y hr-beta-host.agekey`; run
   `sops updatekeys --yes hookrelay.prod.enc.yaml` and `sops rotate --in-place hookrelay.prod.enc.yaml`
   (a new data key: the old identity can still unwrap the data key of earlier revisions); commit.
2. **On the host**: stop the stack, put the new release in place and remove the old files:

   ```bash
   sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop
   sudo git -C /opt/hookrelay fetch --tags && sudo git -C /opt/hookrelay checkout vX.Y.Z   # a release with R8.4b
   sudo rm -rf /etc/hookrelay/secrets
   sudo shred --remove /etc/hookrelay/age.key
   # the dump identity of keycloak-outage.md's restore example before R8.4b, if it was created
   [ ! -e /root/hookrelay-backup.age.key ] || sudo shred --remove /root/hookrelay-backup.age.key
   # copies of secrets that the pre-R8.4b drill procedure put in a drill secrets directory on a disk
   # (deploy/azure/README.md step 10: the read-and-list SAS, the cipher passphrase, the application
   # password), and a SAS file created on the host; list them, then delete each drill directory found
   sudo find / /srv/hookrelay-data -xdev -path /srv/hookrelay-data/docker -prune -o -type f \
     \( -name 'pgbackrest-repo1-*' -o -name spring.datasource.password -o -name 'hookrelay-drill.sas' \) -print
   sudo rm -rf <each drill secrets directory and SAS file listed>
   ```

   Set `HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets` and `HOOKRELAY_DUMP_RECIPIENT` in
   `deploy/.env.prod`, copy the re-encrypted store to `/etc/hookrelay/hookrelay.prod.enc.yaml`
   (`install -m 0600`), and install the units of `deploy/systemd`
   ([deploy/README.md](../deploy/README.md#provisioning-order), step 9). `check-secret-storage.py`
   refuses the unlock while `/etc/hookrelay/age.key` or `/root/hookrelay-backup.age.key` exists; it
   does not search for drill directories elsewhere, which is why `find` lists them. A restore drill
   from now on keeps its directory in tmpfs (`/run/hookrelay/drill-secrets`). Deleting or shredding a file
   on a cloud disk does not remove it from snapshots or images taken before, and on a journaling
   filesystem over SSD-backed storage `shred` cannot guarantee that the blocks are overwritten: the
   earlier snapshots remain the exposure.
3. **Snapshots and images** (APPROVED 2026-12-08: delete them): list the snapshots, images and
   restore points of the OS disk taken since the R8.4 deployment (`az snapshot list`,
   `az image list`, `az restore-point collection list`), record the list (names and creation times,
   no content), then delete every one of them (`az snapshot delete`, `az image delete`,
   `az restore-point collection delete`) and list again to confirm that none is left. They are not
   kept or tagged instead: each holds the identity and every rendered secret of its time.
4. **Unlock and verify**: `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hr-beta-host.agekey`;
   then `findmnt -n -o FSTYPE --target /run/hookrelay/secrets` prints `tmpfs`, `sudo
   /opt/hookrelay/deploy/bin/host-state.py status` prints `host: unlocked`, and a `sudo reboot`
   followed by `curl -sk -o /dev/null -w '%{http_code}\n' https://<api host>/v1/endpoints` (503) and
   another unlock proves the locked boot on the real host (once the beta host check runs, disable
   it for that reboot as [host-unlock.md](runbooks/host-unlock.md#rollback) says).
5. **Rotate** what sat on the disk, each with its runbook and `unlock.sh --render-only` or
   `--recreate-...` where the runbook renders. The maintainer decided on 2026-12-08 (APPROVED) to
   rotate everything that sat on the OS disk, now, while the beta holds no customer data and each
   rotation is cheap:

| Secret | Decision (APPROVED 2026-12-08) | Procedure | Risk if it is not rotated |
|---|---|---|---|
| `hookrelay.signing.encryption-key` | rotate | [signing-master-key-rotation.md](runbooks/signing-master-key-rotation.md) (new version, re-encryption job) | with a snapshot of the OS disk and a copy of the database (a data-disk snapshot, or a backup with its passphrase, which sat on the same disk), every endpoint signing secret of that era; after a rotation the old key still opens copies taken before it, so endpoints that existed then rotate their secrets too (compromise case 2) |
| `spring.datasource.password`, `postgres-superuser-password` | rotate | [secret-compromise.md](runbooks/secret-compromise.md) case 3 | the database for anyone who also reaches the data network (5432 is never published) |
| `spring.rabbitmq.password` | rotate | secret-compromise.md case 4 | publish and consume on `hookrelay.*` from the data network |
| `keycloak-db-password` | rotate | [keycloak-operations.md](runbooks/keycloak-operations.md#actions) | database `keycloak` (accounts, credential hashes, the realm's signing keys) from the data network |
| `hookrelay.console.keycloak-admin.client-secret` | rotate | keycloak-operations.md | a client-credentials token of `hookrelay-backend-admin` (`manage-users`) from the sign-in host's public token endpoint: create, change or delete the realm's accounts |
| `keycloak-dashboard-client-secret` | rotate | keycloak-operations.md | with a user's authorization code, that user's tokens (PKCE S256 and the exact redirect URI still apply) |
| `pgbackrest-repo1-azure-key` (SAS) | rotate: new stored access policy, then delete the old one, which revokes the old token | [deploy/azure/README.md](../deploy/azure/README.md#10-storage-for-off-host-backups-beta) step 10, Rotation | read, overwrite and delete the backups until the policy expires (at most 90 days), from the VM's subnet or the admin address only (storage firewall) |
| `pgbackrest-repo1-cipher-pass` | rotate (APPROVED 2026-12-09), which means a new repository: a new path `HOOKRELAY_PGBACKREST_REPO_PATH` in the same container `hookrelay-backups` (no Azure change), the new passphrase and a fresh full backup. The old repository and its passphrase (escrowed under a retired name) stay restorable until the new repository has a verified full backup and a passing restore drill; then the old path's blobs and the retired passphrase are deleted. Rejected: deleting and recreating the repository (loses the backups from before the migration), a new container (an Azure change), not rotating | [Rotating the backup cipher passphrase](#rotating-the-backup-cipher-passphrase-a-new-repository) below | with the SAS (same disk, same snapshot) every backup of the old repository, so the database and, with the old master key, the endpoint secrets |
| `keycloak-smtp-password` | only if SMTP is enabled (staging verification windows; the beta once its SMTP is enabled); never in Keycloak's database or its backups (vault file, D-A22) | keycloak-operations.md | sending mail as the configured sender |
| the old host identity | retired by step 1 (recipient removed, new data key) | this section | earlier revisions of the store in the operations repository stay readable with it, which is why the values themselves rotate |

The Caddy ACME account key is not affected (the `caddy_data` volume lies on the data disk and was
never a rendered secret).

### Rotating the backup cipher passphrase: a new repository

pgBackRest encrypts a repository with one passphrase for its whole life, so a new passphrase needs a
new repository. The maintainer decided on 2026-12-09 to start it at a new path in the same
container, keep the old repository and its passphrase restorable until the new one is proven, and
only then delete both. The path is `HOOKRELAY_PGBACKREST_REPO_PATH` of `deploy/.env.prod` (empty or
unset: `/hookrelay`, the repository of every host deployed before the setting;
[configuration.md](configuration.md#beta-deployment-variables)). The SAS stays as it is: it covers
the whole container (rotating it is its own row above). The commands run on the maintainer's
machine, from the workstation that holds the host identity (`ssh hr-beta`), or from the admin
address that the storage firewall admits (`az`); `<storage-account>` is `HOOKRELAY_BACKUP_AZURE_ACCOUNT`.
The examples use `/hookrelay` as the old path and `/hookrelay-202612` as the new one.

**VERIFY BEFORE RUNNING** the `az storage` commands of steps 1, 5 and 8: they are not part of a
tested procedure. Check their options against `az storage blob list --help` and
`az storage blob delete-batch --help` of the installed CLI. Step 5 confirms that the blob names
of a repository start with its path without the leading slash, which step 8's deletion relies on.

1. **Record the current path, choose the new path, and check both sides.** Read
   `HOOKRELAY_PGBACKREST_REPO_PATH` from `deploy/.env.prod` before changing it (empty or absent
   means the initial path `/hookrelay`; on a later rotation it holds the current path, such as
   `/hookrelay-202612`). Keep both that raw `.env.prod` value (for step 7 rollback) and
   `<old-path-name>` (the active path without its leading `/`, replacing any inner `/` with `-`,
   e.g. `hookrelay` or `hookrelay-202612`, for steps 2, 8, and 9). Choose `/hookrelay-<yyyymm>` of
   the rotation's month: a sibling of the old path, never inside it (step 8 deletes everything
   under the old path), and never under `/logical`, where the dumps' lifecycle rule deletes blobs
   (`deploy.sh` refuses it). Its prefix must be empty, and the old repository must be healthy:

   ```bash
   ssh hr-beta "sudo sed -n 's/^HOOKRELAY_PGBACKREST_REPO_PATH=//p' /opt/hookrelay/deploy/.env.prod"
   az storage blob list --account-name <storage-account> --container-name hookrelay-backups --auth-mode key \
     --prefix hookrelay-202612/ --num-results '*' --query 'length(@)'      # 0
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh info'      # running host: the old repository's backups
   ```

   On a locked host (after a boot), PostgreSQL is down until step 4, so inspect `<old-path-name>/` in
   Azure or unlock first if you need `pgbackrest.sh info` beforehand. Note the oldest full backup
   of the old repository: from step 4 on pgBackRest no longer expires it, so step 8 must run
   before that backup is 28 days old, or the 35-day maximum backup lifetime of
   [backup-restore.md](operations/backup-restore.md#retention-and-encryption-rules) does not hold.
   Steps 4 to 6 take a few hours.
2. **Escrow the old passphrase, then replace it** (maintainer's machine). In
   `sops edit hookrelay.escrow.enc.yaml` add `pgbackrest-repo1-cipher-pass.<old-path-name>` (for
   example `pgbackrest-repo1-cipher-pass.hookrelay`): the store name, a dot and `<old-path-name>`
   (the old path without its leading slash and with inner slashes turned into dashes), as a retired
   signing key is `hookrelay.signing.decryption-keys.<version>`. Read the live value into the
   editor, never through the terminal or the clipboard: in vim
   `:r !sops decrypt --extract '["pgbackrest-repo1-cipher-pass"]' hookrelay.prod.enc.yaml`, then turn
   the line into `pgbackrest-repo1-cipher-pass.<old-path-name>: <that value>` and add a comment with
   today's date, the old path and "delete at step 9". The escrow store is encrypted to the
   maintainer identity only and never reaches the host; the live store cannot hold the retired
   passphrase, because `render-secrets.sh` refuses a name it does not know. Then, in
   `sops edit hookrelay.prod.enc.yaml`, replace the value of `pgbackrest-repo1-cipher-pass` with a
   new one generated in the editor (`:r !openssl rand -base64 48`). Commit both files and copy the
   live store to the host ([Editing](#the-secret-store-sops-with-age-private-beta)). Nothing is
   rendered yet: the host still runs on the old passphrase and the old path.
3. **Set the path** in `deploy/.env.prod` (a file made from an older example lacks the line, so it
   is appended cleanly onto its own line and read back), and let `deploy.sh` check it on a running
   host before anything changes:

   ```bash
   ssh hr-beta "sudo sed -i 's#^HOOKRELAY_PGBACKREST_REPO_PATH=.*\$#HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612#' /opt/hookrelay/deploy/.env.prod"
   ssh hr-beta "sudo grep -qx 'HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612' /opt/hookrelay/deploy/.env.prod || { printf '\nHOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612\n' | sudo tee -a /opt/hookrelay/deploy/.env.prod >/dev/null && sudo grep -qx 'HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612' /opt/hookrelay/deploy/.env.prod; }"
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh --check'          # running host only; see below on a locked host
   ```

   Leading `\n` in `printf` ensures a file missing a trailing newline does not join the setting onto
   the last line (`deploy.sh` ignores blank lines), and `sudo grep -qx` reads the standalone line
   back. The new path and the new passphrase must reach PostgreSQL in the same start, which step 4
   does: a path change with the old passphrase would create the new repository under the exposed
   one. On a **locked host** (`/run/hookrelay/secrets` is empty after a boot), `deploy.sh --check`
   validates the environment file first, including `HOOKRELAY_PGBACKREST_REPO_PATH`, and then stops
   at `check_secrets` on the missing rendered files: that failure is expected, and a refused path is
   reported before it. Do **not** render the new secrets here yet; step 4 renders them and runs
   `deploy.sh --check` again right after `--render-only`.
4. **Hold customer traffic and scheduled jobs, render secrets, check, and start PostgreSQL alone**
   (the new repository has no stanza yet). The writers of the PostgreSQL cluster are the backend
   and Keycloak, whose database lives in the same cluster: both stay stopped until the new
   repository holds a verified full backup. The API answers 503 and the sign-in host 502 for the
   whole hold (a few hours), so the beta host check would fail every run: first disable it
   (`gh workflow disable beta-host-check.yml`, or the Actions tab), and have the maintainer enable it
   again after the stack is back (`gh workflow enable beta-host-check.yml`; GitHub sends a
   re-enabled workflow's notifications to whoever re-enables it, [observability.md, Host lock
   state](observability.md#host-lock-state)).

   ```bash
   # Running host only (a locked host after boot already has host-state locked and backend and keycloak stopped):
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/host-state.py lock && sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml stop backend keycloak'
   # Both running and locked hosts:
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh --check'
   ssh hr-beta 'sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml up --detach --wait --wait-timeout 300 --no-deps --force-recreate postgres'
   ```

   Neither `unlock.sh --defer-overdue --recreate-postgres` (whose `smoke` check expects `backend` to
   answer 401) nor `unlock.sh --defer-overdue` on a locked host (which starts every container
   including `backend`) is used here, because both would let writes hit PostgreSQL before step 5's
   stanza and initial full backup exist. Locking `host-state` and keeping `backend` and `keycloak` stopped
   (`--no-deps` leaves them stopped while `postgres` is recreated) prevents writes and scheduled
   backup runs while PostgreSQL starts with
   `repo1-path=/hookrelay-202612` and the new passphrase; WAL archiving fails and retries safely
   until step 5 creates the stanza.
5. **Stanza, check, full backup and verification** of the new repository, on the host while
   `backend` and `keycloak` stay stopped and `host-state` is locked (direct `pgbackrest.sh` commands run while
   locked; `host-state.py run ...` refuses until unlocked):

   ```bash
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh stanza-create'
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh check'
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh backup full'
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh verify'
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh info'      # one full backup, WAL from it on
   az storage blob list --account-name <storage-account> --container-name hookrelay-backups --auth-mode key \
     --prefix hookrelay-202612/ --num-results '*' --query 'length(@)'          # now more than 0
   ```

   Before starting `backend` (so no concurrent writes change the archive end while step 6's `--latest`
   drill runs), capture the expected manifest on the host (`expected.manifest.json`):

   ```bash
   ssh hr-beta "sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T postgres psql -U postgres -d hookrelay -At -c 'SELECT pg_switch_wal()'"
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh check'
   ssh hr-beta 'sudo docker compose --env-file /opt/hookrelay/deploy/.env.prod -f /opt/hookrelay/deploy/compose.prod.yml exec -T postgres psql -U postgres -d hookrelay -At -f -' < scripts/backup/manifest.sql > expected.manifest.json
   ```

   Copy `expected.manifest.json` where step 6 runs (or capture it right on the host using
   `/opt/hookrelay/scripts/backup/manifest.sql`). The Azure list shows the new repository's blobs
   under `hookrelay-202612/`; `--prefix <old-path-name>/` still counts the old repository's. If the
   host is pre-customer (no writes arrive once `backend` starts), or once step 6 finishes, bring the
   stack back up, unlock `host-state`, and run any overdue jobs (or `host-state.py run backup-full`
   and `backup-verify` if you want fresh job-success stamps right away):

   ```bash
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/deploy.sh'
   ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/host-state.py run-overdue'
   ```

   If live customer traffic resumes at this point before step 6 finishes, drill with `--pitr` once
   a later transaction archives (`--lower` and `--upper`) instead of `--latest`.
6. **Restore drill against the new repository**: run the `--latest` drill of
   [backup-restore.md, The drill](operations/backup-restore.md#the-drill) with
   `--expected expected.manifest.json` (while `backend` is stopped or on an idle host; or `--pitr`
   once live writes resume) and the drill-only, read-only secrets directory
   ([Azure guide](../deploy/azure/README.md#10-storage-for-off-host-backups-beta) step 10; the
   passphrase it copies from `/run/hookrelay/secrets` is now the new one). The drill reads its
   repository settings from `deploy/.env.prod`, so it restores from the path the host writes to. It
   must report `PASS`; record the report's `status` and `rto_seconds` in the deployment log. With a
   wrong path the drill fails, because the old repository does not open with the new passphrase; it
   cannot pass against the old repository by mistake. (If `backend` and `keycloak` were kept stopped during the
   drill, run `deploy.sh` and `host-state.py run-overdue` now that the drill passed.)
7. **Rollback, possible until step 8.** The old repository is unchanged. If step 5 or 6 fails and
   cannot be fixed, put the retired value `pgbackrest-repo1-cipher-pass.<old-path-name>` back as
   `pgbackrest-repo1-cipher-pass` in the live store, copy the live store to the host as step 2 does,
   restore `HOOKRELAY_PGBACKREST_REPO_PATH` in `deploy/.env.prod` to the exact value recorded in step 1 (empty `HOOKRELAY_PGBACKREST_REPO_PATH=`
   when the old repository was the default `/hookrelay`, or e.g.
   `HOOKRELAY_PGBACKREST_REPO_PATH=/hookrelay-202612` if rotating from `/hookrelay-202612`), then
   repeat step 4 (`host-state.py lock` / `stop backend keycloak`, `unlock.sh --render-only`, `deploy.sh --check`,
   recreate `postgres`), run `pgbackrest.sh check`, `pgbackrest.sh backup full`, `pgbackrest.sh verify`,
   and bring the stack back up (`deploy.sh`, then `host-state.py run-overdue`). The old repository
   lacks the WAL archived to the new path in the meantime, so that new full backup is its first
   recoverable point after the switch.
8. **Delete the old repository**, only after steps 5 and 6 passed. The pattern matches `<old-path-name>/*`
   only (for example `hookrelay/*` after the first rotation, not `hookrelay-202612/*` and not
   `logical/`); check the dry run's list before the deletion:

   ```bash
   az storage blob delete-batch --account-name <storage-account> --source hookrelay-backups --auth-mode key \
     --pattern '<old-path-name>/*' --dryrun
   # IRREVERSIBLE once soft delete ends (7 days): deletes every backup of the old repository
   az storage blob delete-batch --account-name <storage-account> --source hookrelay-backups --auth-mode key \
     --pattern '<old-path-name>/*'
   az storage blob list --account-name <storage-account> --container-name hookrelay-backups --auth-mode key \
     --prefix <old-path-name>/ --num-results '*' --query 'length(@)'     # 0
   ssh hr-beta 'sudo /opt/hookrelay/scripts/backup/pgbackrest.sh check'  # the new repository is unaffected
   ```

   Soft delete keeps the deleted blobs 7 days ([inventory](#inventory), the backup credential's
   row); within that time `az storage blob undelete` can bring one back, and the 7 days count
   toward the 35-day maximum backup lifetime.
9. **Delete the retired passphrase** when the soft delete of step 8 has ended (7 days later): until
   then an undelete of the old repository is still possible, and it needs the passphrase; after
   that nothing of the old repository remains. In `sops edit hookrelay.escrow.enc.yaml` delete
   `pgbackrest-repo1-cipher-pass.<old-path-name>` and commit. Earlier revisions of the escrow store
   in the operations repository still hold it, readable by the maintainer identity only
   ([Editing](#the-secret-store-sops-with-age-private-beta)).

## Handling rules

- Values never appear in tickets, chat, commit messages, screenshots, shell history or command
  arguments. Commands in the runbooks read values from files through standard input: `psql`
  `\set` from a pipe for PostgreSQL (`ALTER ROLE ... PASSWORD :'name'` in a session that disables
  statement logging), `rabbitmqctl change_password <user>` with the password on standard input.
- Logs never carry key material, ciphertexts or passwords; `scripts/verify-compose.py` and
  `verify-compose-prod.py --live` assert it for every generated value, and so does the rotation
  drill. Keep `org.springframework.jdbc.core` at `WARN` or above (rule CFG-07): its `TRACE` output
  would print bound parameters, ciphertexts included.
- A secret that may have been exposed is rotated; it is never "probably fine".

## Verification record (2026-12-04)

| Check | Result |
|---|---|
| `SigningPropertiesBindingTest` (24 test invocations, 11 of them for this step's sources; a mutation that drops the imports turns all 7 configuration-tree cases red) | passed |
| `scripts/test_render_secrets.py` (file provider for real; SOPS provider against a stub) | passed |
| `render-secrets.sh --provider sops` with the real SOPS 3.13.3 binary and Ubuntu's age 1.1.1, as root in `ubuntu:24.04` | rendered root-owned 0700/0555/0444 files equal to the store; refused an identity that is not a recipient and an identity readable by others; no value printed |
| `scripts/verify-compose-prod.py --live` (secrets rendered by `render-secrets.sh`, one retired key in the key ring) | passed |
| Rotation drill of [the runbook](runbooks/signing-master-key-rotation.md), once on the local Compose stack and once on the `deploy/compose.prod.yml` topology, each with the R2.3 job, a canary delivery whose signature was verified, and the rollback tried once | passed (record in the runbook's Verification section) |

Step R8.4b (2026-12-07), all local; the beta VM was not touched:

| Check | Result |
|---|---|
| `scripts/test_check_secret_storage.py`, `scripts/test_unlock.py`, `scripts/test_host_state.py` (fake sops, fake Docker helpers, injected mount and swap tables, fake sysfs; also run on Ubuntu 24.04's bash 5.2 and Python 3.12 as an unprivileged user) | passed |
| `check-secret-storage.py` against a real Linux kernel (Docker Desktop's VM): tmpfs accepted, the container root (shiftfs) refused, a link from disk into tmpfs accepted, a link from tmpfs onto disk refused, an identity at `/etc/hookrelay/age.key` refused; the kernel has no swap, so the swap refusals are proven by the unit tests only | as described |
| `unlock.sh --render-only` with the real SOPS 3.13.3 (checksum of R8.4's verified checksum file) and age 1.3.2 (Alpine, inside the disposable Docker-in-Docker host), identity piped on standard input, store encrypted to two recipients | rendered 11 files (0444) into a 0700 tmpfs directory equal to the store; no identity or value printed; no identity left anywhere under `/run`, `/etc/hookrelay` or `/opt/hookrelay`; an identity that is not a recipient refused with nothing left behind |
| The beta topology from those files, rebooted twice (directory missing, directory empty) | see [After every boot the host is locked](#after-every-boot-the-host-is-locked); after a new unlock every service healthy again, the API 401 with HSTS |
