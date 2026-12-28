# Beta deployment

Remediation step R8.3 (decision D-13, rulings X-07, X-19 and X-20, [ADR-024](../docs/architecture.md#adr-024-beta-deployment-topology--hardened-single-host-compose-kubernetes-deferred)).
This directory is the private-beta deployment unit: one hardened Linux host running Docker Compose,
with Caddy terminating TLS, the application, PostgreSQL and RabbitMQ on internal networks, a host
nftables policy for egress and input, and file-based secrets. The local development stack is the
root `docker-compose.yml`; never use it on a shared host. Everything here is provider-neutral; the
provider-specific host setup (one Azure VM per environment, remediation step R8.3a) is
[azure/README.md](azure/README.md), which ends by handing off to the
[provisioning order](#provisioning-order) below.

**Status (2026-12-04):** verified in CI-equivalent runs on a developer machine, not yet on a beta
host. See [What is verified](#what-is-verified), the open maintainer decision on
[edge rate limiting](#edge-rate-limiting-decision-d-07-ruling-x-19) and the approved
[image scan exceptions](#image-scan-findings) before the first deployment.

## Contents

| Path | Purpose |
|---|---|
| `compose.prod.yml` | the production topology (services, networks, addresses, secrets, limits) |
| `.env.prod.example` | deployment variables, placeholders only; copied to `.env.prod` on the host |
| `caddy/Caddyfile`, `caddy/hookrelay-site.caddy` | the public edge: ACME TLS, security headers, body cap, slow-client timeouts, Actuator 404, forwarded-header hygiene, readiness-based routing |
| `caddy/snippets/edge-hardening.caddy`, `caddy/keycloak-site.caddy` | the shared edge snippets (headers, forwarded-header removal, redacted access log) and the sign-in site (step A.1) |
| `caddy/dashboard-site.caddy` | the dashboard site (step F.3): the shared headers with `Referrer-Policy: same-origin`, the body cap (1 KiB on `/invitations/stash*`, F.4), the proxy to `frontend:3000` with its `/healthz` health check, and its own redacted access log |
| `keycloak/` | Keycloak (step A.1, ADR-028): the optimized image's `Dockerfile`, the realm import template `realm/hookrelay-realm.json`, `bin/render-realm.py`, `bin/configure-realm.sh`, and the rule for later realm changes (`changes/README.md`) |
| `compose.smtp.yml` | overlay for `KEYCLOAK_SMTP_ENABLED=true` only (the beta and staging, never production; staging in bounded verification windows): network `kc-egress` for Keycloak's SMTP to Resend's relay and the vault file of its API key (question Q-A03) |
| `postgres/initdb/20-keycloak-database.sh`, `postgres/bin/ensure-keycloak-database.sh` | Keycloak's database and least-privilege role, on a new and on an existing data directory |
| `postgres/initdb/10-application-role.sh` | creates the non-superuser application role on a new data directory |
| `rabbitmq/20-hookrelay-application-user.conf` | the broker's application user: no management tag, permissions on `hookrelay.*` only |
| `egress/hookrelay-egress.nft` | the host firewall (`table inet hookrelay_egress`) |
| `egress/load-egress-policy.sh`, `egress/egress.conf.example` | loads the firewall with the host's SSH allowlist (and optional edge ranges) in one transaction |
| `egress/hookrelay-egress.service`, `egress/docker-requires-egress.conf` | systemd unit, and a Docker drop-in that refuses to start Docker without the firewall |
| `egress/verify-egress.sh` | proves the firewall at runtime on the host |
| `bin/deploy.sh` | checks, pulls by digest, starts, smoke-tests and records a release; `--recreate-backend`, `--recreate-frontend`, `--recreate-postgres` or `--recreate-keycloak` after a secrets-only change |
| `bin/render-secrets.sh` | renders `HOOKRELAY_SECRETS_DIR` from the SOPS store (or a plain directory) after checking every value and permission (remediation step R8.4, [docs/secrets.md](../docs/secrets.md)) |
| `bin/unlock.sh`, `bin/unlock-deploy.sh` | the unlock after every boot (step R8.4b, ADR-025): the host identity on standard input into a private tmpfs file, render, delete; then, detached from the SSH session as the transient unit `hookrelay-unlock-deploy.service`, `deploy.sh` and the overdue scheduled jobs ([host-unlock.md](../docs/runbooks/host-unlock.md)) |
| `bin/check-secret-storage.py` | refuses a secrets directory that is not on tmpfs, unencrypted swap and an age identity on disk; run by `unlock.sh` and `deploy.sh` |
| `bin/host-state.py`, `systemd/` | the host's lock state and its scheduled jobs: the boot unit, the job template that refuses to run while the host is locked, the five backup and export timers, and the textfile for the locked-state alert ([backup-restore.md](../docs/operations/backup-restore.md#schedules-private-beta-host)) |
| `trivyignore.yaml` | the approved, version-scoped and expiring Trivy exceptions for the deployed third-party images ([Image scan findings](#image-scan-findings)) |
| `compose.smoke.yml`, `caddy/Caddyfile.smoke` | CI only: loopback port and Caddy's internal CA instead of ACME |
| `staging-receiver/` | the publicly trusted HTTPS webhook receiver for staging and the R9.2 game day ([README](staging-receiver/README.md)) |
| `azure/` | the Azure host: manual setup with `az` commands and the VM's cloud-init file (remediation step R8.3a, [README](azure/README.md)) |
| `alerts/`, `observability/` | alert rules, Prometheus's configurations (`prometheus.yml` local, `prometheus.prod.yml` on the hosts), Alertmanager's routing (`alertmanager.yml`), Grafana's provisioning and dashboards (remediation step R6.3); on every host since ADR-040 ([Monitoring](#monitoring-adr-040)) |
| `observability/bin/render-alertmanager.py` | renders Alertmanager's configuration for the receiver mode of `.env.prod` (email, or private on staging) into `HOOKRELAY_RUNTIME_DIR` (ADR-040); `deploy.sh` runs it |
| `compose.alert-private.yml` | overlay for `HOOKRELAY_ALERT_RECEIVER=private`, the staging host only: Alertmanager without the email network and the SMTP secret (ADR-040) |

## Topology

| Network | Kind | Subnet, bridge | Members |
|---|---|---|---|
| `ingress` | bridge | `172.27.0.0/24`, `hr-ingress` | Caddy `.10`; the only published ports: 80/tcp, 443/tcp, 443/udp, on IPv4 only |
| `edge` | internal | `172.30.0.0/24`, `hr-edge` | Caddy `.10` to backend `.20`: API 8080, readiness on 9090; Caddy and backend to Keycloak `.30`: 8080; Caddy to the dashboard (`frontend`) `.40`: 3000; the dashboard to backend 8080 and Keycloak 8080 |
| `data` | internal | `172.29.0.0/24`, `hr-data` | PostgreSQL `.10`, RabbitMQ `.11`, backend `.20`, Keycloak `.12` |
| `egress` | bridge, IPv6 off | `172.28.0.0/24`, `hr-egress` | backend `.20` only: outbound webhooks, and with `compose.email.yml` the transactional email API (`api.resend.com`, TCP 443) |
| `backup` | bridge, IPv6 off | `172.31.0.0/24`, `hr-backup` | PostgreSQL `.10` only: Azure Blob Storage backups over TCP 443 |
| `kc-egress` | bridge, IPv6 off; only with `compose.smtp.yml` | `172.32.0.0/24`, `hr-kc-egress` | Keycloak `.30` only: SMTP submission (TCP 465, implicit TLS) |
| `obs` | internal | `172.33.0.0/24`, `hr-obs` | Prometheus `.10`, Alertmanager `.20`, Grafana `.30` (ADR-040); Prometheus also on `edge` `.50` and `data` `.50` for its two scrapes |
| `alert-egress` | bridge, IPv6 off; not with `compose.alert-private.yml` | `172.34.0.0/24`, `hr-alert-egress` | Alertmanager `.20` only: the configured SMTP relay of the alert email, and the dead man's switch's HTTPS (Healthchecks.io) |

- Nothing but Caddy publishes a port, and Caddy publishes on IPv4 only (`host_ip: 0.0.0.0`):
  otherwise Docker would also listen on `[::]` through `docker-proxy`, a path into Caddy that
  bypasses Docker's DNAT. The backend's management port 9090 (health, Prometheus, info; no
  authentication, ADR-022) has no host binding; on `edge` the host firewall lets only Caddy's
  readiness probe open it (a deviation from the plan's "Caddy to backend:8080", recorded in
  ADR-024 for sign-off), and inside the backend container the image's health check uses it.
  PostgreSQL 5432 and RabbitMQ 5672/15672 are on `data` only.
- Every container runs with a read-only root filesystem, no Linux capability, `no-new-privileges`,
  a memory and process limit, bounded `json-file` logs and a restart policy (which restarts a
  container after a crash, but not after a boot: the secrets are gone until the unlock, see
  [Unlock after every boot](#unlock-after-every-boot)), as a non-root user:
  backend `10001` (the image), Caddy `10002` (binding 80/443 through the namespaced sysctl
  `net.ipv4.ip_unprivileged_port_start`), PostgreSQL `70`, RabbitMQ `999`, Keycloak `1000`, the
  dashboard `1000`, Prometheus and Alertmanager `65534` and Grafana `472` (the images' own users, so
  their entrypoints need no capability). The monitoring services also have CPU limits (ADR-040), and
  Caddy has half a CPU at most: it confines a CPU-exhaustion attack on the TLS handshake
  (CVE-2026-97044, `docs/dependency-review.md`, "Image advisories of 2026-12-16") to the edge.
- The backend runs the `prod` profile (`docs/configuration.md`); its production configuration guard
  refuses unsafe settings before it touches the database. `stop_grace_period` is 30 s, above the
  20 s shutdown phase.
- PostgreSQL is healthy only when its permanent server answers `SELECT 1` over TCP on
  127.0.0.1:5432 (`psql` inside the container, initdb's trust rule for loopback), and the backend
  starts only then (`depends_on: service_healthy`). On an empty volume the official entrypoint first
  runs `postgres/initdb/` on a temporary server that listens only on the Unix socket; the socket
  check of v0.1.0 (`pg_isready` without `-h`) reported that server ready. `scripts/verify-compose-prod.py`
  enforces the TCP check (rule `postgres-readiness`) and proves it against a held initialisation
  (`live-readiness-not-init-server`).
- PostgreSQL runs with `shared_buffers=256MB`, `checkpoint_timeout=15min` and `max_wal_size=4GB`
  (decision 530, [backup-restore.md](../docs/operations/backup-restore.md#memory-and-checkpoint-settings)).
  Recovery after a crash can take minutes, so its health check has a start period of 300 s, and a clean
  stop gets 120 s for the last checkpoint.
- PostgreSQL logs slow statements (1 s) and lock waits without bound parameter values. The
  application connects as `hookrelay`, a non-superuser that owns the `hookrelay` database and runs
  the Flyway migrations; the superuser `postgres` is for operators only. RabbitMQ creates only the
  application user `hookrelay` (no guest, no management tag, permissions on `^hookrelay\.`).
- Caddy (2.11.9, digest-pinned) obtains a Let's Encrypt certificate for `HOOKRELAY_PUBLIC_HOST`,
  sends HSTS, `nosniff` and `no-referrer`, removes `Server` and `Via`, caps request bodies at 1 MB,
  applies slow-client timeouts (headers 5 s, body 10 s, idle 2 min) and a 16 KB header cap, answers
  404 for `/actuator` and `/actuator/*`, and proxies only to `backend:8080`. It replaces
  `X-Forwarded-For`, `-Proto` and `-Host` and deletes every other forwarded header a client could
  send (`X-Forwarded-Prefix`, `-Port`, `-Ssl`, `Forwarded`, `X-Real-IP`), because the `prod` profile
  trusts forwarded headers. It routes only to a ready backend (readiness on 9090, every 5 s); with no
  ready backend it answers 503 itself with the API's database problem document, `Retry-After: 2` and
  `Cache-Control: no-store` (the `handle_errors 503` route of `hookrelay-site.caddy`, R9.2-D2), while a
  503 of the backend passes through unchanged and its own 413, 502 and 504 stay body-less but carry
  the edge headers (a header-only `handle_errors 413 502 504` route: error routes start without the
  main route's headers). Its
  access log deletes `X-Api-Key`, `Authorization`, `Proxy-Authorization` and cookies, and replaces
  credential query values (Keycloak's action tokens, `id_token_hint` and the others listed in
  `snippets/edge-hardening.caddy`) with `REDACTED`. Its global logger `edge-errors` (both
  Caddyfiles), which writes Caddy's error entry of a failed proxy request with the request's URI and
  headers whenever an upstream is down, deletes the same headers and the `Referer` and replaces every
  query value either site's access log redacts (PR #53 review); the default logger leaves those
  entries to it and carries the same redaction. The error routes of the API site make Caddy log
  every error of the server at DEBUG, so `edge-errors` takes the `http.log.error` namespace at
  DEBUG; its entries therefore show `"level":"debug"`, and they include the request-body-cap 413s. Its admin API is off: a configuration change is a container restart.
- The dashboard (step F.3, [Dashboard](#dashboard-step-f3)) is the container `frontend`: the
  Next.js server of `frontend/`, on `edge` only (`.40`), reachable only from Caddy's dashboard site
  `HOOKRELAY_DASHBOARD_HOST`. Nothing waits for it, and the API and sign-in hosts work without it.

### Host firewall

`egress/hookrelay-egress.nft` (table `inet hookrelay_egress`) keys on the bridge names, subnets and
addresses above; change both together (`scripts/verify-compose-prod.py` checks they agree).

| From | Allowed | Everything else |
|---|---|---|
| `hr-egress` (backend) | replies; TCP 443 to public addresses | dropped and counted: special-purpose IPv4 ranges (private, loopback, link-local and the 169.254.169.254 metadata service, CGNAT, documentation, multicast, reserved), the Azure platform address 168.63.129.16, other ports, all IPv6 |
| `hr-data` | backend to PostgreSQL 5432 and AMQP 5672; Keycloak (`.12`) to PostgreSQL 5432; Prometheus (`.50`) to RabbitMQ's metrics 15692; replies | dropped: PostgreSQL and RabbitMQ open nothing; the backend reaches nothing else (15672 included); Keycloak and Prometheus reach nothing else |
| `hr-backup` | replies; PostgreSQL (`172.31.0.10`) outbound TCP 443 to public addresses (or `HOOKRELAY_BACKUP_EGRESS_V4` when pinned) | dropped and counted (`backup_denied`): bogons/metadata, platform `168.63.129.16`, other ports, IPv6, any non-PostgreSQL source, and every new inbound connection into `hr-backup` |
| `hr-restore` (`172.35.0.0/24`, the network `hookrelay-restore`, only while `scripts/backup/restore-host.sh` or `restore-drill.sh` runs) | replies; the containers of that restore among themselves; TCP 443 to public addresses (or `HOOKRELAY_BACKUP_EGRESS_V4` when pinned), as from `hr-backup`: these containers hold the backup secrets and read WAL from the repository | dropped and counted (`restore_denied`): bogons/metadata, platform `168.63.129.16`, other ports, IPv6, any source outside the subnet, and every new inbound connection into `hr-restore` |
| `hr-edge` | Caddy to backend 8080 and 9090; Prometheus (`.50`) to backend 9090 only; Caddy, backend and frontend (`.40`) to Keycloak 8080 (the backend and the dashboard by the edge-only alias `keycloak-edge`: the service name `keycloak` resolves to Keycloak's `data` address, which `hr-data` drops); Caddy to the dashboard 3000; the dashboard to backend 8080 (never 9090); replies | dropped and counted (`edge_denied`), Keycloak's management port 9000 and the backend's 9090 from the dashboard included |
| `hr-kc-egress` (with `compose.smtp.yml`) | replies; Keycloak (`172.32.0.30`) TCP 465 to public addresses | dropped and counted (`kc_egress_denied`): bogons/metadata, platform address, other ports, IPv6, other sources, every new inbound connection |
| `hr-obs` (ADR-040) | Prometheus (`.10`) to Alertmanager 9093; Grafana (`.30`) to Prometheus 9090; replies | dropped and counted (`obs_denied`), IPv6 included, and every new connection into `hr-obs` from another bridge; nothing reaches the Internet (internal network) |
| `hr-alert-egress` (ADR-040) | replies; Alertmanager (`172.34.0.20`) to public addresses on the one SMTP port of `HOOKRELAY_ALERT_SMTP_PORT` (465 or 587), like Keycloak on `hr-kc-egress`; with the optional `HOOKRELAY_ALERT_SMTP_V4`, only those addresses; with `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` also TCP 443 to public addresses (the dead man's switch); both filled by the loader from `egress.conf` | dropped and counted (`alert_egress_denied`): everything without the port or the setting, bogons/metadata (also on the SMTP port and on 443), the platform address, other ports (the other SMTP port included), IPv6, other sources, every new inbound connection |
| `hr-ingress` (Caddy) | replies; TCP 80 and 443 to public addresses (ACME) | dropped |
| new connections to Caddy, on the forward and on the input path (edge admission) | every client; with `HOOKRELAY_EDGE_SOURCES_V4` set, only those IPv4 ranges | dropped and counted (`edge_admission_denied`), every IPv6 client included |
| host input | loopback, replies, essential ICMP/ICMPv6, DHCP replies, SSH from `HOOKRELAY_SSH_ALLOW_V4/_V6`, 80 and 443 after the edge admission | dropped and counted |

- SSRF is enforced twice: the application validates and pins every destination (public address,
  HTTPS on 443, ADR-026), and the host drops anything else independently of the JVM (G13).
- Clients reach Caddy on two paths: Docker's DNAT forwards IPv4 clients to `172.27.0.10` (the
  forward chain), and Docker's host listener `docker-proxy` relays the rest (the input chain).
  Both jump to the chain `edge_admission` before 80/443 is accepted, so the edge admission holds on
  every path; with Caddy published on IPv4 only there is no IPv6 path at all.
- Name resolution needs no forwarded DNS: Docker's embedded resolver queries the host's own
  resolvers from the host's namespace. Only a Docker `dns` override is queried from the container,
  and then its servers must be named in `HOOKRELAY_DNS_RESOLVERS_V4` (the loader refuses to start
  otherwise). Verified with Docker Engine 29.10.1.
- The data and edge rules need bridged traffic to pass the IP hooks; the loader loads
  `br_netfilter` and sets `net.bridge.bridge-nf-call-iptables=1`.
- IPv6-only webhook destinations are unreachable in the beta (the egress network has no IPv6); they
  fail as connection errors and retry like any transport failure. Extend the IPv6 rules
  (`bogons_v6` is ready) before enabling IPv6 on `egress`.
- The forward chain runs at priority -10, before Docker's chains: its drops are final, its accepts
  leave Docker's own rules in force. Docker must use its default firewall backend (iptables through
  `iptables-nft` on Ubuntu 24.04; `docker info` prints it as `Firewall Backend`).
- Docker Engine 28 or later is load-bearing: Docker's own rules (raw `PREROUTING` and
  `DOCKER-INTERNAL`) drop connections that a neighbour on the host's network routes directly to a
  container address on `hr-egress`, `hr-edge` or `hr-data`; the host policy does not repeat that
  (verified in review with Engine 29.10.1). Since Engine 28.2 the raw rules also drop connections from
  another bridge to a container of `hr-kc-egress` or `hr-alert-egress`, before the policy's own drop and
  its counter (seen on the beta host with 29.10.1 on 2026-12-28); `verify-egress.sh` accepts either, and says which one it was.
- The systemd unit loads the policy before the network comes up and before Docker; the drop-in makes
  Docker refuse to start while the table is missing. `systemctl stop hookrelay-egress` removes the
  policy (Docker keeps running): in production that is a security incident to record.
- The loaded table names the file it came from: the loader writes the policy file's SHA-256 into the
  table's comment (`hookrelay-egress-policy sha256:<digest>`), and `deploy.sh` refuses to deploy
  while that digest differs from the checkout's `egress/hookrelay-egress.nft`
  (`egress/load-egress-policy.sh --verify-loaded`; `verify-egress.sh` reports it too). A raw
  `nft -f` of the file leaves the placeholder digest, which is refused as well. See
  [Upgrades](#upgrades).
- The forward chain ends with a drop for every other `hr-*` bridge (counter
  `unknown_bridge_denied`): a network added to the stack before its chain is added here has no way
  out. The stack's bridges are the eight above besides `hr-restore`; the smoke and private-alert
  overlays add none, and the staging receiver's network keeps Docker's default `br-*` name. The
  ninth, `hr-restore`, is not part of the stack: `scripts/backup/restore-network.sh` creates it for
  one restore or drill and removes it afterwards (a second restore refuses while it exists).
- `hr-kc-egress` (`172.32.0.0/24`), `hr-obs` (`172.33.0.0/24`), `hr-alert-egress` (`172.34.0.0/24`)
  and `hr-restore` (`172.35.0.0/24`) lie outside RFC 1918's `172.16.0.0/12`, in public address
  space, so the other chains' drops of special-purpose destinations do not keep their bridges out,
  and `from_egress`, `from_backup` and `from_restore` accept TCP 443 to public addresses. Their
  inbound drops therefore come first in the forward chain, before every other bridge's chain. The
  containers of `hr-obs` and of `hr-restore` talk to each other, and with `br_netfilter` that traffic
  passes the forward chain with the bridge as both interfaces: `hr-obs`'s drop exempts its own bridge
  (`from_obs` filters it), and `hr-restore`'s own chain comes before its drop.
  `scripts/verify-compose-prod.py` checks that every such bridge has the drop, and its order. While
  such a network exists the host routes its subnet into it, so neither the host nor its containers
  can reach public addresses in that range (for `hr-restore` only while a restore or drill runs).

### Upgrades

A release can change the host firewall (step A.1 added Keycloak's chains, for example). The
systemd unit reads the policy only when it starts or reloads, so after the new release is checked
out in `/opt/hookrelay` and before `deploy.sh`:

```bash
systemctl reload hookrelay-egress     # loads the checkout's egress/hookrelay-egress.nft
deploy/egress/verify-egress.sh        # [PASS] the loaded table is .../hookrelay-egress.nft (sha256:...)
```

Without the reload `deploy.sh` stops before any container changes: "the loaded host firewall is not
this checkout's deploy/egress/hookrelay-egress.nft". The reload is one `nft -f` transaction, so the
old table stays in force until the new one replaces it. Checking out an older release in
`/opt/hookrelay` needs the same reload; `deploy.sh --rollback` changes images only, not the checkout.

**v0.4.3: install the changed Docker drop-in** on every existing host, once, after the checkout:

```bash
install -D -m 0644 /opt/hookrelay/deploy/egress/docker-requires-egress.conf \
  /etc/systemd/system/docker.service.d/hookrelay-egress.conf
systemctl daemon-reload
systemctl show docker --property TimeoutStopUSec     # TimeoutStopUSec=2min 30s
```

It gives Docker 150 seconds to stop the containers when the host shuts down, so that PostgreSQL can end
its last checkpoint. Neither command restarts Docker or a container, and `deploy.sh` does not check it: a
host without it works, but a shutdown may end in a crash recovery at the next start.

A release can change Caddy's configuration files (`deploy/caddy/`) without changing the `caddy`
service of `compose.prod.yml` (v0.4.1 does). Caddy reads its configuration only when it starts (its
admin API is off), and each file is a single-file bind mount that keeps the file the container was
created with, so `docker compose up` alone leaves the edge on the old files. Since v0.4.1 `deploy.sh`
compares the SHA-256 of every file the running Caddy has mounted with the checkout's after the stack
has started, and recreates Caddy when one differs (the edge is unreachable for a few seconds): it
prints "Caddy recreated with the checkout's configuration files (deploy/caddy)", or "Caddy runs the
checkout's configuration files" when nothing changed. Keep the checkout clean: a file edited in
place on the host is not detected. Deploying a checkout of a release before v0.4.1, whose `deploy.sh`
does not do this, needs one manual restart after the deployment when `deploy/caddy/` differs:
`docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml restart caddy`.

**Mandatory upgrade: the release that adds monitoring (ADR-040).** Its `deploy.sh` refuses until all
of these are done, so do them in this order right after checking the release out. Step 2 is the
firewall reload above, done once for the whole upgrade, and step 4 the deployment. Have the Resend API key for Alertmanager, an address for the alerts and
the Healthchecks.io ping URL of the host's check at hand (maintainer actions in
[Monitoring](#monitoring-adr-040)). The text for the release notes is
[docs/release-notes/v0.3.0.md](../docs/release-notes/v0.3.0.md), which the release workflow puts in
front of the generated notes ([docs/release-process.md](../docs/release-process.md#release-notes)).
v0.3.0 also carries the [`HOOKRELAY_PG_VOLUME` upgrade](#mandatory-upgrade-hookrelay_pg_volume)
below and the dashboard's first deployment (`HOOKRELAY_FRONTEND_IMAGE` and the release asset
`frontend-image-digest.txt`, [Dashboard](#dashboard-step-f3)); its notes give one order for all
three: the dashboard's asset before the checkout, the `HOOKRELAY_PG_VOLUME`, `HOOKRELAY_HOST_NAME`
and `HOOKRELAY_FRONTEND_IMAGE` lines right after it, then these steps:

1. *Secret store.* `sops edit hookrelay.prod.enc.yaml` on the maintainer's machine: add
   `grafana-admin-password` (`openssl rand -hex 32`) and, on the beta host and in production,
   `alertmanager-smtp-password` (the Resend API key created for Alertmanager; one line, 8 or more
   printable characters) and `alertmanager-heartbeat-url` (the ping URL of this host's Healthchecks.io
   check: one line, `https://` on port 443, no query; it holds the check's secret, so never paste it
   anywhere but the store).
   Copy the store to `/etc/hookrelay/hookrelay.prod.enc.yaml`. The previous checkout's
   `render-secrets.sh` refuses unknown names, so do this only after checking out the new release.
2. *Firewall.* In `/etc/hookrelay/egress.conf` set `HOOKRELAY_ALERT_SMTP_PORT=465` (one line; no
   address: Resend's addresses belong to a load balancer and may change) and
   `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` (TCP 443 to public addresses, for the dead man's switch),
   then run `systemctl reload hookrelay-egress` (the reload above, the upgrade's only one). Leave both
   empty on the staging host.
3. *Environment file.* Add `HOOKRELAY_ALERT_RECEIVER=email`, `HOOKRELAY_ALERT_SMTP_HOST`,
   `HOOKRELAY_ALERT_SMTP_PORT`, `HOOKRELAY_ALERT_SMTP_FROM`, `HOOKRELAY_ALERT_SMTP_TO` and
   `HOOKRELAY_ALERT_SMTP_USERNAME` to `deploy/.env.prod` (Resend's values are in `.env.prod.example`).
   On the staging host only, `HOOKRELAY_ALERT_RECEIVER=private` instead, which `deploy.sh` accepts
   only with `HOOKRELAY_ENVIRONMENT=staging` and a `HOOKRELAY_PUBLIC_HOST` that is exactly one label
   under `staging.hook-relay.dev` (`api.staging.hook-relay.dev`). `HOOKRELAY_ENVIRONMENT` must now be
   exactly `beta`, `staging` or `production`.
4. *Render and deploy.* `deploy/bin/unlock.sh` (it renders the secrets and runs `deploy.sh`), or
   `deploy/bin/render-secrets.sh` followed by `deploy/bin/deploy.sh` on a host that is already
   unlocked. The smoke then prints "Prometheus and Alertmanager reloaded their configuration,
   Prometheus scrapes hookrelay-backend, rabbitmq and alertmanager, Alertmanager routes to the email
   receivers (HookRelayAlertingHeartbeat active for heartbeat), Grafana is healthy". Run
   `deploy/egress/verify-egress.sh`, which now also proves the monitoring flows and connects to the
   relay and to a public HTTPS port, and send one test alert (Monitoring, "Test the email path"). The
   first ping reaches Healthchecks.io about 10 seconds after Alertmanager starts, then every 4 to 5
   minutes: the check turns "up" within the first minutes. (Before this deployment the check is
   "new" and alerts nothing.)

**Upgrade to v0.3.1: check the ping URL, then render the secrets once (decision 47).** Before the
checkout, open the store with `sops edit hookrelay.prod.enc.yaml` and confirm that
`alertmanager-heartbeat-url` ends with the check's UUID or slug: this release's `render-secrets.sh`
refuses a signal URL (a trailing `/`, `/fail`, `/start`, `/log` or an exit status), and on the beta
host a refused render fails the unlock and leaves the host locked. Never print or paste the value.
The alert-email failure signal needs
the secret file `alertmanager-heartbeat-fail-url`, which this release's `render-secrets.sh` derives
from `alertmanager-heartbeat-url` (no new store entry, setting, `egress.conf` line or firewall
change). A host rendered by v0.3.0's script does not have it, and `deploy.sh` refuses before any
container changes: "requires the secret file alertmanager-heartbeat-fail-url ... render the secrets
with this checkout". So deploy this release with `deploy/bin/unlock.sh` (it renders, then runs
`deploy.sh`; on a host that is already unlocked it renders again in place), not with `deploy.sh`
alone. The beta host's first unlock after the checkout does this anyway. The staging host renders
no such file and needs nothing. The deployment recreates Alertmanager once (it mounts a new
secret); afterwards prove the path once ([Prove the failure signal](#prove-the-failure-signal-on-the-beta-host)).
Checking v0.3.0 out again needs nothing extra: its `deploy.sh` and `compose.prod.yml` ignore the
derived file, and its `render-secrets.sh` removes it at the next render.

**Rolling back across this release.** `deploy.sh --rollback` changes the backend image only and keeps
the checkout, so the monitoring and its secrets stay, and nothing else is needed. Checking out a
release from before monitoring in `/opt/hookrelay` is different: its `render-secrets.sh` refuses the
store's new names ("unknown name in the store: grafana-admin-password"), so the next unlock after a
reboot fails. Its `deploy.sh` also refuses the new settings ("HOOKRELAY_ALERT_RECEIVER is not a
variable of deploy/.env.prod.example"). Before such a checkout:
1. Keep the three values: copy them to the password manager, or leave them in the escrow store.
2. Remove the entries from the live store (`sops edit hookrelay.prod.enc.yaml` on the maintainer's
   machine, delete the three lines). Pause the host's Healthchecks.io check first, or it alerts when
   the pings stop.
3. Copy the store to the host.
4. Delete the `HOOKRELAY_ALERT_*` lines from `deploy/.env.prod` (keep a copy for the roll-forward).
5. Check out the older release. Going back to v0.2.1, right after the checkout also delete
   `HOOKRELAY_FRONTEND_IMAGE` (that release has no dashboard) and the two lines of
   [Mandatory upgrade: `HOOKRELAY_PG_VOLUME`](#mandatory-upgrade-hookrelay_pg_volume), with its
   warning about a restored database, and set `HOOKRELAY_CONSOLE_ENABLED=false` again (v0.2.1 keeps
   the key, with nothing that calls the console).
6. Reload the firewall from the old checkout (`systemctl reload hookrelay-egress`): its `deploy.sh`
   refuses a loaded policy other than its own file.
7. Deploy. `--remove-orphans` stops the monitoring containers (and on v0.2.1 the dashboard); their
   volumes stay.

Rolling forward again repeats the upgrade with the kept values and lines. Grafana
keeps its database, so the kept `grafana-admin-password` still signs in.

### Mandatory upgrade: `HOOKRELAY_PG_VOLUME`

**Accepted (maintainer, 2026-12-12).** From this release
on, `compose.prod.yml` mounts PostgreSQL's data directory as an external volume whose name
`HOOKRELAY_PG_VOLUME` in `deploy/.env.prod` sets, instead of the volume that Compose created and
managed itself. The real restore (`scripts/backup/restore-host.sh`,
[restore-from-backup.md](../docs/runbooks/restore-from-backup.md)) needs this: it restores into a
new volume and then rewrites this one line atomically, so the database it replaces stays untouched in
the previous volume and going back is setting the line back. Compose itself never creates or deletes
an external volume (`docker compose down --volumes` leaves it alone). The alternative considered,
renaming the volume's directory under Docker's data root, edits Docker's state behind the daemon.

Every host deployed before this release uses the volume Compose created,
`hookrelay-prod_postgres_data`. Upgrade it in this order, without a pause between steps 1 and 2:
a scheduled job that runs between them fails with Compose's message "required variable
HOOKRELAY_PG_VOLUME is missing a value" (it runs again on its schedule, or now with
`host-state.py run-overdue`). A host on v0.2.1 adds `HOOKRELAY_FRONTEND_IMAGE` in the same step 2,
which `compose.prod.yml` requires as well (the v0.3.0 notes install its asset before step 1).

```bash
cd /opt/hookrelay
git fetch --tags && git checkout vX.Y.Z                    # 1. this release
echo 'HOOKRELAY_PG_VOLUME=hookrelay-prod_postgres_data' >> deploy/.env.prod   # 2. the volume it already has
echo "HOOKRELAY_HOST_NAME=$(uname -n)" >> deploy/.env.prod                     #    and the name a restore checks
docker volume inspect hookrelay-prod_postgres_data --format '{{.Name}}'       # 3. prints the name
deploy/bin/deploy.sh                                       # 4. postgres keeps its data directory
```

The firewall reload of [Upgrades](#upgrades) comes between steps 3 and 4; in v0.3.0 it is step 2 of
the monitoring upgrade above.

`HOOKRELAY_HOST_NAME` is new in this release too: `deploy.sh` accepts the host without it, but
`restore-host.sh` refuses to restore until it names the host (`uname -n`).

Without step 2, `deploy.sh` stops before any container changes: "HOOKRELAY_PG_VOLUME is not set in
deploy/.env.prod: this release mounts PostgreSQL's data volume by name (deploy/README.md, Mandatory
upgrade: ...)". With a name that has no volume it stops too ("the PostgreSQL volume ... does not
exist"): Compose would otherwise fail, and the earlier Compose-managed declaration would have started
an empty database on a new volume. Nothing is copied or moved; the container is recreated on the
same volume.

**Going back to a release before this one** needs both new lines removed first,
`HOOKRELAY_PG_VOLUME` and `HOOKRELAY_HOST_NAME`: that release's `deploy.sh` refuses every key its
example lacks (`sed -i -e '/^HOOKRELAY_PG_VOLUME=/d' -e '/^HOOKRELAY_HOST_NAME=/d' deploy/.env.prod`).
It then mounts `hookrelay-prod_postgres_data` again. That volume holds
the current database only while `HOOKRELAY_PG_VOLUME` still names it: after a real restore it is the
pre-restore copy, so do not go back past this release after a restore without first moving the
database (dump and restore).

### Mandatory upgrade: transactional email (v0.4.0)

v0.4.0 adds transactional email from the backend ([EMAIL_PLAN.md](../docs/EMAIL_PLAN.md), decision
D-E28) and makes `HOOKRELAY_EMAIL_ENABLED` a required setting: before running `deploy.sh`, add it to
the host's `deploy/.env.prod`. The steps, in their order, are the release notes
[docs/release-notes/v0.4.0.md](../docs/release-notes/v0.4.0.md). A host with the console enabled
(`HOOKRELAY_CONSOLE_ENABLED=true`, the beta host since v0.3.0) must set it to `true` with every
prerequisite below, because `deploy.sh` and the backend refuse the console without email (rule
CFG-21); until they are done it stays on the v0.3.x release with decision 47's `/fail` signal
(v0.3.1; decision D-E72 and its merge order). A host whose console is
disabled sets:

```text
HOOKRELAY_EMAIL_ENABLED=false
```

Without the line `deploy.sh --check` stops with "HOOKRELAY_EMAIL_ENABLED is not set", and the
backend's production guard would refuse to start (rule CFG-18). The release also changes
`egress/hookrelay-egress.nft` (Keycloak's SMTP chain admits TCP 465 alone, and a comment), so the
reload above comes first. Add the line right after the checkout,
without a pause: `compose.prod.yml` requires the variable, so a scheduled job (backup, dump, export)
that runs between the checkout and the new line fails with Compose's message "required variable
HOOKRELAY_EMAIL_ENABLED is missing a value: set true or false" (it runs again on its schedule, or now
with `host-state.py run-overdue`).

```bash
cd /opt/hookrelay
git fetch --tags && git checkout v0.4.0                    # 1. this release (then the firewall reload above)
echo 'HOOKRELAY_EMAIL_ENABLED=false' >> deploy/.env.prod   # 2. at once
deploy/bin/deploy.sh                                       # 3.
```

Turning email on (`HOOKRELAY_EMAIL_ENABLED=true`: a console host at this upgrade, any other host later)
needs, together:

- the verified sending domain of the environment, with the DNS records Resend's Records tab shows:
  DKIM TXT, SPF TXT and MX on `send.<sending domain>`, and `_dmarc.<sending domain>` TXT with
  `p=none` first ([EMAIL_PLAN.md](../docs/EMAIL_PLAN.md) E7 steps 1 and 2; the runbook's
  [Domain verification and DNS](../docs/runbooks/email-delivery.md#domain-verification-and-dns));
- `HOOKRELAY_EMAIL_FROM_ADDRESS` on it: `deploy.sh` requires the environment's own domain,
  `notify.<HOOKRELAY_ENVIRONMENT>.<domain>` on the beta and staging hosts (`notify.beta.hook-relay.dev`),
  `notify.<domain>` in production;
- the environment's share of the shared Resend team (EMAIL_PLAN Section 7.5, D-E60): the beta sets
  `HOOKRELAY_EMAIL_BUDGET_DAILY=40` and `HOOKRELAY_EMAIL_BUDGET_MONTHLY=1000`, staging keeps the
  defaults 20 and 500; the monthly budget must be greater than 0 while email is enabled (`deploy.sh`
  refuses 0, which would mean no limit), a daily 0 disables the daily window;
- the backend's own Resend API key in the host's secret store as `resend-api-key` (sending access,
  restricted to the sending domain; never Keycloak's or Alertmanager's), added only once this host
  runs this release (an earlier release's `render-secrets.sh` stops at the unknown store name), and
  rendered with the identity piped in, as every unlock:
  `ssh hr-beta 'sudo /opt/hookrelay/deploy/bin/unlock.sh --render-only' < hr-beta-host.agekey`;
- Resend's terms accepted for the account, which include its data-processing agreement (accepted
  through the Terms of Service, DPA sections 1 and 12; decision D-E31, completed on 2026-12-13; the
  sending region of every notify domain is `ap-northeast-1`) and, before the console is enabled,
  Keycloak's SMTP.

`deploy.sh` then adds `compose.email.yml`, which mounts the key into the backend. On a host with
`HOOKRELAY_ALERT_RECEIVER=email` (the beta host, production), the stop gate of
[EMAIL_PLAN.md](../docs/EMAIL_PLAN.md) E7 step 0 (Alertmanager's email failures reach the host's
Healthchecks.io check through a receiver that does not use email, which needs the v0.3.x release
with decision 47's `/fail` signal, v0.3.1) must have a recorded pass on that host before
its backend email is enabled; `deploy.sh` cannot check it.
The staging host, which sends no alert email, enables email under E7 steps 1 to 10 instead.

**Going back to a release before this one.** On a host with Keycloak's SMTP on, turn it off on this
release first: `KEYCLOAK_SMTP_ENABLED=false`, `deploy.sh`, then this release's `configure-realm.sh`,
which clears the realm's SMTP server (the older one would store the key in Keycloak's database); that
deployment still needs this release's email settings. Then, because the older release's `deploy.sh`
refuses every key its example lacks and its `render-secrets.sh` every store name it does not know,
remove the `HOOKRELAY_EMAIL_*` lines and a `KEYCLOAK_SMTP_REPLY_TO` line
(`sed -i '/^HOOKRELAY_EMAIL_/d; /^KEYCLOAK_SMTP_REPLY_TO=/d' deploy/.env.prod`) and the store entry
`resend-api-key` (with `sops`, then render again), and check out the earlier release right after it,
without a pause: until then `compose.prod.yml` requires `HOOKRELAY_EMAIL_ENABLED`, so a scheduled job
or a reboot's unlock in between fails (a job runs again on its schedule, or with `host-state.py
run-overdue`). On a host with the console enabled, do not use
`deploy.sh --rollback`: `.last-good` records the backend's image only, so it would start the earlier
backend under this release's dashboard, whose invitation pages need the backend's new `delivery`
field (EMAIL_PLAN D-E20). Check out the earlier release, reload the firewall from it and deploy it
with both of its images (`HOOKRELAY_IMAGE` and `HOOKRELAY_FRONTEND_IMAGE` from its digest files),
after the schema rules of
[deploy-rollback-rollforward.md](../docs/runbooks/deploy-rollback-rollforward.md). Mail that was still
queued stays in `email_messages`, encrypted, until this release runs again.

The release also adds a seventh scheduler thread (the email dispatch loop), so the connection
budget's minimum rises from 20 to 21 connections with every component on. A host that keeps the
default `DB_POOL_MAX_SIZE=24` needs nothing; a host that lowered it to 20 must raise it to at least
21 first, or the backend refuses to start ("Invalid connection budget").

## Host prerequisites

On Azure, [azure/README.md](azure/README.md) provides all of this: its network security group is
the cloud firewall, its cloud-init file installs and configures the packages, and the public
address's Azure DNS label is the SSH name; the API, sign-in and dashboard names are `api.`, `auth.`
and `app.` of a registered domain with A records to that address (decision D-A14 of
[docs/AUTH_PLAN.md](../docs/AUTH_PLAN.md)).

- Ubuntu 24.04 LTS with unattended security upgrades, SSH key authentication only, and a cloud
  firewall that admits 22/tcp from the operator addresses only and 80/tcp, 443/tcp and 443/udp.
- Docker Engine 28 or later and the Compose plugin 2.33 or later (`gw_priority`, and
  `config --environment` for `deploy.sh`); verified with Engine 29.9.3 and 29.10.1 and Compose 5.7
  and 5.8 (`config --environment` also with Compose 2.33.0). Record the installed versions in the deployment
  log. Membership of the `docker` group is equivalent to root.
- `nftables` (Ubuntu 24.04 ships 1.0.9, which parses the policy), `python3`, `curl`, `flock`.
- A public DNS name for the API (`HOOKRELAY_PUBLIC_HOST`) whose A record points at the host, and no
  AAAA record: Caddy is published on IPv4 only.

## Provisioning order

Run everything as root. Firewall first, then the secret store, the first unlock (which renders the
secrets into tmpfs and deploys), verify the firewall, backups. The host's age identity never lands
on the host's disks: it stays on the operator's workstation or in the password manager.

1. **Release checkout.** Check out the release tag in `/opt/hookrelay` (root-owned) and verify it:
   `git -C /opt/hookrelay fetch --tags && git -C /opt/hookrelay checkout vX.Y.Z`.
2. **Host firewall.**

   ```bash
   install -d -m 0755 /etc/hookrelay
   install -m 0644 /opt/hookrelay/deploy/egress/egress.conf.example /etc/hookrelay/egress.conf
   editor /etc/hookrelay/egress.conf            # the operator SSH addresses (keep the cloud rule in step);
                                                # the alert email's SMTP relay and the dead man's switch's
                                                # HTTPS (ADR-040; neither on staging)
   /opt/hookrelay/deploy/egress/load-egress-policy.sh --check
   install -m 0644 /opt/hookrelay/deploy/egress/hookrelay-egress.service /etc/systemd/system/
   install -D -m 0644 /opt/hookrelay/deploy/egress/docker-requires-egress.conf \
     /etc/systemd/system/docker.service.d/hookrelay-egress.conf
   systemctl daemon-reload && systemctl enable --now hookrelay-egress.service
   nft list table inet hookrelay_egress >/dev/null && echo loaded
   ```

   Keep an open SSH session while loading it the first time: the input chain admits new SSH
   connections only from the allowlist.
3. **Secrets: identity off the host, store** (remediation steps R8.4 and R8.4b,
   [docs/secrets.md](../docs/secrets.md#where-the-files-live-tmpfs-and-the-unlock)). Install the
   tools on the host: SOPS 3.13.3 by its verified checksum, and `age` from Ubuntu for the encrypted
   dumps ([docs/secrets.md, the secret store](../docs/secrets.md#the-secret-store-sops-with-age-private-beta)).
   Create the host's age identity on the workstation that will keep it (or in the password
   manager), never on the host, as a classic X25519 key:

   ```bash
   (umask 077 && age-keygen -pq=false -o hr-beta-host.agekey)   # on the workstation, on an encrypted disk
   age-keygen -y hr-beta-host.agekey                            # the recipient: add it to .sops.yaml of the operations repository
   ```

   `unlock.sh`, the host's age 1.1.1 and `deploy.sh` accept only classic X25519 keys, and
   age-keygen 1.4.0 and later create post-quantum keys unless given `-pq=false`; an age-keygen older
   than 1.3.0 has no `-pq` flag (it stops and writes nothing), so leave the flag out there. The
   recipient that `age-keygen -y` prints must start with `age1` and not with `age1pq1`
   ([docs/secrets.md, Key type](../docs/secrets.md#the-secret-store-sops-with-age-private-beta)).

   On the maintainer's machine, create or re-encrypt the store `hookrelay.prod.enc.yaml` for this
   recipient and the maintainer's (`sops updatekeys --yes hookrelay.prod.enc.yaml`), with
   `hookrelay.signing.encryption-key` (`openssl rand -base64 32`), `spring.datasource.password`,
   `spring.rabbitmq.password` and `postgres-superuser-password` (`openssl rand -hex 32` each), and
   for Keycloak (step A.1) `keycloak-db-password` (`openssl rand -hex 32`),
   `keycloak-dashboard-client-secret` and `hookrelay.console.keycloak-admin.client-secret`
   (`openssl rand -base64 48 | tr '+/' '-_' | tr -d '='` each), and for monitoring (ADR-040)
   `grafana-admin-password` (`openssl rand -hex 32`) and, except on the staging host,
   `alertmanager-smtp-password` (the SMTP relay's password) and `alertmanager-heartbeat-url` (the
   Healthchecks.io ping URL of this host's check), the first generated inside `sops edit`. Copy the encrypted file to
   `/etc/hookrelay/hookrelay.prod.enc.yaml` (`install -m 0600`). The first render is the first
   unlock of step 5: `deploy/bin/unlock.sh` reads the identity from standard input and runs
   `deploy/bin/render-secrets.sh --provider sops` with it.

   `render-secrets.sh` refuses a missing or malformed secret, an unknown name and loose permissions
   before it writes anything, prints names only, and writes `HOOKRELAY_SECRETS_DIR` (the tmpfs
   directory `/run/hookrelay/secrets`, root, 0700) with one
   file per Compose secret (root, 0444), the derived `rabbitmq-application-password.conf`, and the
   key-ring directory `hookrelay.signing.decryption-keys/` (0555, empty outside a master-key
   rotation). The files are bind-mounted read-only into containers that run as different non-root
   users, and Compose ignores `uid`, `gid` and `mode` for file secrets, so each file is mode 0444;
   the 0700 root directory keeps every other host user out. The backend reads
   `/run/secrets/<property name>` through the `prod` profile's configuration tree. PostgreSQL and
   RabbitMQ read their passwords only when they initialise an empty volume; to change one later,
   follow [secret-compromise.md](../docs/runbooks/secret-compromise.md) cases 3 and 4, and for
   the signing key [signing-master-key-rotation.md](../docs/runbooks/signing-master-key-rotation.md).
   After any later store change on a running, unlocked host: unlock with `--recreate-backend`
   (backend secrets) or `--recreate-postgres` (PostgreSQL backup secrets — a container reads its
   secret files when it starts); on a locked host (after a boot) the plain unlock starts every
   container with the new files, [docs/secrets.md, Rendering](../docs/secrets.md#the-secret-store-sops-with-age-private-beta).
   tmpfs is in no backup, which keeps the files out of backups that outlive the signing-key escrow (ADR-010).
4. **Environment.** `install -m 0600 /opt/hookrelay/deploy/.env.prod.example /opt/hookrelay/deploy/.env.prod`,
   then set every value: `HOOKRELAY_IMAGE` from the release's `image-digest.txt`,
   `HOOKRELAY_POSTGRES_IMAGE` from its `postgres-image-digest.txt`, `KEYCLOAK_IMAGE` from its
   `keycloak-image-digest.txt` (installed like the PostgreSQL asset, as
   `/opt/hookrelay/deploy/keycloak-image-digest.txt`), `HOOKRELAY_FRONTEND_IMAGE` from its
   `frontend-image-digest.txt` (step F.3, installed the same way, as
   `/opt/hookrelay/deploy/frontend-image-digest.txt`), the three host names (`HOOKRELAY_PUBLIC_HOST`,
   `HOOKRELAY_AUTH_HOST`, `HOOKRELAY_DASHBOARD_HOST`: `api.`, `auth.` and `app.` of one domain, each
   with an A record), `HOOKRELAY_SECRETS_DIR=/run/hookrelay/secrets` (as the example; `deploy.sh`
   refuses a directory that is not on tmpfs), `HOOKRELAY_DUMP_RECIPIENT` (the classic X25519 age
   recipient of the logical dumps, whose identity lives off the host:
   [backup-restore.md](../docs/operations/backup-restore.md#first-setup-on-the-host), step 2), `HOOKRELAY_HOST_NAME` (the
   host's `uname -n`, which the real restore checks), `HOOKRELAY_PG_VOLUME` (as the example,
   `hookrelay-prod_postgres_data`: PostgreSQL's external data volume, [Mandatory upgrade](#mandatory-upgrade-hookrelay_pg_volume)),
   `HOOKRELAY_RUNTIME_DIR`, `KEYCLOAK_SMTP_ENABLED=false`, the ACME
   contact, the operator switches (`FANOUT_ENABLED`, `DELIVERY_DISPATCHER_ENABLED`) and
   `RETENTION_ENABLED=false` until backups exist. Download `postgres-image-digest.txt` from the
   GitHub Release for the database image and install the asset on the host:
   `sudo install -o root -g root -m 0644 postgres-image-digest.txt /opt/hookrelay/deploy/postgres-image-digest.txt`.
   Keep the reference in `.env.prod` and this file in sync when changing the PostgreSQL image.
   Keep the environment file's format: comments and plain `KEY=VALUE` lines only (see Operating).
   Create the PostgreSQL volume it names, once: `docker volume create hookrelay-prod_postgres_data`
   (Compose does not create an external volume, and `deploy.sh` refuses a missing one). It stays
   empty until the first deployment initialises it.
5. **Unlock and deploy.** From the workstation, the first time with `--defer-overdue`:
   `ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh --defer-overdue' < hr-beta-host.agekey`
   ([Unlock after every boot](#unlock-after-every-boot)). On a new host no job has a success
   record, so a plain unlock would start every job before step 9 has created the backup stanza and
   installed the job units, and end with exit status 3; `--defer-overdue` deploys and starts none
   (step 9 runs them). Every later unlock is the plain form, which runs the overdue jobs. It renders the secrets and runs
   `/opt/hookrelay/deploy/bin/deploy.sh`, which checks the environment file, the secrets (on tmpfs,
   no unencrypted swap, no age identity on disk, modes,
   key length, password strength, the broker file matching its password, the key ring) and the firewall, refuses
   placeholders and unpinned images, refuses a PostgreSQL reference that differs from the installed
   `postgres-image-digest.txt` (and likewise for Keycloak and the dashboard), verifies the
   signatures and SBOM attestations of the backend and the dashboard images when
   `HOOKRELAY_REQUIRE_SIGNATURE=true`, pulls by digest, starts with `up --wait`, imports the broker
   policies (`rabbitmqctl import_definitions`), checks `https://<host>/v1/endpoints` for 401 with
   HSTS under the publicly trusted certificate, `/actuator/health` for 404 and
   `https://<dashboard host>/healthz` for 200, and records the release in
   `deploy/.last-good`, then records the unlock (`deploy/bin/host-state.py mark-unlocked`).
   `deploy.sh --check` runs the checks only (while the host is unlocked: they need the rendered files).

   **First deployment (empty volumes).** PostgreSQL initialises the data directory (initdb, the
   application role, then a restart into the permanent server) before its health check can pass,
   so the backend starts once, against the permanent server, after RabbitMQ (started alongside
   PostgreSQL) is healthy too; Caddy follows the backend. Check afterwards that nothing restarted (0 for every container) and that the backend's
   pool and migrations started without a connection error:

   ```bash
   compose() { docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml "$@"; }
   docker inspect --format '{{.Name}} restarts={{.RestartCount}}' $(compose ps -q)
   compose logs backend | grep -E 'HikariPool-1 - (Start completed|Default transaction isolation)|Flyway|Successfully applied'
   ```

   A restart there is a finding: keep the logs (v0.1.1 release notes, issue 2).
6. **First API key.** There is no key-management API yet: insert the organization, project and the
   SHA-256 of a generated key `hr_live_<4-16 letters or digits>_<secret>` as the superuser
   (`docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec postgres psql -U postgres -d hookrelay`),
   and hand the raw key to the customer once.
7. **Keycloak** (step A.1): the temporary administrator, `configure-realm.sh` and the checks of
   [Keycloak](#keycloak-dashboard-identity-step-a1) below. The dashboard (step F.3) signs users in
   only once `configure-realm.sh` has set its client secret; until then its `/healthz` answers 200
   (it checks the process only) and every sign-in ends on the dashboard's error page with the
   outcome `token_exchange_failed` in its log.
8. **Verify the firewall.** `/opt/hookrelay/deploy/egress/verify-egress.sh` (expected output below).
9. **Backups** (remediation step R8.5) before `RETENTION_ENABLED=true` and before customer data: the
   database runs the `hookrelay-postgres` image (`HOOKRELAY_POSTGRES_IMAGE`, `HOOKRELAY_BACKUP_AZURE_ACCOUNT` in
   `deploy/.env.prod`, and `HOOKRELAY_PGBACKREST_REPO_PATH` left empty for the repository `/hookrelay`
   unless a [passphrase rotation](../docs/secrets.md#rotating-the-backup-cipher-passphrase-a-new-repository)
   chose a new path; the two backup secrets rendered by the unlock); then `stanza-create`,
   `check`, the first full backup, the schedules and the first drill of
   [docs/operations/backup-restore.md](../docs/operations/backup-restore.md). The schedules are the
   units of `systemd/` (step R8.4b):

   ```bash
   install -m 0644 /opt/hookrelay/deploy/systemd/hookrelay-* /etc/systemd/system/
   systemctl daemon-reload
   systemctl enable --now hookrelay-host-state.service
   systemctl enable --now hookrelay-backup-full.timer hookrelay-backup-diff.timer hookrelay-backup-verify.timer \
     hookrelay-logical-dump.timer hookrelay-rabbitmq-export.timer hookrelay-storage-check.timer
   ```

   Enabling the boot unit on an unlocked host keeps it unlocked. Then run the jobs that the first
   unlock deferred (step 5), through their units, once: the first full backup, the dump, the export
   and the verification (`sudo /opt/hookrelay/deploy/bin/host-state.py run-overdue`; it exits 0 when
   all succeeded, and `host-state.py status` shows each job). A data directory made by the
   earlier Alpine image must never be reused (dump and restore only).

## Unlock after every boot

Remediation step R8.4b ([ADR-025](../docs/architecture.md#adr-025-secrets-handling--file-secrets-rotation-procedure-kms-deferred)):
the rendered secrets live in the tmpfs `/run/hookrelay/secrets` and the host's age identity on no
disk of the VM, so the stack does not come back by itself after a boot (a VM start, a reboot, Azure
maintenance, a host failure). Docker starts Caddy, which answers 503 for the API and 502 for the
sign-in host, and refuses every container that mounts a secret (its bind source is missing); every
scheduled job refuses to run. After every boot, from the workstation that holds the identity:

```bash
ssh <host> 'sudo /opt/hookrelay/deploy/bin/unlock.sh' < hr-beta-host.agekey
```

`unlock.sh` checks the storage rules, renders through a private tmpfs file that it deletes on every
exit, runs `deploy.sh` and then every scheduled job that is overdue by its own success record. The
procedure, its refusals and how to lock the host again: [host-unlock.md](../docs/runbooks/host-unlock.md);
the rules, the observed behaviour of each service while locked, and the migration of a host set up
with the R8.4 procedure: [docs/secrets.md](../docs/secrets.md#where-the-files-live-tmpfs-and-the-unlock).
Never hibernate the VM: Azure's hibernation writes the memory, and with it the tmpfs, to the OS disk.

## Keycloak (dashboard identity, step A.1)

Keycloak (26.8.4, [ADR-028](../docs/architecture.md#adr-028-dashboard-identity--keycloak-authenticates-hookrelay-authorizes))
serves the dashboard's sign-in on its own host, `HOOKRELAY_AUTH_HOST`. It authenticates users only;
authorization stays in HookRelay's database. It has no published port and no Internet egress (SMTP
only through the opt-in overlay), and the machine API neither waits for it nor needs it.

- **Image**: `hookrelay-keycloak`, built by the release workflow from `keycloak/Dockerfile` (the
  pinned official image, optimized build with the file vault; its Java trust without eMudhra: the
  root deleted and the cross-certified eMudhra intermediates in the JDK's `blocked.certs`, decision
  D-A21, CVE-2026-91403, checked on the built image by `scripts/check-keycloak-trust.py`),
  Trivy-scanned before push and signed. `deploy.sh` refuses a `KEYCLOAK_IMAGE` other than the one in
  `keycloak-image-digest.txt`.
- **Container**: user 1000, read-only root file system with three tmpfs mounts, no capability,
  `no-new-privileges`, 1,024 MiB (PROPOSED, question Q-A05; 1,000 scripted logins measured about
  600 MiB), 512 processes. PostgreSQL's limit grows to 1,280 MiB for the second database.
- **Database**: role `keycloak` owns database `keycloak` in the existing cluster; neither it nor the
  application role can connect to the other's database. The password is the secret
  `keycloak-db-password` (32 or more of `[A-Za-z0-9]`); Keycloak reads it from the derived file
  secret `keycloak.conf`, never from its environment. Both databases are in the pgBackRest backups,
  and `scripts/backup/pg-dump.sh` dumps `keycloak` next to `hookrelay`.
- **Edge**: Caddy's sign-in site serves only `/realms/hookrelay/*` and `/resources/*` and answers
  404 for everything else (the admin console, the master realm, `/metrics`, `/health`), with the
  same headers, forwarded-header removal and redacted access log as the API site (shared snippets).
- **Admin console**: only through an SSH tunnel to `172.30.0.30:8080`, with a temporary
  administrator that exists for one procedure
  ([keycloak-operations.md](../docs/runbooks/keycloak-operations.md)).
- **Realm**: `keycloak/realm/hookrelay-realm.json` is rendered with the two origins by
  `keycloak/bin/render-realm.py` into `HOOKRELAY_RUNTIME_DIR/keycloak-import/` and imported on the
  first start only; later changes follow `keycloak/changes/README.md`.
- **SMTP** (question Q-A03, decisions D-A19 to D-A26): Resend's relay `smtp.resend.com` on port 465
  (implicit TLS; the relay and port pinned as `smtp_relay_host` and `smtp_relay_port` in `bin/deploy.sh`
  and `keycloak/bin/configure-realm.sh`, the only port the host policy allows), user `resend`, Keycloak's own API key as `keycloak-smtp-password`, handed to
  Keycloak as a vault file and never stored in its database, sender on the environment's notify
  domain (`notify.beta.hook-relay.dev` on the beta, `notify.staging.hook-relay.dev` on staging; one
  Resend team serves all environments, so its rate limit and quota are shared). `deploy.sh` accepts
  it when `HOOKRELAY_ENVIRONMENT` is `beta` or `staging` (the abuse risk of
  open registration and password reset there: Accepted (maintainer, 2026-12-12)), refuses `production` until it has the abuse
  controls of D-A19, and refuses it unless the maintainer has approved the re-reviewed Trivy
  exception; staging runs it for bounded verification windows, never during R9.2, and the beta
  enables it only after staging's window and its own `/fail` proof
  ([Prove the failure signal on the beta host](#prove-the-failure-signal-on-the-beta-host);
  [keycloak-operations.md, SMTP settings](../docs/runbooks/keycloak-operations.md#smtp-settings-resend-question-q-a03)).
  While `KEYCLOAK_SMTP_ENABLED=false` (the beta until it is enabled), registration stops at email
  verification, "Forgot password" is off (the operator reset of [identity-operations.md](../docs/identity-operations.md#resetting-a-users-password-or-authenticator)),
  and the runbook has a procedure (Accepted (maintainer, 2026-12-12)) for marking a known user's email as verified.

Provisioning order (after steps 1 to 4 of the [provisioning order](#provisioning-order)):

1. **Secrets**: the three Keycloak secrets are in the store and rendered (step 3).
2. **Database**: `deploy.sh` runs `postgres/bin/ensure-keycloak-database.sh` after PostgreSQL is
   healthy and before Keycloak starts, on every deployment (a new data directory gets the same SQL
   from `postgres/initdb/20-keycloak-database.sh`); it is idempotent and also applies a rotated
   password.
3. **Deploy**: `deploy.sh` renders the realm file, starts Keycloak with `--import-realm` and checks
   the discovery document (`issuer` `https://<auth host>/realms/hookrelay`, `S256`) and the 404s.
4. **Bootstrap administrator**: create a temporary one
   ([keycloak-operations.md, Bootstrap administrator](../docs/runbooks/keycloak-operations.md#bootstrap-administrator)).
5. **Configure the realm**: `deploy/keycloak/bin/configure-realm.sh --admin-user tmp-admin` (client
   secrets, service-account roles, `admin-cli`, default roles, SMTP); then delete the temporary
   administrator.
6. **Verify**: `curl -fsS https://<auth host>/realms/hookrelay/.well-known/openid-configuration`
   names the issuer and `S256`; `https://<auth host>/admin/` answers 404; `egress/verify-egress.sh`
   reports the Keycloak expectations (Caddy and the backend reach 8080; 9000 and every other edge
   flow are dropped and counted by `edge_denied`; Keycloak reaches PostgreSQL only).

## Dashboard (step F.3)

The dashboard ([FRONTEND_PLAN.md](../docs/FRONTEND_PLAN.md), ADR-038) is the Next.js server of
`frontend/`, a backend-for-frontend: the browser holds only an opaque session cookie, and the
server keeps the tokens, calls Keycloak's token endpoint and the backend's console API.

- **Image**: `hookrelay-frontend`, built by the release workflow from `frontend/Dockerfile` (the
  pinned `node` Alpine image for both stages; the runtime stage holds only the standalone server,
  its static files and `public/`, without npm), Trivy-scanned before push with no ignore file,
  signed, and attested with the image SBOM of that scan after `scripts/check-frontend-sbom.py`
  passed it. `deploy.sh` refuses a `HOOKRELAY_FRONTEND_IMAGE` other than the one in
  `frontend-image-digest.txt` and, with `HOOKRELAY_REQUIRE_SIGNATURE=true`, an image without the
  release workflow's signature or SBOM attestation.
- **Container**: user `1000:1000` (`node`), read-only root file system with a 32 MiB `/tmp`, no
  capability, `no-new-privileges`, 512 MiB with a V8 heap limit of 384 MiB
  (`NODE_OPTIONS=--max-old-space-size=384`), 256 processes, a 15 s stop grace period, and the
  image's health check on `/healthz`. Measured after the end-to-end suite: about 65 MiB of memory.
  The heap limit also bounds the in-memory session store: `HOOKRELAY_SESSION_MAX_ENTRIES` accepts
  at most 25,000 (about 4.1 KB of heap per session, measured under this limit; ADR-037 note 9), so
  a larger store needs a larger heap and a new measurement first.
- **Network**: `edge` only, `172.30.0.40`. It reaches the backend's API listener
  (`http://backend:8080`, never 9090) and Keycloak by `http://keycloak-edge:8080` for the token and
  JWKS requests; the browser reaches Keycloak's sign-in and end-session pages by
  `HOOKRELAY_AUTH_HOST`. It has no Internet egress and no route to `data`.
- **Secret**: `keycloak-dashboard-client-secret`, mounted at
  `/run/secrets/keycloak-dashboard-client-secret` and read once at start
  (`HOOKRELAY_OIDC_CLIENT_SECRET_FILE`); never in its environment.
- **Configuration**: `HOOKRELAY_DASHBOARD_ORIGIN` is `https://<dashboard host>` and must equal the
  backend's `HOOKRELAY_DASHBOARD_BASE_URL`; `HOOKRELAY_OIDC_ISSUER` must equal the backend's issuer
  and `https://<auth host>/realms/hookrelay`; `scripts/verify-compose-prod.py` (rule
  `frontend-service`) checks both, and that no service waits for the dashboard.
- **Edge**: Caddy's site `HOOKRELAY_DASHBOARD_HOST` (`caddy/dashboard-site.caddy`) imports the
  shared headers but its own `Referrer-Policy: same-origin` (the dashboard's Origin check needs the
  browser's real `Origin` header, which the API site's `no-referrer` turns into `null` on every form
  POST, as the Fetch standard requires), caps
  bodies at 1 MB, routes only to a healthy dashboard (`/healthz` every 5 s) and writes its own
  access log without cookies, `Set-Cookie`, `Location`, `X-Action-Redirect` (a Server Action's
  redirect, which carries the ID token for account deletion's end-session redirect, F.7),
  `Referer` and the callback's `code`, `state`, `session_state` and `iss`. The dashboard sets the Content Security Policy (a nonce per
  response) itself.

Deploy order: the dashboard needs the Keycloak client secret in the store and in Keycloak (step 3
and step 7 of the [provisioning order](#provisioning-order)). `deploy.sh` starts it with the rest of
the stack; Caddy does not wait for it and answers 502 or 503 on the dashboard host until its
`/healthz` passes.
After rotating `keycloak-dashboard-client-secret`
([keycloak-operations.md](../docs/runbooks/keycloak-operations.md#client-secret-rotation)), unlock
with `--render-only`, run `configure-realm.sh`, and recreate the dashboard so that it reads the new
file: `sudo deploy/bin/deploy.sh --recreate-frontend`. It runs every check of a deployment first
(the scrubbed Compose environment, `HOOKRELAY_FRONTEND_IMAGE` equal to `frontend-image-digest.txt`,
the signatures with `HOOKRELAY_REQUIRE_SIGNATURE=true`), recreates only `frontend`, waits for its
`/healthz` health check and then for `/healthz` through Caddy. Never recreate it with a raw
`docker compose ... up`: Compose prefers an exported `HOOKRELAY_FRONTEND_IMAGE` over the
environment file, so a stray variable in the shell would start another image unchecked.
The sessions live in the dashboard's memory (D-F06), so every recreate or restart ends them; a
user's next request goes through Keycloak again, which signs them in without a password while their
Keycloak session lasts. `deploy.sh --rollback` changes the backend image only; to roll the
dashboard back, set `HOOKRELAY_FRONTEND_IMAGE` and `frontend-image-digest.txt` to the previous
release's asset and run `deploy.sh`.

## Operating

- Logs: `docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml logs <service>`
  (ECS JSON for the backend, rotated at 5 x 50 MB per container).
- Broker: `... exec rabbitmq rabbitmqctl <command>` (authenticated by the Erlang cookie). The
  management UI is never published; for a one-off look, tunnel through SSH to a temporary container
  on the data network, and remember the firewall drops new connections on `hr-data` that are not
  the backend's own.
- Management port: `... exec backend bash -c 'exec 3<>/dev/tcp/127.0.0.1/9090; printf "GET /actuator/health/readiness HTTP/1.0\r\n\r\n" >&3; cat <&3'`.
- Monitoring (Prometheus, Alertmanager, Grafana): [Monitoring](#monitoring-adr-040).
- Rollback (never move a tag; schema compatibility rules:
  `docs/runbooks/deploy-rollback-rollforward.md`). `deploy.sh` records a release only when it
  successfully deploys a backend image. `--recreate-postgres` preserves both backend release
  records. For a backend deployment, the script prints the recovery command:
  - **A deployment failed** (health check, broker policies or smoke): nothing was recorded, so
    `deploy/.last-good` still names the release that was running before it; redeploy that one:
    `HOOKRELAY_IMAGE=$(cat deploy/.last-good) deploy/bin/deploy.sh`.
  - **Rolling back a deployment that succeeded**: `deploy/.last-good` is that deployment and
    `deploy/.last-good.previous` the release before it: `sudo deploy/bin/deploy.sh --rollback`
    (remediation step R8.6; refused when no previous release is recorded; schema rule and
    `no-rollback` releases in the runbook).
- `deploy.sh` makes Compose use exactly the values it checked:
  - `.env.prod` may hold only comments, blank lines and plain `KEY=VALUE` lines whose key is a
    variable of `.env.prod.example`, each at most once, with values of letters, digits and
    `. _ : / @ + -`. It refuses `export` prefixes, indentation, `KEY: value`, quotes, spaces, `$`
    and inline comments, which Compose's env-file parser reads differently, and every other key,
    `COMPOSE_*` and `DOCKER_*` included.
  - Compose runs with a scrubbed environment, so a variable exported in the root shell cannot
    replace a checked value (Compose prefers the shell over `--env-file`); `DOCKER_HOST` and
    `DOCKER_CONTEXT` in the shell are refused.
  - Before anything changes, Compose's interpolation environment (`docker compose config
    --environment`) must equal every checked value, the image reference and the project name
    `hookrelay-prod`.

## Monitoring (ADR-040)

Prometheus, Alertmanager and Grafana run on every host (beta, staging, production) as services of
`compose.prod.yml` ([ADR-040](../docs/architecture.md#adr-040-on-host-monitoring-in-every-environment-with-email-alerting);
details in [docs/observability.md](../docs/observability.md#monitoring-on-the-deployment-hosts)).
Prometheus scrapes the backend's management listener (`172.30.0.20:9090`) and RabbitMQ's metrics
(`172.29.0.11:15692`) over the private networks and evaluates `alerts/hookrelay.rules.yml`. Alertmanager
routes `critical` alerts to `page` and the rest to `ticket`, except the always-firing
`HookRelayAlertingHeartbeat`, which goes only to the `heartbeat` receiver, the dead man's switch
([below](#dead-mans-switch-healthchecksio)), and `HookRelayAlertEmailFailing`, which goes only to
`heartbeat-fail`, the switch's failure signal ([Alert email failing](#alert-email-failing)). Prometheus
also scrapes Alertmanager's own metrics (`172.33.0.20:9093`, the address it sends alerts to). Grafana
shows the three dashboards.
Nothing is published, nothing goes through Caddy, and none of them has a DNS name.

**Access** (from the operator's machine; the tunnel binds the operator's loopback). Docker publishes
no port of a container that joins only internal networks, so the tunnel ends at the container's
address on `obs`:

```shell
ssh -N -L 3000:172.33.0.30:3000 -L 9091:172.33.0.10:9090 -L 9093:172.33.0.20:9093 deploy@<host>
```

Then open Grafana at `http://localhost:3000` (user `admin`, the `grafana-admin-password` of the
store), Prometheus at `http://localhost:9091` and Alertmanager at `http://localhost:9093`. Keep these
local ports: Prometheus and Alertmanager run with them as `--web.external-url`, so the links in an
alert email (the alert's source in Prometheus, the alert in Alertmanager) open through this tunnel
(decision 11 of ADR-040). Without a
tunnel, read the APIs inside the containers: `docker compose ... exec -T prometheus wget -qO-
http://127.0.0.1:9090/api/v1/alerts` (and `alertmanager` with `127.0.0.1:9093/api/v2/alerts`). The
tunnel to an address on an internal network has not been exercised on a host yet. It is the same
path as Keycloak's admin console (docs/runbooks/keycloak-operations.md). If it fails, the `exec`
commands still work.

**Receivers** (`HOOKRELAY_ALERT_RECEIVER` of `.env.prod`, checked by `deploy.sh` and
`observability/bin/render-alertmanager.py`):

| Mode | Where | What Alertmanager does | Needs |
|---|---|---|---|
| `email` | required on the beta host and in production | `page` and `ticket` mail `HOOKRELAY_ALERT_SMTP_TO` through `HOOKRELAY_ALERT_SMTP_HOST:HOOKRELAY_ALERT_SMTP_PORT` (465 or 587; Resend: `smtp.resend.com:465`), TLS required, subject `[HookRelay page]` or `[HookRelay ticket]`, resolved alerts too; `heartbeat` pings the dead man's switch and `heartbeat-fail` signals its `/fail`, and neither mails | the secrets `alertmanager-smtp-password` and `alertmanager-heartbeat-url` (from which `render-secrets.sh` derives `alertmanager-heartbeat-fail-url`); `HOOKRELAY_ALERT_SMTP_PORT` in `egress.conf`, the same port, and `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` (`deploy.sh` checks the loaded rules; it resolves nothing) |
| `private` | the staging host only (`HOOKRELAY_ENVIRONMENT=staging` and a `HOOKRELAY_PUBLIC_HOST` exactly one label under `staging.hook-relay.dev`; adds `compose.alert-private.yml`) | routes, groups and inhibits exactly as in email mode and shows each alert with its receiver in `/api/v2/alerts` (the heartbeat for `heartbeat`, the staging host's positive check), but sends and pings nothing: the R9.2 game day's routing evidence | nothing: no SMTP secret, no ping URL (and so no `/fail` URL), no egress network |

Placeholders, another mode, a missing setting or secret, `private` outside staging, `email` on staging, or a relay port
the loaded firewall does not admit stop `deploy.sh` before any container changes. Alertmanager's
egress is the model of Keycloak's: public addresses on one SMTP port, from Alertmanager only. The
relay's addresses are not pinned by default, because a provider's address change would then silently
drop alert email between deployments and block emergency rollbacks. That pinning adds no
authenticity either: Alertmanager verifies the relay's certificate against `HOOKRELAY_ALERT_SMTP_HOST`.
For a provider that publishes static addresses, `HOOKRELAY_ALERT_SMTP_V4` in `egress.conf` restricts
the port to them (keep that list current; nothing reports a stale list, so send a test alert after
each change). The dead man's switch needs TCP 443 to public addresses as well
(`HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true`), from Alertmanager only: Healthchecks.io sits behind
addresses that may change, so it is not pinned either. Alertmanager could therefore reach any public
HTTPS address (ADR-040 records this exposure).

### Dead man's switch (Healthchecks.io)

The always-firing `HookRelayAlertingHeartbeat` goes only to the `heartbeat` receiver. On the beta host
and in production, that receiver POSTs Alertmanager's default webhook message (the heartbeat alert's
labels and annotations, ADR-040) to the host's Healthchecks.io ping URL, 10 seconds after the alert first arrives and then every 4 to 5 minutes
(routing: `group_wait` 10 s, `group_interval` 1 m, `repeat_interval` 4 m). The URL is the secret
`alertmanager-heartbeat-url`, rendered to tmpfs like every secret (ADR-025) and read by Alertmanager at
send time (`url_file`), so it is in no configuration file, no log (Alertmanager redacts it in errors),
no test and no pull request. Resolved alerts send nothing. When the pings stop, Healthchecks.io
notifies the maintainer from outside the host, which covers the failures the host cannot report: it is
off, locked, or cut off, Prometheus or Alertmanager is down, or the path between them is broken
([incident-response.md, Dead man's switch](../docs/runbooks/incident-response.md#dead-mans-switch-healthchecksio)).
The heartbeat is never mailed. It does not prove the email path: send a test alert for that, and
[Alert email failing](#alert-email-failing) reports a sustained failure of it through the same
check. Healthchecks.io's notification emails are sent by Healthchecks.io itself, not by Resend, so
the notification address should not be a mailbox that depends on anything HookRelay operates.

Create one check per host (beta and production), with these settings:

| Setting | Production (`hookrelay-production`) | Beta host (`hookrelay-beta`) |
|---|---|---|
| Schedule | Simple: period **5 minutes** | Cron: **`*/5 4-18 * * *`**, time zone **UTC** (04:00 to 18:59 UTC, 09:30 to 00:29 IST) |
| Grace time | **10 minutes** (an alert 15 minutes after the last ping) | **10 minutes** (an alert 10 minutes after a missed cron time) |
| Notification | email to the maintainer (add a second channel when a second person is on call) | the same |
| Tags | `hookrelay`, `production` | `hookrelay`, `beta` |

The beta host shuts down every day at 19:00 UTC and is started by hand, so its check follows a
schedule (maintainer decision 2026-12-12): Healthchecks.io expects a ping at every cron time from
04:00 to 18:55 UTC and stays quiet from 19:00 until the next morning. If the host is not pinging by
04:10 UTC (the first cron time plus the grace time), the check goes down and notifies. A host
started outside the window simply keeps the check green. If you usually start the beta host later
than 04:00 UTC, move the cron's start hour in Healthchecks.io (for example `*/5 6-18 * * *`).
Production runs all day and keeps the simple check. Two cases need the check paused by hand in the
Healthchecks.io UI; a paused check resumes with the first ping after the next start:

- On a day the VM stays off, pause the check, or it goes down and notifies at 04:10 UTC.
- A manual deallocation inside 04:00 to 18:59 UTC makes the check go down as well, unless the check
  is paused right after the VM is off. Pausing it before the deallocation is undone by the next ping.

The staging host has no check: it sends nothing (`private` mode), and `deploy.sh` refuses a ping URL
(`alertmanager-heartbeat-url`, and its derived `/fail` URL) in its store and the heartbeat's HTTPS
rule in its firewall.

### Alert email failing

Decision 47 of ADR-040. Alert email goes through Resend; the heartbeat proves that Alertmanager is
alive and routing, not that its mail arrives. So a sustained failure of alert email turns the
host's Healthchecks.io check down, and Healthchecks.io notifies the maintainer by its own mail:

1. Prometheus scrapes Alertmanager's own `alertmanager_notifications_failed_total{integration="email"}`.
   Alertmanager counts a notification as failed once, after retrying it for its route's group
   interval (5 minutes), and a broken path adds a failure about every 5 minutes while anything needs
   mailing.
2. `HookRelayAlertEmailFailing` (critical) fires when every 10-minute window of the last 10 minutes
   holds such a failure: about 15 minutes after the first failed attempt. One failed notification
   (a short relay outage) never fires it.
3. It goes only to the receiver `heartbeat-fail`, never to `page` or `ticket`, which POSTs
   Alertmanager's default webhook message for it to the host's ping URL with `/fail` (the secret
   file `alertmanager-heartbeat-fail-url`, derived by `render-secrets.sh`), 10 seconds after the
   alert arrives and every 4 to 5 minutes while it fires. Healthchecks.io marks the check down at
   once and notifies, in or outside the beta host's cron window.
4. While it fires, it inhibits `HookRelayAlertingHeartbeat` (the one inhibition of the heartbeat), so
   no success ping turns the check up again. When alert email works again it resolves within 10
   minutes, the heartbeat's next ping turns the check up, and Healthchecks.io notifies again.

It sees only mail Alertmanager tries to send: while no alert needs mailing, a broken path stays
unseen until the next alert or test alert, so a test alert after every change of the email settings
is still the check. On the beta host a failure that starts after about 18:45 UTC is not signalled
before the 19:00 UTC shutdown, and after the next start only once something is mailed again (the
runbook's "Late-evening gap on the beta host"). The deployment smoke passes while it fires and says
"ALERT EMAIL IS FAILING", so a fix or a rollback can be deployed during a relay outage. The runbook is
[incident-response.md, Alert email failing](../docs/runbooks/incident-response.md#alert-email-failing-healthchecksio-fail).

#### Prove the failure signal on the beta host

Once on the beta host after the first deployment of v0.3.1, and again after any change of the
Healthchecks.io check or of decision 47's files. **This is the evidence of step 0 of E7 of the
transactional email plan:** beta backend email (and Keycloak's SMTP) stays off until it is recorded.
It makes the relay refuse Alertmanager's login for about 30 minutes; meanwhile alert email does not
work, which is exactly what Healthchecks.io then reports. Start between 04:30 and 18:00 UTC (inside
the beta check's schedule, with time to see the check turn up again before the 19:00 UTC shutdown).
Record every time in UTC; never record or paste the ping URL. `compose` is
`docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml`.

1. *Before.* The check is "up" in Healthchecks.io; `sudo deploy/bin/deploy.sh --check` passes.
2. *Refuse the login.* In `deploy/.env.prod` set `HOOKRELAY_ALERT_SMTP_USERNAME=decision47-login-test`
   (Resend's SMTP user name is `resend`, so its relay is expected to refuse this login; no secret
   changes), then run `sudo deploy/bin/deploy.sh`. It re-renders Alertmanager's configuration and
   reloads it; nothing is recreated. If step 4 shows the test mail delivered instead (the relay
   ignored the user name), restore the user name and use a revoked key instead: create a Resend API
   key for this test, revoke it, put it into the store as `alertmanager-smtp-password` and run
   `unlock.sh`; restore by putting Alertmanager's key back and running `unlock.sh` again.
3. *Something to mail.* Post a test alert that lasts 40 minutes:

   ```shell
   compose exec -T alertmanager amtool alert add HookRelayEmailTest severity=warning \
     --annotation='summary="decision 47 failure signal test"' \
     --end="$(date -u -d '+40 minutes' +%Y-%m-%dT%H:%M:%SZ)" --alertmanager.url=http://127.0.0.1:9093
   ```

4. *Watch* (expected times after step 3): Alertmanager's log shows the `ticket` email attempts failing
   from about 30 seconds on; `alertmanager_notifications_failed_total{integration="email"}` rises after about 5:30
   minutes; `HookRelayAlertEmailFailing` is pending from then and firing after about 15:30 minutes
   (`compose exec -T prometheus wget -qO- http://127.0.0.1:9090/api/v1/alerts`); 10 seconds later
   Alertmanager lists it as active and the heartbeat as inhibited
   (`compose exec -T alertmanager amtool alert query --active --inhibited --alertmanager.url=http://127.0.0.1:9093`;
   `--inhibited` alone lists only the heartbeat); the
   check turns "down" in Healthchecks.io with the event "received a failure signal", and its
   notification email arrives. Record the times of the first failure, the firing, the down event
   and the email's arrival.
5. *Restore.* Set `HOOKRELAY_ALERT_SMTP_USERNAME=resend` again and run `sudo deploy/bin/deploy.sh`
   (its smoke passes and still says "ALERT EMAIL IS FAILING"). Its reload restarts Alertmanager's
   dispatcher, which cancels the failing attempt (one more failure, counted with the reason
   `contextCanceled`) and sends the test alert's `ticket` mail again at once: it arrives within a
   minute or two. `HookRelayAlertEmailFailing` resolves about 10 minutes after the restore, and the
   heartbeat's next ping, at most about a minute later, turns the check "up" (Healthchecks.io
   notifies). Record the mail's arrival, the resolution and the up event; the test alert expires by
   itself.
6. *If the check did not turn down* within 20 minutes of step 3, or does not turn up within 20
   minutes of step 5: restore the user name first (step 5), then follow the runbook's diagnosis.
   Not proven: E7 step 0 stays open.

Not verified: how Resend treats about 100 refused logins in 30 minutes (Alertmanager backs off to one
attempt a minute); stop at once if Resend reports a block of the host's address.

**Provider: Resend** (maintainer decision 2026-12-12; the settings stay provider-agnostic). On the
beta host and in production set `HOOKRELAY_ALERT_SMTP_HOST=smtp.resend.com`,
`HOOKRELAY_ALERT_SMTP_PORT=465` (implicit TLS), `HOOKRELAY_ALERT_SMTP_USERNAME=resend` and
`HOOKRELAY_ALERT_SMTP_FROM` to an address on the environment's notify domain, verified in Resend
(maintainer decision 2026-12-12: `alerts@notify.beta.hook-relay.dev` on the beta host,
`alerts@notify.hook-relay.dev` in production; the code is domain-agnostic). `deploy.sh` refuses
another sender domain (compared in lower case), with the one rule it applies to Keycloak's SMTP sender
as well (`check_notify_sender`): the beta host's must be `notify.beta.<domain>`, and production's
`notify.<domain>` and never `notify.beta.` or `notify.staging.`, where `<domain>` has at least two
labels, so an environment file copied between hosts cannot send as the other one; placeholders are
refused too. The secret `alertmanager-smtp-password` is a Resend API key created
for Alertmanager only (sending access, restricted to that domain); Keycloak and the backend get keys
of their own, so each can be revoked alone. In `egress.conf` set `HOOKRELAY_ALERT_SMTP_PORT=465` and
leave `HOOKRELAY_ALERT_SMTP_V4` empty: `smtp.resend.com` is a CNAME to an AWS load balancer (two
addresses on 2026-12-12) whose addresses Resend does not promise to keep.

**Maintainer actions before the first deployment with monitoring.**

1. Resend: create the API key for Alertmanager, and verify the notify domain of each environment with
   its DNS records: `notify.beta.hook-relay.dev` for the beta host and `notify.hook-relay.dev` for
   production.
2. Healthchecks.io: create an account and one check per host with the settings above (production:
   simple, period 5 minutes, grace 10 minutes; beta: cron `*/5 4-18 * * *` in UTC, grace 10
   minutes; email notification to the maintainer, at an address that depends on nothing HookRelay
   operates), and copy each check's ping URL.
3. Record the settings above in `.env.prod`, and `HOOKRELAY_ALERT_SMTP_PORT=465` and
   `HOOKRELAY_ALERT_HEARTBEAT_EGRESS=true` in `egress.conf`.
4. Add `alertmanager-smtp-password`, `alertmanager-heartbeat-url` (the host's own check) and a Grafana
   administrator password (`grafana-admin-password`, 32 or more letters and digits) to the SOPS
   store. Confirm that Healthchecks.io's terms are acceptable for alert pings (docs/dependency-review.md
   flags them).
5. After the deployment, check that the Healthchecks.io check turns "up", and send a test alert for
   the email path.

(The Trivy exceptions of the monitoring images were approved by the maintainer on 2026-12-12;
docs/dependency-review.md.)

**Test the email path** after a deployment, through the tunnel or inside the container. This posts a
synthetic alert that expires after 5 minutes:

```shell
docker compose --env-file deploy/.env.prod -f deploy/compose.prod.yml exec -T alertmanager \
  amtool alert add HookRelayEmailTest severity=warning --annotation='summary="email path test"' \
  --end="$(date -u -d '+5 minutes' +%Y-%m-%dT%H:%M:%SZ)" --alertmanager.url=http://127.0.0.1:9093
```

The `ticket` mail arrives after the 30-second group wait. `alertmanager_notifications_failed_total`
(Alertmanager's `/metrics`) counts failed deliveries, and Alertmanager's log names the cause.

**Operations.**

- *Configuration changes.* `deploy.sh` sends SIGHUP to Prometheus and Alertmanager after each
  deployment, `--recreate-*` modes included, so a changed rule file, `prometheus.prod.yml` or
  receiver setting is loaded. Its smoke then requires `prometheus_config_last_reload_successful` and
  `alertmanager_config_last_reload_successful` to be 1, with a success timestamp after the signal, so
  a broken file fails the deployment instead of running the old configuration. The lifecycle APIs
  stay off. Grafana re-reads the dashboard files every minute. A changed data
  source needs `docker compose ... restart grafana`.
- *Alertmanager secret rotation.* `alertmanager-smtp-password`, `alertmanager-heartbeat-url` and its
  derived `alertmanager-heartbeat-fail-url` are file secrets, bind-mounted single files:
  `render-secrets.sh` renames a new file over the host path,
  and a running Alertmanager keeps the file it was created with, which neither SIGHUP nor `up` (its
  Compose configuration is unchanged) replaces. So update the store and run `deploy/bin/unlock.sh`
  (or `render-secrets.sh`, then `deploy.sh`): `deploy.sh` compares the running container's mounted
  files with the rendered ones through a pipe, without printing them, and recreates Alertmanager when
  they differ ("alertmanager recreated with the rotated secret files"). Then revoke the old Resend key,
  and send a test alert. Every mode recreates Alertmanager when they differ: a `--recreate-*` mode
  recreates its own service and then Alertmanager, because its smoke tests no SMTP login and would
  pass while Alertmanager kept the old key.
- *Grafana password rotation.* Grafana reads `grafana-admin-password` only when it creates its
  database. After changing the secret in the store and rendering it, recreate Grafana so it mounts
  the new file (`docker compose ... up -d --no-deps --force-recreate grafana`), then run
  `docker compose ... exec -T grafana sh -c 'grafana cli admin reset-admin-password --password-from-stdin < /run/secrets/grafana-admin-password'`.
  The value is read inside the container, from the file; it is never a command-line argument.
- *Data.* The volumes `prometheus_data` (15 days or 2 GB), `alertmanager_data` and `grafana_data`
  hold no product data and can be dropped. The memory and CPU limits are in
  docs/AUTH_PLAN.md 5.10.
- *Limits of on-host monitoring.* It dies with its host. A host that is off, locked (after a boot,
  until the unlock) or out of disk does not report itself. While a host is locked, Alertmanager in
  email mode and Grafana cannot start, because their secret files are missing. The external beta host
  check (`.github/workflows/beta-host-check.yml`) stays for that reason. No node exporter or
  cAdvisor runs, so the host's memory, disk and CPU are not monitored and `HookRelayHostLocked` and
  `HookRelayHostStateMissing` cannot fire: a follow-up of the R9.2 game day (G-A4), not part of
  ADR-040. Prometheus reaches the backend and RabbitMQ by joining their `edge` and `data` networks
  (each flow pinned by the firewall). A dedicated internal scrape network is a possible follow-up.

## Edge rate limiting (decision D-07, ruling X-19)

Unauthenticated per-IP rate limiting is an edge control the application does not provide (ADR-011,
ADR-016). The beta must not take customer traffic without one of:

- **A (default, ruling X-19): a WAF/CDN in front of the host** with per-IP rate limits, and the host
  admitting 80/443 only from the provider's published ranges: in the cloud firewall, and in the host
  policy by setting `HOOKRELAY_EDGE_SOURCES_V4`. The loader then adds `jump edge_sources_only` to
  the chain `edge_admission`, which both paths into Caddy pass (Docker's DNAT through the forward
  chain, `docker-proxy` through the input chain): only those IPv4 ranges may open a connection, and
  no IPv6 client may. `verify-egress.sh` proves it at runtime with a client outside the ranges.
  Caddy's `trusted_proxies` then names the same ranges, so the logged client address is the real
  one. The provider's origin connections must use IPv4 (Caddy has no IPv6 listener). Let's Encrypt
  then reaches Caddy only through the provider: the provider must pass HTTP-01 challenges on port
  80 through to the origin, because TLS-ALPN-01 cannot work behind a TLS-terminating CDN; record
  this with the provider choice.
- **B: Caddy built with `github.com/mholt/caddy-ratelimit`** through a pinned `xcaddy` build stage,
  with a dependency admission record (identity, maintenance, licence, advisories; R8.7 procedure)
  and an image of our own instead of the official one.

**Status: open maintainer decision** (which provider for A, or B). Option A is the documented
default; it is not configured, because the provider is not chosen.

## Image scan findings

`scripts/scan-deploy-images.sh` scans the pinned third-party images with the backend's
HIGH/CRITICAL gate. On 2026-12-04 their latest digests carried findings that no upstream image fixes
yet: Caddy 9 and the staging receiver's Python 12; RabbitMQ none. The database runs the
`hookrelay-postgres` image (`deploy/postgres/`), which is gated with its own ignore file,
`deploy/postgres/trivyignore.yaml` (26 advisories in Debian base packages without a Debian fix).

`trivyignore.yaml` holds one exception per advisory, each scoped to the exact package version (and
binary) of the pinned digests, with the reason it is not reachable in this topology and an expiry, the
first day (UTC) on which it no longer works. One finding is reachable: Caddy's `CVE-2026-97044` in
`golang.org/x/net` (availability only; Caddy's CPU limit, in releases from v0.4.2 or set with
`docker update`, limits the damage but is not a fix). The first records are in
[dependency-review.md](../docs/dependency-review.md#scan-results-and-exceptions-2026-12-04).

**Current expiries**, approved by the maintainer on 2026-12-27
([record](../docs/dependency-review.md#image-exceptions-renewed-on-2026-12-27)):

- 2027-01-19: Caddy's reachable `CVE-2026-97044` in `golang.org/x/net`.
- 2027-01-25: every other entry for Caddy, Grafana, Prometheus, Alertmanager and RabbitMQ, the Alpine
  packages of the Python image, and every `hookrelay-postgres` and `hookrelay-keycloak` entry.
- 2027-03-04: pip's vendored packages in the Python image (approved on 2026-12-05, unchanged).

Earlier reviews of single entries: RabbitMQ's glibc entry
([2026-12-12](../docs/dependency-review.md#glibc-exception-renewals--2026-12-12-cve-2026-136270)) and
Caddy's `CVE-2026-116591`, a zstd-decoder panic in klauspost/compress v1.20.1; the pinned binary links no
zstd decoder ([2026-12-11](../docs/dependency-review.md#caddy-zstd-advisory--2026-12-11-cve-2026-116591)).
A failed scan prints each unsuppressed finding to the log (`FINDING <image> <target> <advisory> ...`).

**Status of the 2026-12-04 entries: approved by the maintainer on 2026-12-05.** The fallback, if an
exception is withdrawn, is a derivative image with the fixes applied, built and pinned by the
release workflow. When Dependabot proposes a rebuilt digest, delete the entries it makes obsolete;
Trivy reports every finding again after its expiry.

## What is verified

| Check | Where | Result (2026-12-04) |
|---|---|---|
| `python3 scripts/verify-compose-prod.py` (26 static rules, with and without `compose.smtp.yml`, `caddy validate` of both Caddyfiles; `postgres-readiness` added in v0.1.1, `secret-storage` and RabbitMQ's password-file mount in `secret-files` by R8.4b; `frontend-service`, `host-guards` and `caddy-dashboard-site` by step F.3) | CI step and locally | passed (2026-12-07) |
| `bin/deploy.sh --check` with the storage rules (secrets on tmpfs accepted; the same files on disk, an identity at R8.4's former path and a renamed copy under `/etc/hookrelay` refused) | locally, Docker-in-Docker (Engine 29.10.1) with the host firewall loaded | as expected (2026-12-07) |
| `python3 scripts/verify-compose-prod.py --live --image <image> --keycloak-image <image> --frontend-image <image>` (28 runtime assertions since the PR #53 review, which adds Caddy's error log with the frontend and Keycloak stopped; 27 since step F.3, which adds the dashboard site through Caddy, its redacted access log and the dashboard container's hardening; before it 24, 9 of them for Keycloak and one for the console path on the API host; since the PR #48 review also the backend's by-name path to Keycloak on `edge`, forged forwarded headers from the backend ignored, and client registration 404 at the sign-in host; secrets rendered by `bin/render-secrets.sh`, one retired key in the key ring; v0.1.1 adds the held-initialisation readiness probe and the fresh-start assertion: no restart, no connection failure in the backend log, backend started after the TCP listener) | CI step and locally (Docker Desktop, the Dockerfile's runtime stage on a host-built jar) | passed (2026-12-07, all 24, with R8.4b's storage rules) |
| `python3 scripts/verify-postgres-image.py --image <hookrelay-postgres> --live-tls <account>.blob.core.windows.net` (CA bundle as uid 999, offline Azure Blob Storage chain, pgBackRest CA settings and refusal of an untrusted server, live TLS) | CI step and locally | passed on v0.1.1; 9 of 10 checks fail on the v0.1.0 image definition (2026-12-06) |
| `bin/render-secrets.sh` (`scripts/test_render_secrets.py`; the SOPS provider with the real SOPS 3.13.3 and age 1.1.1 as root in `ubuntu:24.04`) | CI step (unit tests) and locally | passed |
| `bin/unlock.sh`, `bin/check-secret-storage.py`, `bin/host-state.py` (`scripts/test_unlock.py`, `scripts/test_check_secret_storage.py`, `scripts/test_host_state.py`; the unlock with the real SOPS 3.13.3 into a tmpfs; the beta topology rebooted with the secrets gone) | CI step (unit tests) and locally (Docker-in-Docker, Engine 29.10.1) | passed (2026-12-07); [docs/secrets.md](../docs/secrets.md#after-every-boot-the-host-is-locked) records what each service did |
| `systemd/` units (`systemd-analyze verify`, the calendars, a refused catch-up at boot, the overdue run after the unlock; since the review round, run-overdue starting each overdue job's unit and waiting for it, a start that joins a timer's run in progress, the re-check under the job lock that skips a job another run just completed, an overdue job that completes after the operator's session hung up, and failed and refused jobs reported) | locally, systemd 255 of Ubuntu 24.04 in a container | passed (2026-12-07); not yet on a beta host |
| PR #51 review round: `systemd-analyze verify` of every unit (with `hookrelay-storage-check.service` and `.timer`; `TimeoutStartSec=19h` read back); the real `unlock.sh`, `unlock-deploy.sh` and `render-secrets.sh` as root with fakes of sops, the storage check, `deploy.sh` and `host-state.py`: the deployment in the transient unit `hookrelay-unlock-deploy.service`, its exit statuses 0, 1 and 3, the environment file, umask 0077 and core size 0 in the unit, and the deployment and the overdue jobs completing after SIGHUP to the unlock; `host-state.py check-storage` through its unit writing `hookrelay_host_secret_storage_ok 1` | locally, systemd 255 of Ubuntu 24.04 in a container (no D-Bus: `systemd-run` without `--wait` uses the private bus) | passed (2026-12-07); not yet on a beta host |
| Master-key rotation drill with the re-encryption job, a verified canary delivery and the rollback ([runbook](../docs/runbooks/signing-master-key-rotation.md#verification)) | locally, on this topology with the smoke override and on the local Compose stack | passed; not yet on a beta host (R9.2) |
| `python3 scripts/verify-dashboard-e2e.py` (step F.3: the Playwright suite in Chromium and Firefox against this topology with the smoke override, the real Keycloak and the dashboard image; then the backend recreated with a mismatched audience for the loop-breaker test; logs scanned for secrets and tokens) | CI jobs `frontend-e2e` (one per browser, `--project`) and locally (Docker Desktop, Playwright 1.65.2 image) | passed locally (2026-12-07: 24 of 24, then 2 of 2); CI pending |
| `nft -c -f egress/hookrelay-egress.nft` | CI step; locally in `ubuntu:24.04` (nftables 1.0.9) | parsed; on 2026-12-07 the loader's batch was also loaded in a container's own namespace, and `load-egress-policy.sh --verify-loaded` accepted it, refused the raw file (placeholder marker) and refused a changed checkout |
| `egress/verify-egress.sh` with the policy loaded | locally, Docker Engine 29.10.1 in Docker (Linux 7.0 kernel), the full topology running, edge admission on and off | every expectation met before step A.1; on 2026-12-07 (step F.3, edge admission off) all 58 expectations met with the dashboard and Keycloak running, the Keycloak expectations of step A.1 included; with the two F.3 rules removed it failed (`frontend cannot reach backend:8080`, Caddy cannot fetch the dashboard's `/healthz`), and with an extra rule admitting the dashboard to 9090 it failed (`172.30.0.20:9090 not blocked`); not yet on a beta host (R8.3a) |
| Edge admission against an outside client over IPv4 and IPv6 | locally, the same Docker-in-Docker host on a dual-stack network, production port publishing | a client outside `HOOKRELAY_EDGE_SOURCES_V4` gets no answer over IPv4 or IPv6; an admitted IPv4 client gets the API's 401 |
| `bin/deploy.sh --check` positive and negative cases | locally in the same Docker-in-Docker host (Compose 5.8) | as expected, including environment files that Compose would read differently (`export`, indentation, `KEY: value`, quotes, `$`, inline comments, CRLF, duplicates, unknown and `COMPOSE_*` keys); a full `deploy.sh` run needs a published release and public DNS |
| `scripts/scan-deploy-images.sh` (Trivy 0.76.2, database of 2026-12-03) | CI step; locally with a database fetched on the host and checked against its OCI digest | without exceptions: Caddy 9 HIGH, PostgreSQL 1 CRITICAL and 39 HIGH, Python 12 HIGH, RabbitMQ none; with `trivyignore.yaml` all four pass, the suppressed findings listed in the reports |
| Staging receiver end to end with a publicly trusted certificate | staging host | not run (no staging host or DNS yet; mandatory in R9.2) |
| Monitoring (ADR-040): `verify-compose-prod.py` rules `monitoring-services`, `monitoring-config`, `monitoring-validate`, `alert-receivers`, `memory-budget` and the monitoring part of `egress-policy`; `--live` assertions `live-monitoring`, `live-grafana`, `live-alert-routed`; `nft -c` of the policy and of the loader's batch with an SMTP relay | CI steps and locally (Docker Desktop with Engine 29.9.3, nftables 1.0.9 in `ubuntu:24.04`) | passed (2026-12-12); the monitoring probes of `verify-egress.sh`, the SSH tunnel to `obs` and a real email delivery have not run on a host. The inbound probes into `hr-obs` and `hr-alert-egress` (from the egress and restore networks) assume that the host routes `172.33.0.0/24` and `172.34.0.0/24` into those bridges; the script checks it with `ip route get` and reports a target without the route as inconclusive (`[NOT VERIFIED]`) instead of probing it. The first staging run confirms the route |
| Alert-email failure signal (decision 47, ADR-040 decision 10): `promtool test rules` (one failure and two at once silent, a failure every 5 minutes firing after 10 minutes, the recovery resolving, webhook failures ignored; each checked red against the previous rules or a mutated rule), the amtool route tests of both rendered modes, the static rules `alert-receivers` (route, the fifth inhibition rule, the `heartbeat-fail` webhook) and `monitoring-config` (the `alertmanager` job), `--live` `live-monitoring` (the target up, the email counter in Prometheus, the mounted `/fail` URL) and `live-email-failure-signal`, `verify-observability.py`; a 37-minute run of the pinned Prometheus and Alertmanager with an unresolvable relay and a local receiver for the timing | locally (Docker Desktop with Engine 29.9.3) | passed (2026-12-13): `/fail` 15:51 after the first failing email, the heartbeat held back while it fired, the next success ping 23 s after the resolution. Not run on a host: the hosted Healthchecks.io's answer to `/fail` and a refused Resend login ([Prove the failure signal](#prove-the-failure-signal-on-the-beta-host)) |

`verify-egress.sh` prints one line per expectation and ends with `verify-egress: every expectation
met`: the metadata service, a private address, the data network, the platform address, port 80 and
a direct DNS query are blocked (no answer), name resolution and `https://1.1.1.1/` work, the denial
counters grow, and the backend reaches PostgreSQL and AMQP but not 15672. On `edge` an address
other than Caddy's reaches neither 9090 nor 8080. Caddy's ports are bound on IPv4 only and nothing
answers on `[::1]:80` or `:443`. With `HOOKRELAY_EDGE_SOURCES_V4` set, the admission chain is in
place and a client outside the ranges (a container on Docker's default bridge, connecting to the
host's IPv4 address) gets no answer on 443 or 80; without it the admission is reported as
`[NOT CONFIGURED]`. With the dashboard running (step F.3) it also proves the dashboard's flows:
the frontend resolves `backend` and `keycloak-edge` to their `edge` addresses only and reaches
8080 on both, its connections to 9090 and Keycloak's 9000 get no answer and grow `edge_denied`, it
has no route to PostgreSQL, RabbitMQ or the Internet, Caddy reaches its `/healthz` on 3000 and
nothing else, and neither the backend nor another `edge` address can open it; without a running
frontend it prints `[NOT VERIFIED]`. Run it at provisioning, after every firewall change and in the
R9.2 game day.

## Environments

| Environment | Deployment unit | Notes |
|---|---|---|
| Local | root `docker-compose.yml` | loopback ports, `local` profile, development credentials |
| Internal test | `verify-compose.py` and `verify-compose-prod.py --live` in CI | disposable projects, generated secrets, no ACME, no host firewall |
| Private beta | this directory on one host | firewall unit, file secrets rendered from the SOPS store (docs/secrets.md), ACME, edge rate limiting (open decision), backups (R8.5) |
| Paid production | this directory without the `postgres` and `rabbitmq` services | managed PostgreSQL (`sslmode=verify-full`) and broker (AMQPS) with egress rules for their addresses, two or more backend instances behind Caddy (needs R3.2 fairness, measured in R5.4), `HOOKRELAY_REQUIRE_SIGNATURE=true` |
| Business-critical | multi-host or Kubernetes per ADR-024's revisit triggers | cross-region replica (R8.5) |
