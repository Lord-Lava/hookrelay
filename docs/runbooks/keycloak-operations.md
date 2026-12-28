# Keycloak operations

Procedure runbook for the dashboard identity provider (step A.1 of
[AUTH_PLAN.md](../AUTH_PLAN.md), [ADR-028](../architecture.md#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes)):
the temporary administrator, the admin console through an SSH tunnel, realm changes, client-secret
and database-password rotation, SMTP, upgrades, marking a known user's email as verified where
SMTP is off, and account deletions that stay pending (step A.7,
[ADR-032](../architecture.md#adr-032-account-deletion-and-organization-deactivation)). The outage
procedure is [keycloak-outage.md](keycloak-outage.md).

Every command runs as root in `/opt/hookrelay` on the beta host. Keycloak has no published port and
no administrator between procedures: an administrator exists only for the duration of one procedure
and is deleted at its end. `kcadm.sh` runs inside the container with `--config /tmp/kcadm.config`
(the root file system is read-only; `/tmp` is a tmpfs that the container's user can always write to,
unlike `/opt/keycloak/data/tmp` after a restart up to v0.4.3) and the file is deleted afterwards. `exec -T` forwards
standard input, so the commands that need none get `</dev/null`. When
`KEYCLOAK_SMTP_ENABLED=true`, Compose commands that create containers (`up`) go through
`deploy/bin/deploy.sh`, which adds `deploy/compose.smtp.yml`; `exec`, `logs`, `stop`, `start` and
`run` work with the base file alone.

## Trigger

- First deployment of step A.1: `deploy/bin/deploy.sh` has started Keycloak with the realm import;
  the client secrets, service-account roles and the corrections of `configure-realm.sh` are not
  applied yet.
- A reviewed realm change (`deploy/keycloak/changes/`, [README](../../deploy/keycloak/changes/README.md)).
- Scheduled rotation of `keycloak-dashboard-client-secret`,
  `hookrelay.console.keycloak-admin.client-secret` or `keycloak-db-password`; after an exposure,
  [secret-compromise.md](secret-compromise.md) first.
- SMTP is enabled or its settings change (question Q-A03: Resend; allowed on the beta and staging,
  refused on production), or Keycloak's Resend key is rotated.
- A Keycloak release or security advisory (a Dependabot pull request on `deploy/keycloak/Dockerfile`).
- A beta user cannot finish email verification because SMTP is off there.
- Support needs the admin console (a locked-out user, a session to end).
- `HookRelayConsoleOffboardingStuck` (step A.9): an account deletion is stuck. The backend logs
  `Account deletion of user <id> is still pending seven days after its request` at ERROR (at most
  once per day per user) and `hookrelay_console_offboarding_stuck_total` increases; the alert
  fires on the first report and stays active while the reports continue (25-hour window), see
  [Stuck offboarding](#stuck-offboarding). A growing
  `hookrelay_console_keycloak_admin_requests_total{outcome="failure"}` is the earlier sign of the
  same cause; it has no alert of its own (deletions are rare, and every failed one retries every
  five minutes before it can become stuck).

## Severity

Planned procedures: no alert and no paging. `HookRelayConsoleOffboardingStuck` is a `warning`:
the user has already lost console access and every membership, but Keycloak still holds the
account and its address, so the deletion is not complete (act within the business day). A
Keycloak security advisory for a component reachable
from the sign-in host is a `warning` (patch within the business day), `critical` when it is
exploited in the wild. A rotation after an exposure follows the severity of
[secret-compromise.md](secret-compromise.md). Customers are affected only during the restart of a
procedure: sign-in and console use pause; ingestion and delivery do not depend on Keycloak.

## Diagnosis

State of the container, the database and the edge (all three should be `running` and `healthy`):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml ps keycloak postgres caddy
```

Keycloak's `healthy` is its readiness on the management port, database check included
(`deploy/compose.prod.yml`, amended 2026-12-15 after game day S-A2): three failed checks in a row,
at most 54 seconds after Keycloak loses its database, make it `unhealthy` (follow [keycloak-outage.md](keycloak-outage.md)), and a
start or restart has a 300-second start period, checked every 5 seconds, before failures count.
`docker compose up --wait` (deploy.sh) fails as soon as a container is `unhealthy`: a PostgreSQL
outage longer than about 30 seconds while Keycloak runs (a slow recreation of `postgres` in a
deployment included) can make Keycloak `unhealthy` until the database is back and the next check
passes; wait for `healthy` and run the deployment again (it is idempotent). Measured locally with
Keycloak 26.8.2 on 2026-12-15: a recreation of `postgres` with 6 seconds without the database left
Keycloak `healthy`; 60 seconds without it made Keycloak `unhealthy` after 61 seconds and `healthy`
again 10 seconds later, without a restart.

The image in use and the reference the deployment expects:

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml images keycloak
grep '^KEYCLOAK_IMAGE=' deploy/.env.prod
cat deploy/keycloak-image-digest.txt
```

Whether the realm was imported on the first start and skipped afterwards (the expected lines are
`Realm 'hookrelay' imported` once and `Realm 'hookrelay' already exists. Import skipped` on every
later start):

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml logs keycloak | grep -E "Realm 'hookrelay' (imported|already exists)"
```

The public discovery document (replace the example host with the deployment's sign-in host,
`HOOKRELAY_AUTH_HOST`):

```shell
curl -fsS https://auth.hookrelay.example/realms/hookrelay/.well-known/openid-configuration | python3 -c 'import json, sys; d = json.load(sys.stdin); print(d["issuer"], d["code_challenge_methods_supported"])'
```

Whether the private listener answers from the host (the SSH tunnel's target):

```shell
curl -s -o /dev/null -w '%{http_code}\n' http://172.30.0.30:8080/realms/hookrelay/.well-known/openid-configuration
```

The account-deletion side of the backend (step A.7): stuck reports in the alert's window, and the
outcomes of the Keycloak Admin REST API requests in the last hour (`failure` growing while
`success` stays flat is the admin client's credentials, roles or Keycloak itself):

```promql
sum(increase(hookrelay_console_offboarding_stuck_total[25h]))
sum by (outcome) (increase(hookrelay_console_keycloak_admin_requests_total[1h]))
```

## Actions

### Bootstrap administrator

Create a temporary master-realm administrator for one procedure. Keycloak must be stopped: the
command starts a short-lived Keycloak with the server's own options (`keycloak.conf` from the
secrets directory) on the same addresses, so the firewall rule for Keycloak's database address
applies. Keycloak prompts for the password; choose a random one and keep it only for this session.

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml stop keycloak
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml run --rm --no-deps keycloak \
  --config-file=/run/secrets/keycloak.conf bootstrap-admin user --optimized --username tmp-admin
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml start keycloak
```

`--config-file` comes before the subcommand (`kc.sh` refuses it after `bootstrap-admin`). Wait for
`healthy` in `ps`. At the end of the procedure, delete the administrator (it is marked temporary in
the console, but it does not expire):

```shell
dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
dc exec keycloak /opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config \
  --server http://localhost:8080 --realm master --user tmp-admin
id=$(dc exec -T keycloak /opt/keycloak/bin/kcadm.sh get users -r master -q username=tmp-admin -q exact=true \
  --fields id --format csv --noquotes --config /tmp/kcadm.config </dev/null | tr -d '\r')
dc exec -T keycloak /opt/keycloak/bin/kcadm.sh delete "users/$id" -r master --config /tmp/kcadm.config </dev/null
dc exec -T keycloak rm -f /tmp/kcadm.config </dev/null
```

### First configuration of the realm

After the first deployment (and after every client-secret rotation or SMTP change):

```shell
deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin
```

It sets both client secrets from the secrets directory, grants the service account of
`hookrelay-backend-admin` exactly `realm-management/manage-users` and `view-users`, disables direct
access grants on realm `hookrelay`'s `admin-cli`, removes `offline_access` from the default roles,
applies or clears the SMTP settings and gives realm `master` its frontend URL (next section). It is
idempotent and prints names, never values. Then delete the temporary administrator.

### Admin console through an SSH tunnel

The console is never published: Caddy answers 404 for `/admin/` and the master realm on the
sign-in host. On the host, check that the private listener answers and that realm `master` signs in
through the tunnel:

```shell
curl -fsS http://172.30.0.30:8080/realms/master/.well-known/openid-configuration | python3 -c 'import json, sys; print(json.load(sys.stdin)["issuer"])'
```

Expected: `http://localhost:8081/realms/master`. If it prints the public sign-in host, realm `master`
has no frontend URL yet (a host deployed before v0.4.3, or a new database): with the temporary
administrator, run `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin` once and check
again. Without it the console's page loads but its sign-in form does not: Keycloak sends the console's
sign-in to the frontend URL of its realm, which is the public host unless the realm has its own, and
`KC_HOSTNAME_ADMIN` does not change that (game day 3, R9.2-GD3-GA2-ADMIN-URL). Never open the master
realm in Caddy to work around it.

Then open the tunnel from the operator's machine, with the host's SSH address and the operator's
account:

```shell
ssh -N -L 8081:172.30.0.30:8080 operator@203.0.113.10
```

Open `http://localhost:8081/admin/master/console/` and sign in as the temporary administrator.
The port 8081 matters: `KC_HOSTNAME_ADMIN` and realm `master`'s frontend URL are both
`http://localhost:8081`, so the console's files, API calls and sign-in all use the tunnel. Realm
`hookrelay` has no frontend URL of its own: its pages and issuer stay on the public sign-in host.
Close the tunnel and delete the administrator when done.

Checked locally with Keycloak 26.8.4: `scripts/test_game_day_browser.py` signs in to the console in a
browser through a forwarded port, and the live smoke of `scripts/verify-compose-prod.py` checks both
realms' URLs. The sign-in through a real SSH tunnel to a host has not passed yet (it failed on staging
with v0.4.1, before this setting).

### Realm change

Follow [deploy/keycloak/changes/README.md](../../deploy/keycloak/changes/README.md): a reviewed,
idempotent `NNNN-<slug>.sh` script plus the matching edit of both realm files, checked by
`python3 scripts/check-keycloak-realm.py`. On the host, with a temporary administrator, run the new
scripts in sequence order. Never edit the realm in the console without a matching script.

### Client-secret rotation

The two client secrets have no dual-secret overlap in Keycloak's configuration: the overlap is the
access-token lifetime (300 s). Sign-ins and token refreshes of a client that still holds the old
secret fail from the moment Keycloak has the new one until the client is redeployed.

1. In the operations repository, `sops edit hookrelay.prod.enc.yaml` and replace
   `keycloak-dashboard-client-secret` and/or `hookrelay.console.keycloak-admin.client-secret` with
   `openssl rand -base64 48 | tr '+/' '-_' | tr -d '='` (64 base64url characters; render-secrets
   requires 43 or more). Copy the store to the host.
2. Render, from the workstation that holds the host identity (step R8.4b, [docs/secrets.md](../secrets.md#the-secret-store-sops-with-age-private-beta)):
   `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey`.
3. Create a temporary administrator, run `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin`,
   and immediately redeploy the clients that use the secret: the dashboard for
   `keycloak-dashboard-client-secret`, which reads its secret file once at start (step F.3:
   `deploy/bin/deploy.sh --recreate-frontend`, which checks the dashboard image against
   `frontend-image-digest.txt` through the scrubbed Compose environment and waits for `/healthz`;
   the recreate ends every dashboard session, and users sign in again through their Keycloak
   session), and the backend (`deploy/bin/deploy.sh --recreate-backend`) for
   `hookrelay.console.keycloak-admin.client-secret`.
4. Delete the temporary administrator.

### Database password rotation (`keycloak-db-password`)

1. `sops edit` the store: `keycloak-db-password` from `openssl rand -hex 32` (render-secrets accepts
   only 32 or more of `[A-Za-z0-9]`, so the value needs no quoting in SQL or in `keycloak.conf`).
2. Render as above; render-secrets also writes the derived `keycloak.conf`.
3. `deploy/bin/deploy.sh --recreate-keycloak`: it runs
   `deploy/postgres/bin/ensure-keycloak-database.sh` (`ALTER ROLE keycloak ... PASSWORD`, logging
   off for that session) and then recreates Keycloak, which reads `keycloak.conf` at start.
   Every other form of `deploy.sh` (a plain deployment, `--check`, `--recreate-backend`,
   `--recreate-postgres`) refuses before anything changes while the running Keycloak's mounted
   `keycloak.conf` differs from the rendered one: it would otherwise change role `keycloak`'s
   password under a Keycloak that keeps the old one, and Keycloak's new database connections would
   fail. The two files are compared through a pipe, never printed. A stopped Keycloak is not
   compared: Docker binds the rendered file again when the container starts.

### SMTP settings (Resend, question Q-A03)

Keycloak sends its identity emails (email verification, password reset) through Resend's SMTP relay
([AUTH_PLAN.md](../AUTH_PLAN.md) D-A19): `smtp.resend.com`, port 465 with implicit TLS (the relay and
port pinned in `deploy/bin/deploy.sh` and `deploy/keycloak/bin/configure-realm.sh`, D-A23), user `resend`, password Keycloak's own Resend API
key, the secret `keycloak-smtp-password`, which reaches Keycloak only as a vault file and never
enters its database (D-A22). Each component that sends email has its own Resend key; this one
belongs to Keycloak only, so revoking it stops nothing else.

**Where SMTP may run.** `deploy.sh` accepts `KEYCLOAK_SMTP_ENABLED=true` when
`HOOKRELAY_ENVIRONMENT` is `beta` or `staging` and refuses it for `production` until production has
the abuse controls of D-A19 (edge rate limits on the sign-in host in Caddy, or D-07's allowlist;
D-A24). `<env>` below is `beta` or `staging`; its sending domain is `notify.<env>.hook-relay.dev`
(production's will be `notify.hook-relay.dev`).

**Abuse risk on the beta and staging: Accepted (maintainer, 2026-12-12).** With SMTP on,
anyone who reaches the sign-in host can make Keycloak email an address of their choice along four
paths: (1) registration, which is open and not limited; (2) "Forgot password" for an existing
account, which Keycloak limits to one email per user every 30 seconds since 26.8.3 (it did not
throttle this path when the risk was accepted); (3) a verification resend, and (4) an email change
(`UPDATE_EMAIL` is enabled, and `/realms/hookrelay/*`, the account console included, is public
through Caddy): the last two are limited per user by the realm's 120 s cooldown (D-A26, Keycloak's
`emailResendCooldownSeconds`, default 30 s). Brute-force protection covers sign-in only, and
Keycloak's built-in reCAPTCHA is not used (it needs egress to Google and a new processor). Every path
spends the Resend team's rate limit and the domain's reputation. **One Resend team serves staging,
the beta and production** (D-A19): its limit of 10 requests per second and its daily and monthly
quota are shared by every environment and every key, so a staging verification window must stay
small (a handful of messages) and never run while the beta is in use for something time-bound. Watch
the Resend dashboard (Emails, Usage) after any burst; if registration is being abused, set
`KEYCLOAK_SMTP_ENABLED=false` (step 7 below) and revoke nothing else.

Staging runs SMTP only in a bounded verification window run by the operator (enable, test, disable,
delete the test account; below), never during R9.2 (decision P7: its test users are created with
`emailVerified=true` and SMTP stays off; extended by the maintainer on 2026-12-13 from the game day to
all of R9.2). The beta keeps `KEYCLOAK_SMTP_ENABLED=false`
until the operator opens its own window the same way; while it is `false`, registration stops at
"verify your email" and "Forgot password" is off (D-A20; a locked-out user:
[identity-operations.md](../identity-operations.md#resetting-a-users-password-or-authenticator)).

Prerequisites, all before the window:

- **The order of the environments (Accepted (maintainer, 2026-12-12)).** The key reaches Keycloak only as the
  file of its vault and never its database (D-A22, Accepted (maintainer, 2026-12-12)). Staging runs its
  verification window first, after R9.2 (P7), as the evidence; the beta enables SMTP only on v0.4.0
  or later and after that window passed.
- **On the beta host, the alert-email failure signal is proven** (maintainer decision 47, v0.3.1):
  Keycloak's SMTP shares the Resend team with alert email, so the beta keeps
  `KEYCLOAK_SMTP_ENABLED=false` until the proof of
  [deploy/README.md, Prove the failure signal on the beta host](../../deploy/README.md#prove-the-failure-signal-on-the-beta-host)
  is recorded. Staging sends no alert email and has no such proof.
- **The Trivy exception is approved.** `deploy.sh` refuses `KEYCLOAK_SMTP_ENABLED=true` while an
  entry of [deploy/keycloak/trivyignore.yaml](../../deploy/keycloak/trivyignore.yaml) says "Re-review
  before SMTP", "pending", "proposed", "not approved", "not yet approved" or "withdrawn", or mentions
  SMTP, egress, the Internet, outbound traffic, a relay or mail without the sentence "APPROVED by the
  maintainer on <date>." (a real date, not in the future), and names the entries; it also refuses a
  file outside its fixed layout (every entry `- id: <id>` with `purls` or `paths`, a block-scalar
  `statement: >-` and `expired_at`, nothing else). CVE-2026-91403 (the JDK's trust in eMudhra intermediates) was re-reviewed for SMTP and
  **approved by the maintainer on 2026-12-12**, after a CCADB check that found no eMudhra
  intermediate left uncovered (D-A21, [dependency-review.md](../dependency-review.md#keycloak-smtp-through-resend--2026-12-12-question-q-a03)).
  Editing that statement so that it loses the approval, or any new exception that mentions SMTP, egress,
  a relay or mail, closes the gate again until the maintainer approves it.
- **The host runs a Keycloak image with the trust edit of D-A21** (a release built from this
  `deploy/keycloak/Dockerfile`, deployed as in [Upgrade](#upgrade)). `configure-realm.sh` refuses
  to write the SMTP settings into an older image. Check the release's image on the host:

  ```shell
  python3 scripts/check-keycloak-trust.py --image "$(cat deploy/keycloak-image-digest.txt)"
  ```

- **The sending domain is verified in Resend** (Domains, `notify.<env>.hook-relay.dev`, status
  Verified), with these records in the `hook-relay.dev` zone at Name.com (Domain list, the domain,
  Manage DNS records). Copy every value from the domain's Records tab in Resend: the values below
  are the documented shape, not the values ([AUTH_PLAN.md](../AUTH_PLAN.md) Section 15). Name.com's
  Host field takes the name without the zone.

  | Type | Host at Name.com | Answer | Purpose |
  |---|---|---|---|
  | TXT | `resend._domainkey.notify.<env>` | `p=<DKIM public key from the Records tab>` | DKIM |
  | MX | `send.notify.<env>` | `<feedback-smtp host from the Records tab>`, priority `10` | Return-Path (bounces) |
  | TXT | `send.notify.<env>` | `v=spf1 include:<host from the Records tab> ~all` | SPF of the Return-Path |
  | TXT | `_dmarc.notify.<env>` | `v=DMARC1; p=none; rua=mailto:<monitored mailbox>` | DMARC (recommended by Resend; `p=none` first, `quarantine` once reports show passes) |

  A domain created after August 2026 may show CNAME records for `send.notify.<env>` and
  `rsend.notify.<env>` instead of the MX and SPF pair: add exactly what the Records tab shows.
  When the `rua` mailbox is not under `hook-relay.dev`, its domain must authorise the reports with
  a TXT record `notify.<env>.hook-relay.dev._report._dmarc.<that domain>` of value `v=DMARC1`
  (RFC 7489, section 7.1); without it receivers send no aggregate reports. Open and click tracking
  stay off for this domain (they rewrite the verification and reset links). From the workstation,
  every record must answer:

  ```shell
  for name in resend._domainkey.notify.<env> send.notify.<env> _dmarc.notify.<env>; do
    dig +short TXT "$name.hook-relay.dev"; done
  dig +short MX send.notify.<env>.hook-relay.dev
  ```

- **Keycloak's key is in the store.** The key is a "Sending access" key restricted to
  `notify.<env>.hook-relay.dev`. The environment's store in the operations repository is
  `hookrelay.staging.enc.yaml` for staging and `hookrelay.prod.enc.yaml` for the beta. Check there that
  it holds the key without printing it: the first command prints a byte count, the second
  `format ok`:

  ```shell
  store=hookrelay.staging.enc.yaml   # hookrelay.prod.enc.yaml for the beta
  sops decrypt --extract '["keycloak-smtp-password"]' "$store" | wc -c
  sops decrypt --extract '["keycloak-smtp-password"]' "$store" | grep -Eq '^re_[A-Za-z0-9_-]+$' && echo 'format ok'
  ```

The procedure (as root in `/opt/hookrelay` on the environment's host unless a step says otherwise;
the examples use staging, a bounded verification window, and say where the beta differs; the
`ssh` host names and `HR_STAGING_HOST_AGEKEY`, the local path of the staging host identity, are
those of the R9.2 staging procedure, and the beta's are those of the beta runbooks). Do not run it on
staging during R9.2 (P7).

1. Copy the store (ciphertext only) to the path the host's `unlock.sh` reads, its default
   `/etc/hookrelay/hookrelay.prod.enc.yaml` on staging as well, render it from the workstation
   (step R8.4b), and confirm the file is there without reading it (on the beta the store is already
   there: install the updated `hookrelay.prod.enc.yaml` the same way and render it):

   ```shell
   ssh hr-staging 'sudo install -m 0600 /dev/stdin /etc/hookrelay/hookrelay.prod.enc.yaml' < hookrelay.staging.enc.yaml
   ssh hr-staging 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < "$HR_STAGING_HOST_AGEKEY"
   ssh hr-staging 'sudo test -s /run/hookrelay/secrets/keycloak-smtp-password && echo present'
   ```

2. Set the SMTP values in `deploy/.env.prod` (none is a secret; an existing line is replaced, a
   missing one appended):

   ```shell
   set_setting() {
     if grep -q "^$1=" deploy/.env.prod; then sed -i -E "s|^$1=.*|$1=$2|" deploy/.env.prod
     else printf '%s=%s\n' "$1" "$2" >>deploy/.env.prod; fi
   }
   set_setting KEYCLOAK_SMTP_ENABLED true
   set_setting KEYCLOAK_SMTP_HOST smtp.resend.com
   set_setting KEYCLOAK_SMTP_PORT 465
   set_setting KEYCLOAK_SMTP_USER resend
   set_setting KEYCLOAK_SMTP_FROM no-reply@notify.staging.hook-relay.dev   # notify.beta... on the beta
   set_setting KEYCLOAK_SMTP_REPLY_TO ''
   deploy/bin/deploy.sh --check </dev/null
   ```

   `--check` must pass; it refuses SMTP on production or an unknown environment, an unapproved
   exception, another relay or a port other than 465, a sender or reply-to on a placeholder domain, and a
   sender that is not on the environment's own `notify.<env>.` domain. A monitored
   reply-to address may replace the empty one.

3. If this release changed the host firewall (D-A25 removed 587 from `from_kc_egress`), reload it
   first (deploy/README.md, Upgrades): `systemctl reload hookrelay-egress`. Then
   `deploy/bin/deploy.sh`: it adds `deploy/compose.smtp.yml` (network `kc-egress`, Keycloak at
   `172.32.0.30`, the vault file `/run/secrets/keycloak-vault/hookrelay_smtp-password`) and
   recreates Keycloak. Then `deploy/egress/verify-egress.sh`: the kc-egress lines must pass, every
   blocked probe `dropped` with `kc_egress_denied` growing (for the probe into `kc-egress`, Docker's own
   raw `PREROUTING` rule may have dropped the packets first; the line says so), ending with `Keycloak reaches its SMTP
   relay smtp.resend.com:465 through kc-egress`.
4. With a temporary administrator ([Bootstrap administrator](#bootstrap-administrator)),
   `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin`. It prints `the running Keycloak
   trusts no eMudhra root` and `SMTP server of realm hookrelay set to smtp.resend.com:465, implicit
   TLS (password: the vault reference ${vault.smtp-password}); forgot password on`, after `Verify
   Email and Update Email resend no sooner than 120 s after the last email of a user` (D-A26, on
   every run). Keep the temporary administrator until step 8.
5. Verify with a test mailbox you control (synthetic names only, never a customer's address):
   - On the environment's dashboard (`https://app.staging.hook-relay.dev` on staging), sign up with the test address. The verification email
     arrives from `HookRelay <no-reply@notify.<env>.hook-relay.dev>`; follow its link (valid 300 s,
     Keycloak's default) and finish the sign-up.
   - Sign out; on the sign-in page choose "Forgot Password?", enter the test address, and follow the
     reset link (also valid 300 s) to set a new password.
   - In both received messages, show the original headers: `Authentication-Results` must contain
     `spf=pass` (for `send.notify.<env>.hook-relay.dev`), `dkim=pass` with
     `header.d=notify.<env>.hook-relay.dev` and `dmarc=pass`.
   - Resend's Emails page lists both as delivered, and the API key's last use is now.
   - No sending error in Keycloak's log:

     ```shell
     dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
     dc logs keycloak --since 15m | grep -E 'EmailException|MessagingException|Failed to send email' || echo 'no mail errors'
     ```

   - Record the run (date, release, the two message IDs, the header results) in the deployment log.
     Resend's pages do not say whether a domain-restricted key is enforced on SMTP: not verified.
6. Delete the test account, the same day, on every environment: signed in as it, the dashboard's
   Account page, "Delete account" (`DELETE /v1/console/me`, step A.7; Keycloak's user is deleted
   within one retry interval). Then, with the temporary administrator, Keycloak lists no user with
   the test address (set `test_address` to the mailbox of step 5; the output must be `[ ]`):

   ```shell
   test_address='<test address of step 5>'
   dc exec -T keycloak /opt/keycloak/bin/kcadm.sh get users -r hookrelay -q "email=$test_address" -q exact=true \
     --fields id,username --config /tmp/kcadm.config </dev/null
   ```

7. Close the window (staging, the same day; on the beta only when the operator turns SMTP off
   again; otherwise go to step 8): `set_setting KEYCLOAK_SMTP_ENABLED false`, `deploy/bin/deploy.sh`
   (Keycloak is recreated without `kc-egress` and the vault file), and
   `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin` again: it prints `SMTP is off ...
   forgot password off`.
8. On every environment, delete `/tmp/kcadm.config` (`dc exec -T keycloak rm -f /tmp/kcadm.config`)
   and the temporary administrator ([Bootstrap administrator](#bootstrap-administrator)).

Changing a value (another sender): edit `deploy/.env.prod`, `deploy/bin/deploy.sh --check`, then
step 4. Another relay or port is a reviewed change of the pins `smtp_relay_host` and `smtp_relay_port` in
both scripts (and of the host policy for a port), never an `.env.prod` edit. Rotating the key: create the new key in Resend,
`sops edit "$store"` and replace `keycloak-smtp-password`, commit, then step 1
(copy, render) and `deploy/bin/deploy.sh --recreate-keycloak` (Keycloak reads the vault file when it
sends, but the container's bind mount is the file of its start). Send one verification email and
check, on Resend's API keys page, that the **new** key's last use is now and the old key's is not;
only then delete the old key in Resend. A store that never reached the host keeps the old key, and
that check catches it before the old key is deleted. After an exposure of the key, delete it in
Resend first ([secret-compromise.md](secret-compromise.md)): Keycloak's emails fail until the new
one is set.

### Mark a known user's email as verified where SMTP is off

**Accepted (maintainer, 2026-12-12)** (proposed in step A.1, 2026-12-05): for staging and the private beta only, an
operator may mark a user's email as verified when the user's control of the address was confirmed
out of band (for example the user wrote from that address to the support mailbox and the operator
replied there). Never on a user's request alone, never for an address the operator has not
confirmed, and never once SMTP is enabled. Record the user, the evidence and the operator in the
change ticket.

```shell
dc() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
dc exec keycloak /opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config \
  --server http://localhost:8080 --realm master --user tmp-admin
dc exec -T keycloak /opt/keycloak/bin/kcadm.sh get users -r hookrelay -q email=jane@example.com -q exact=true \
  --fields id,username,email,emailVerified,requiredActions --config /tmp/kcadm.config </dev/null
```

If exactly one user is listed and its `requiredActions` is `[ "VERIFY_EMAIL" ]`, set it verified
with that user's `id`; when other required actions are listed, keep them in the array:

```shell
dc exec -T keycloak /opt/keycloak/bin/kcadm.sh update users/d62af635-6023-419c-ac60-29cbc4072bd7 -r hookrelay \
  -s emailVerified=true -s 'requiredActions=[]' --config /tmp/kcadm.config </dev/null
dc exec -T keycloak rm -f /tmp/kcadm.config </dev/null
```

The user signs in again; the token's `email_verified` is `true`. Delete the temporary administrator.

### Stuck offboarding

An account deletion ends `DELETION_PENDING` when the backend could not reach Keycloak's Admin REST
API (step A.7): the user has no console access any more and is no longer a member of any
organization; `UserOffboardingJob` retries every `hookrelay.console.offboarding.retry-interval` (5
minutes) until Keycloak deletes the user, then anonymises the row. A deletion still pending seven
days after its request is "stuck". The backend never logs the address or a token; these
statements show the user IDs only.

The pending deletions, oldest first, and how long each has waited (read-only, in `psql` as in
[identity-operations.md](../identity-operations.md#conventions)):

```sql
SELECT id, deletion_requested_at, now() - deletion_requested_at AS pending_for,
       deletion_email_confirmed
FROM users
WHERE status = 'DELETION_PENDING'
ORDER BY deletion_requested_at, id
LIMIT 100;
```

How many are pending and how many are stuck:

```sql
SELECT count(*) AS pending,
       count(*) FILTER (WHERE deletion_requested_at <= now() - interval '7 days') AS stuck
FROM users
WHERE status = 'DELETION_PENDING';
```

The cause is almost always the admin client: the backend's WARN lines name the status code or the
exception class (`Keycloak token endpoint answered 401`: the secret in Keycloak and the mounted
file differ; `Keycloak admin API answered 403`: the service account lost `manage-users` or
`view-users`; `Keycloak admin request DELETE failed: ResourceAccessException`: Keycloak is down or
unreachable on the `edge` network, see [keycloak-outage.md](keycloak-outage.md)). A backend started
without the secret logs `hookrelay.console.keycloak-admin is not configured` once at start-up; the
production profile refuses to start that way (CFG-16).

1. Fix the cause: run `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin` with a
   temporary administrator (it restores the client's secret and its two roles), or rotate the
   secret (above) and redeploy the backend (`deploy/bin/deploy.sh --recreate-backend`).
2. Wait one retry interval. The job resumes on its own: each run reads at most 50 pending deletions,
   stops at the first Keycloak outage and continues after that user in the next run.
3. A user that Keycloak no longer has (deleted in the console, for example) is not stuck: the job's
   next run finalizes it (Keycloak's `404` counts as deleted). Never delete or edit the `users` row
   by hand; the audit log references it.

### Upgrade

1. Read the release notes and the upgrading guide of every release between the current and the
   new version (https://www.keycloak.org/docs/latest/upgrading/index.html): removed options, changed
   defaults (hostname, cookies, client scopes), database migrations, and the changes to the realm
   representation that `scripts/check-keycloak-realm.py` relies on.
2. The pull request changes the digest in both stages of `deploy/keycloak/Dockerfile` and the row
   in `docs/stack-versions.md`, and passes the E2E tests (`KeycloakRealmImportE2ETest`), the live
   smoke and the release workflow's Trivy gate.
3. Before deploying: a logical dump of database `keycloak` (`scripts/backup/pg-dump.sh`, which dumps
   it with the application database). Keycloak migrates its schema at the first start of the new
   version and cannot run an older version against a migrated schema.
4. Install the release's `keycloak-image-digest.txt` as `deploy/keycloak-image-digest.txt`
   (root-owned, 0644), set `KEYCLOAK_IMAGE` to the same reference, and run `deploy/bin/deploy.sh`.

## Verification

- `deploy/bin/deploy.sh` ends with `smoke passed: https://.../realms/hookrelay discovery 200 with
  S256; /admin/, /realms/master/ and /metrics 404 at the sign-in host`.
- `configure-realm.sh` prints `hookrelay-dashboard`, `hookrelay-backend-admin`, `admin-cli`,
  `default-roles-hookrelay` lines, then `realm master: frontend URL http://localhost:8081 (the admin
  console through the SSH tunnel); realm hookrelay keeps its public URL`, and exits 0; a second run gives
  the same output.
- After a deletion, `kcadm.sh get users -r master -q username=tmp-admin` lists nothing.
- After a password rotation, Keycloak is `healthy` and the discovery document answers.
- After an upgrade, `images keycloak` shows the new digest and the import line says
  `already exists. Import skipped`.
- After a stuck offboarding is fixed, the pending and stuck counts above fall to zero within two
  retry intervals for every user Keycloak can delete, and
  `hookrelay_console_keycloak_admin_requests_total{outcome="success"}` increases.
  `HookRelayConsoleOffboardingStuck` resolves 25 hours after the last stuck report; the SQL counts
  are the immediate check.

## Rollback

- Bootstrap administrator: delete it (above).
- Client-secret rotation: render the previous store version (`git` history of the operations
  repository), run `configure-realm.sh` and redeploy the clients.
- Database password: render the previous store version and run `deploy.sh --recreate-keycloak`.
- Frontend URL of realm `master`: a release older than v0.4.3 keeps the attribute in Keycloak's database.
  That is harmless: it concerns the console through the tunnel only, and nothing needs to be undone.
- SMTP: set `KEYCLOAK_SMTP_ENABLED=false`, deploy, run `configure-realm.sh` (it clears the realm's
  SMTP server and turns "Forgot password" off). Delete Keycloak's key in Resend if it is no longer
  needed; the DNS records can stay. Before checking out a release older than v0.4.0, also remove a
  `KEYCLOAK_SMTP_REPLY_TO` line from `deploy/.env.prod`: that release's `deploy.sh` refuses a setting
  its `.env.prod.example` does not list.
- Upgrade: stop Keycloak, restore the pre-upgrade dump of database `keycloak`
  ([keycloak-outage.md](keycloak-outage.md#actions), "Restore"), set `KEYCLOAK_IMAGE` and
  `deploy/keycloak-image-digest.txt` back, and deploy.
- Email marked verified by mistake: set `emailVerified=false` and `requiredActions=["VERIFY_EMAIL"]`
  for that user and end their sessions in the console.

## Escalation

Escalate to the HookRelay maintainer before any realm change that is not in a reviewed script,
before restoring database `keycloak`, and when an upgrade fails its start. Paging and contacts:
[incident-response.md](incident-response.md#alert-routing-and-paging).
